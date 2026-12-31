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
