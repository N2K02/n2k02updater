package dev.n2k02.updater

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * One attempt to bring a release's APK into [directory]: reuse what is there, resume or start the
 * download, and check every byte. [verify] throws when the file is not an update for this app.
 * Free of Android classes, so the whole path runs in unit tests against a real HTTP server.
 */
internal class ApkTransfer(
    private val directory: File,
    private val open: (url: String, rangeStart: Long?) -> HttpURLConnection,
    private val verify: (File) -> Unit,
    private val log: (String) -> Unit = {},
    private val acceleration: ArneAcceleration? = null,
) {
    suspend fun fetch(release: UpdateRelease, onProgress: (Float?) -> Unit = {}): File =
        UpdateCacheFiles.exclusive { fetchLocked(release, onProgress) }

    private suspend fun fetchLocked(release: UpdateRelease, onProgress: (Float?) -> Unit): File {
        val context = coroutineContext
        val checkpoint: () -> Unit = { context.ensureActive() }
        checkpoint()
        val expectedHash = release.sha256
            ?: throw IOException("No SHA-256 digest supplied for this release")
        require(expectedHash.matches(Regex("[a-fA-F0-9]{64}"))) { "Invalid release checksum" }
        val expectedSize = release.apkSize
        if (expectedSize != null && expectedSize !in 1..UpdateCacheFiles.MAX_BYTES) {
            throw IOException("Invalid APK size in release metadata")
        }
        directory.mkdirs()
        if (!directory.isDirectory) throw IOException("Cannot create update cache")
        UpdateCacheFiles.prune(directory, keep = release)
        val partial = File(directory, UpdateCacheFiles.partialName(release))
        val destination = File(directory, UpdateCacheFiles.verifiedName(release))
        // Reuse a single bounded buffer for cache checks, prefix hashing and incoming bytes.
        val buffer = ByteArray(UpdateCacheFiles.BUFFER_SIZE)
        // The verified state is never restored after process death, and a connection can break
        // off after the last byte but before the file was checked. Whatever is complete on the
        // phone is checked again instead of using mobile data twice.
        UpdateCacheFiles.complete(directory, release, buffer, checkpoint)?.let { complete ->
            verifyOrDelete(complete)
            checkpoint()
            if (complete != destination) store(complete, destination)
            ArneCacheScope.scope(directory, release)?.let(ArneCacheScope::discard)
            onProgress(1f)
            return destination
        }

        var offset = partial.takeIf { it.isFile }?.length() ?: 0L
        // A damaged complete/oversized partial should have been removed. Refuse
        // to request impossible ranges if cache deletion failed.
        if (offset >= UpdateCacheFiles.MAX_BYTES || (expectedSize != null && offset >= expectedSize)) {
            throw IOException("Cannot reset invalid partial APK")
        }
        expectedSize?.let { size ->
            val available = directory.usableSpace
            if (available > 0L && size - offset > available - 5L * 1024 * 1024) {
                throw IOException("Not enough free storage for this update")
            }
        }
        checkpoint()
        accelerated(release, partial, destination, buffer, checkpoint, onProgress)?.let { return it }
        // An explicit Wi-Fi-only selection must not silently fall back to the default route
        // (which could become metered between preflight and its first byte).
        if (acceleration?.allowLegacyFallback == false) throw ArneTerminalTransfer()
        var connection = open(release.apkUrl, offset.takeIf { it > 0 })
        try {
            // Transient responses preserve valid partial bytes. An ignored Range
            // already contains the full response, so use that response instead of
            // making a redundant second full request.
            val resumeStatus = connection.responseCode
            val resumeHeader = connection.getHeaderField("Content-Range")
            if (offset > 0L && resumeStatus != HttpURLConnection.HTTP_OK &&
                resumeStatus != HttpURLConnection.HTTP_PARTIAL && resumeStatus != 416) {
                throw IOException("APK download failed (HTTP $resumeStatus)")
            }
            if (offset > 0L && DownloadResumePolicy.shouldResetPartial(
                    resumeStatus, resumeHeader, offset, expectedSize
                )) {
                checkpoint()
                if (!partial.delete()) throw IOException("Cannot reset partial APK")
                offset = 0L
                if (resumeStatus != HttpURLConnection.HTTP_OK) {
                    connection.disconnect()
                    connection = open(release.apkUrl, null)
                }
                // Recheck free space for a restart after dropping its prefix.
                expectedSize?.let { size ->
                    val available = directory.usableSpace
                    if (available > 0L && size > available - 5L * 1024 * 1024) {
                        throw IOException("Not enough free storage for this update")
                    }
                }
            }
            val status = connection.responseCode
            val remoteHost = connection.url.host
            val rateRemaining = connection.getHeaderField("X-RateLimit-Remaining")
            log("APK HTTP response: host=$remoteHost status=$status" +
                (rateRemaining?.let { " rateLimitRemaining=$it" } ?: ""))
            if ((offset > 0L && status != HttpURLConnection.HTTP_PARTIAL) ||
                (offset == 0L && status != HttpURLConnection.HTTP_OK)) {
                throw IOException("APK download failed (HTTP $status)")
            }
            val range = if (offset > 0L) {
                DownloadResumePolicy.acceptedRange(
                    offset, status, connection.getHeaderField("Content-Range"), expectedSize,
                ) ?: throw IOException("Invalid APK content range")
            } else null
            val contentLength = connection.contentLengthLong.takeIf { it >= 0L }
            val reportedTotal = range?.total ?: contentLength?.takeIf { it > 0L }
            val total = expectedSize ?: reportedTotal
            if (total != null && total > UpdateCacheFiles.MAX_BYTES) throw IOException("APK exceeds download limit")
            // Bound this response by both its advertised range and the release's
            // actual file length, even when chunked transfer has no Content-Length.
            val limit = minOf(total ?: UpdateCacheFiles.MAX_BYTES, range?.end?.plus(1L) ?: UpdateCacheFiles.MAX_BYTES)
            if (contentLength != null && contentLength > limit - offset) {
                throw IOException("APK response exceeds advertised length")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            if (offset > 0L) {
                partial.inputStream().use { prior ->
                    var hashed = 0L
                    while (true) {
                        checkpoint()
                        val n = prior.read(buffer)
                        if (n < 0) break
                        checkpoint()
                        if (n.toLong() > offset - hashed) throw IOException("Partial APK changed while verifying")
                        digest.update(buffer, 0, n)
                        hashed += n
                    }
                    if (hashed != offset) throw IOException("Partial APK changed while verifying")
                }
            }
            var received = offset
            val progress = DownloadProgress(total, onProgress)
            progress.start(received)
            try {
                connection.inputStream.use { input ->
                    FileOutputStream(partial, offset > 0L).use { output ->
                        while (true) {
                            checkpoint()
                            // Read at most the remaining expected bytes plus one sentinel.
                            // Detect an overlong response without ever writing its extra bytes.
                            val requested = minOf(buffer.size.toLong(), limit - received + 1L).toInt()
                            val n = input.read(buffer, 0, requested)
                            if (n < 0) break
                            checkpoint()
                            if (n.toLong() > limit - received) throw OversizedResponse()
                            output.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            received += n
                            progress.advance(received)
                        }
                    }
                }
            } catch (error: OversizedResponse) {
                // Close the output before removing an untrusted, overlong response.
                partial.delete()
                throw error
            }
            checkpoint()
            if (total != null && received != total) {
                // Leave an actually truncated partial intact for retry/resume.
                throw java.io.EOFException("APK response truncated; retry to resume download")
            }
            if (received == 0L || !UpdateCacheFiles.hex(digest.digest()).equals(expectedHash, ignoreCase = true)) {
                partial.delete()
                throw IOException("APK checksum mismatch")
            }
            verifyOrDelete(partial)
            checkpoint()
            store(partial, destination)
            progress.verified()
            return destination
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Same cache lock, identity verifier and atomic publication as the existing HTTP path.
     * Never substitute a dummy engine: only a tested compatible NetworkCore binding supplies
     * a non-null acceleration. Legacy partials win; no cross-protocol partial append.
     */
    private suspend fun accelerated(
        release: UpdateRelease,
        partial: File,
        destination: File,
        buffer: ByteArray,
        checkpoint: () -> Unit,
        onProgress: (Float?) -> Unit,
    ): File? {
        val scope = ArneCacheScope.scope(directory, release) ?: return null
        if (partial.length() > 0L) {
            ArneCacheScope.discard(scope)
            return null
        }
        val size = release.apkSize
        if (size == null || size !in 1..ArneCacheScope.MAX_APK_BYTES) {
            ArneCacheScope.discard(scope)
            return null
        }
        val cap = ArneCacheScope.cap(size)
        val staged = ArneCacheScope.completed(scope)
        val retained = try {
            ArneCacheScope.retainedBytes(scope, cap)
        } catch (failure: IOException) {
            ArneCacheScope.discard(scope)
            throw ArneTerminalTransfer()
        }

        // Process death or cancellation after the port published a complete marker:
        // rehash + verify offline rather than repeating any network transfer.
        if (!ArneCacheScope.exists(staged)) {
            val configured = acceleration
            if (configured == null) {
                // Explicitly disabled / no compatible port: use the legacy route rather
                // than retain both kinds of partial indefinitely.
                ArneCacheScope.discard(scope)
                return null
            }
            val url = runCatching { java.net.URI(release.apkUrl) }.getOrNull()
            if (url == null || url.scheme != "https" || url.rawUserInfo != null || url.host.isNullOrBlank()) {
                throw ArneTerminalTransfer()
            }
            val available = directory.usableSpace
            if (available <= 0L || cap - retained > available - ArneCacheScope.FREE_MARGIN) {
                if (!ArneCacheScope.empty(scope)) throw ArneTerminalTransfer()
                ArneCacheScope.discard(scope)
                return null
            }
            val wasEmpty = ArneCacheScope.empty(scope)
            ArneCacheScope.create(scope)
            val progress = DownloadProgress(size, onProgress)
            progress.start(0L)
            var reported = 0L
            var acceptProgress = true
            val result = try {
                configured.port.fetch(
                    ArneApkRequest(
                        release.apkUrl, size, requireNotNull(release.sha256).lowercase(),
                        scope, staged, cap, configured.maxWorkers, configured.mobileBudget,
                    ),
                ) { committed ->
                    synchronized(progress) {
                        if (!acceptProgress) return@synchronized
                        checkpoint()
                        if (committed !in reported..size) throw ArneTerminalTransfer()
                        reported = committed
                        progress.advance(committed)
                    }
                }
            } catch (cancel: CancellationException) {
                // A compatible port has already joined all writers here. Enforce bounds
                // even if a faulty binding overran its cap before cancellation; never
                // mask the original cancellation if best-effort cleanup fails.
                runCatching { enforceArneScope(scope, cap) }
                throw cancel
            } catch (failure: Exception) {
                // Never let arbitrary transport or TLS exception text choose fallback/retry.
                enforceArneScope(scope, cap)
                throw ArneTerminalTransfer()
            } finally {
                synchronized(progress) { acceptProgress = false }
            }
            // Fixed enum only; no URL, headers, file names or transport exception text.
            log("ARNE transfer outcome: ${result.name}")
            if (result == ArneApkOutcome.Cancelled) {
                runCatching { enforceArneScope(scope, cap) }
                throw CancellationException("ARNE transfer cancelled")
            }
            enforceArneScope(scope, cap)
            checkpoint()
            when (result) {
                ArneApkOutcome.NotEligibleBeforePayload -> {
                    if (!wasEmpty || reported != 0L || !ArneCacheScope.empty(scope)) {
                        throw ArneTerminalTransfer()
                    }
                    ArneCacheScope.discard(scope)
                    return null
                }
                ArneApkOutcome.Complete -> Unit
                ArneApkOutcome.RetryableTransport -> throw ArneRetryableTransfer()
                ArneApkOutcome.Cancelled -> throw CancellationException("ARNE transfer cancelled")
                ArneApkOutcome.InvalidResponse, ArneApkOutcome.DigestMismatch -> {
                    ArneCacheScope.discard(scope)
                    throw ArneTerminalTransfer()
                }
                else -> throw ArneTerminalTransfer()
            }
        }

        // Never trust result bytes merely because native says "complete". Move the independently
        // checksum-verified marker into the EXISTING partial namespace before package verification,
        // so cancellation retains the familiar complete checksum-matched partial for recovery.
        if (!ArneCacheScope.isCompleteFile(scope, staged) ||
            !UpdateCacheFiles.matches(staged, release, buffer, checkpoint)
        ) {
            ArneCacheScope.discard(scope)
            throw ArneTerminalTransfer()
        }
        checkpoint()
        store(staged, partial)
        ArneCacheScope.discard(scope)
        verifyOrDelete(partial)
        checkpoint()
        store(partial, destination)
        onProgress(1f)
        return destination
    }

    private fun enforceArneScope(scope: File, cap: Long) {
        try {
            ArneCacheScope.retainedBytes(scope, cap)
        } catch (failure: IOException) {
            ArneCacheScope.discard(scope)
            throw ArneTerminalTransfer()
        }
    }

    private class OversizedResponse : IOException("APK response exceeds advertised length")

    private fun verifyOrDelete(file: File) {
        try {
            verify(file)
        } catch (cancel: CancellationException) {
            // The bytes are already complete and checksum-matched. Re-verification
            // can resume locally if the requesting coroutine is cancelled here.
            throw cancel
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }

    private fun store(file: File, destination: File) {
        // Both paths are in the same private cache directory (minSdk 26). Never
        // expose a partial or copy incomplete bytes into the installable path.
        Files.move(file.toPath(), destination.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
