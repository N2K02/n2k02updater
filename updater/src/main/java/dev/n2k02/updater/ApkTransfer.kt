package dev.n2k02.updater

import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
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
    suspend fun fetch(release: UpdateRelease, onProgress: (Float?) -> Unit = {}): File {
        val expectedHash = release.sha256
            ?: throw IOException("No SHA-256 digest supplied for this release")
        require(expectedHash.matches(Regex("[a-fA-F0-9]{64}"))) { "Invalid release checksum" }
        directory.mkdirs()
        if (!directory.isDirectory) throw IOException("Cannot create update cache")
        UpdateCacheFiles.prune(directory, keep = release)
        val partial = File(directory, UpdateCacheFiles.partialName(release))
        val destination = File(directory, UpdateCacheFiles.verifiedName(release))
        // The verified state is never restored after process death, and a connection can break
        // off after the last byte but before the file was checked. Whatever is complete on the
        // phone is checked again instead of using mobile data twice.
        UpdateCacheFiles.complete(directory, release)?.let { complete ->
            verifyOrDelete(complete)
            if (complete != destination) store(complete, destination)
            onProgress(1f)
            return destination
        }

        var offset = partial.takeIf { it.isFile }?.length() ?: 0L
        release.apkSize?.takeIf { it > 0L }?.let { size ->
            val bytesStillNeeded = (size - offset).coerceAtLeast(0L)
            val available = directory.usableSpace
            if (available > 0L && bytesStillNeeded > available - 5L * 1024 * 1024) {
                throw IOException("Not enough free storage for this update")
            }
        }
        var connection = open(release.apkUrl, offset.takeIf { it > 0 })
        try {
            // Transient responses must leave the verified-checksum-scoped partial intact.
            // Only a successful full-body response, unsatisfiable range, or malformed
            // partial-body response can cause a safe reset to byte zero.
            val resumeStatus = connection.responseCode
            if (offset > 0L && resumeStatus != HttpURLConnection.HTTP_OK &&
                resumeStatus != HttpURLConnection.HTTP_PARTIAL && resumeStatus != 416) {
                throw IOException("APK download failed (HTTP $resumeStatus)")
            }
            if (offset > 0L &&
                DownloadResumePolicy.shouldResetPartial(
                    resumeStatus, connection.getHeaderField("Content-Range"), offset
                )) {
                // 200, 416, or a malformed range: restart safely instead of
                // appending duplicate or mismatched data to an existing file.
                connection.disconnect()
                if (!partial.delete()) throw IOException("Cannot reset partial APK")
                offset = 0L
                connection = open(release.apkUrl, null)
            }
            val status = connection.responseCode
            // Status and host are safe to log; never record complete signed URLs.
            val remoteHost = connection.url.host
            val rateRemaining = connection.getHeaderField("X-RateLimit-Remaining")
            log("APK HTTP response: host=$remoteHost status=$status" +
                (rateRemaining?.let { " rateLimitRemaining=$it" } ?: ""))
            if ((offset > 0 && status != HttpURLConnection.HTTP_PARTIAL) ||
                (offset == 0L && status != HttpURLConnection.HTTP_OK)) {
                throw IOException("APK download failed (HTTP $status)")
            }
            val reportedTotal = if (offset > 0L) {
                connection.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
            } else {
                connection.contentLengthLong.takeIf { it > 0 }
            }
            val total = release.apkSize ?: reportedTotal
            if (total != null && total > UpdateCacheFiles.MAX_BYTES) throw IOException("APK exceeds download limit")
            val digest = MessageDigest.getInstance("SHA-256")
            if (offset > 0L) {
                partial.inputStream().use { prior ->
                    val bytes = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = prior.read(bytes)
                        if (n < 0) break
                        digest.update(bytes, 0, n)
                    }
                }
            }
            var received = offset
            onProgress(total?.takeIf { it > 0 }?.let {
                (received.toFloat() / it).coerceIn(0f, 1f)
            })
            connection.inputStream.use { input ->
                java.io.FileOutputStream(partial, offset > 0L).use { output ->
                    val bytes = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(bytes)
                        if (n < 0) break
                        // read() can block past a cancellation. Writing afterwards could
                        // interleave with a restarted download of the same partial file.
                        coroutineContext.ensureActive()
                        output.write(bytes, 0, n)
                        digest.update(bytes, 0, n)
                        received += n
                        if (received > UpdateCacheFiles.MAX_BYTES) throw IOException("APK exceeds download limit")
                        onProgress(total?.takeIf { it > 0 }?.let {
                            (received.toFloat() / it).coerceIn(0f, 1f)
                        })
                    }
                }
            }
            // A truncated response can be resumed later, but must never install.
            if (total != null && received != total) {
                // Leave the partial intact. A future attempt can safely resume it.
                throw java.io.EOFException("APK response truncated; retry to resume download")
            }
            val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actualHash.equals(expectedHash, ignoreCase = true)) {
                partial.delete()
                throw IOException("APK checksum mismatch")
            }
            verifyOrDelete(partial)
            store(partial, destination)
            return destination
        } finally {
            connection.disconnect()
        }
    }

    private fun verifyOrDelete(file: File) {
        try {
            verify(file)
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }

    private fun store(file: File, destination: File) {
        if (destination.exists() && !destination.delete()) throw IOException("Cannot replace cached APK")
        if (!file.renameTo(destination)) throw IOException("Cannot store verified APK")
    }
}
