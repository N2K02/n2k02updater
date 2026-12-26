package dev.n2k02.updater

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * Downloads into app-private cache and validates APK identity before it is exposed to an installer.
 * This does not grant install permission or start an installation.
 */
class VerifiedApkDownloader(private val context: Context) {
    /**
     * Resume interrupted downloads only when the server honors HTTP Range.
     * Partial bytes are scoped to the release version AND expected SHA-256 and
     * are never installable until the complete file is rehashed and verified.
     */
    suspend fun download(
        release: UpdateRelease,
        config: UpdateConfig,
        onProgress: (Float?) -> Unit = {},
    ): File {
        for (attempt in 0..DownloadRetryPolicy.maxRetries) {
            coroutineContext.ensureActive()
            try {
                return downloadOnce(release, config, onProgress)
            } catch (failure: IOException) {
                val retry = DownloadRetryPolicy.shouldRetry(failure, attempt)
                // Never log a complete URL: signed release URLs may carry credentials.
                val host = runCatching { URL(release.apkUrl).host }.getOrDefault("unknown")
                Log.w("N2K02Updater", "APK download failed: host=$host attempt=${attempt + 1} " +
                    "retry=$retry reason=${DownloadRetryPolicy.reason(failure)}")
                if (!retry) throw failure
                delay(DownloadRetryPolicy.backoffMillis(attempt))
            }
        }
        error("Unreachable retry state")
    }

    private suspend fun downloadOnce(
        release: UpdateRelease,
        config: UpdateConfig,
        onProgress: (Float?) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        require(release.apkUrl.startsWith("https://")) { "Only HTTPS downloads are supported" }
        val expectedHash = release.sha256
            ?: throw IOException("No SHA-256 digest supplied for this release")
        require(expectedHash.matches(Regex("[a-fA-F0-9]{64}"))) { "Invalid release checksum" }
        val directory = File(context.cacheDir, "n2k02-updates").apply { mkdirs() }
        if (!directory.isDirectory) throw IOException("Cannot create update cache")
        val maxBytes = 1024L * 1024L * 1024L
        UpdateCacheFiles.prune(directory, keep = release)
        val partial = File(directory, UpdateCacheFiles.partialName(release))
        val destination = File(directory, UpdateCacheFiles.verifiedName(release))
        // The verified state is never restored after process death, but an intact earlier
        // download can be hashed and verified again instead of using mobile data twice.
        if (destination.isFile) {
            if (UpdateCacheFiles.matches(destination, release)) {
                try {
                    verifyPackage(destination, config, release.versionCode)
                } catch (error: Exception) {
                    destination.delete()
                    throw error
                }
                onProgress(1f)
                return@withContext destination
            }
            destination.delete()
        }
        if (partial.length() >= maxBytes || (release.apkSize != null && partial.length() > release.apkSize)) {
            partial.delete()
        }

        var offset = partial.takeIf { it.isFile }?.length() ?: 0L
        release.apkSize?.takeIf { it > 0L }?.let { size ->
            val bytesStillNeeded = (size - offset).coerceAtLeast(0L)
            val available = directory.usableSpace
            if (available > 0L && bytesStillNeeded > available - 5L * 1024 * 1024) {
                throw IOException("Not enough free storage for this update")
            }
        }
        var connection = openSecureConnection(release.apkUrl, offset.takeIf { it > 0 })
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
                connection = openSecureConnection(release.apkUrl, null)
            }
            val status = connection.responseCode
            // Status and host are safe to log; never record complete signed URLs.
            val remoteHost = connection.url.host
            val rateRemaining = connection.getHeaderField("X-RateLimit-Remaining")
            Log.i("N2K02Updater", "APK HTTP response: host=$remoteHost status=$status" +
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
            if (total != null && total > maxBytes) throw IOException("APK exceeds download limit")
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
                        if (received > maxBytes) throw IOException("APK exceeds download limit")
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
            try {
                verifyPackage(partial, config, release.versionCode)
            } catch (error: Exception) {
                partial.delete()
                throw error
            }
            if (destination.exists() && !destination.delete()) throw IOException("Cannot replace cached APK")
            if (!partial.renameTo(destination)) throw IOException("Cannot store verified APK")
            destination
        } finally {
            connection.disconnect()
        }
    }

    private fun openSecureConnection(source: String, rangeStart: Long?): HttpURLConnection {
        var target = URL(source)
        repeat(6) {
            if (target.protocol != "https") throw IOException("Insecure APK redirect rejected")
            val connection = target.openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", "N2K02Updater-Android")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (rangeStart != null) connection.setRequestProperty("Range", "bytes=$rangeStart-")
            val status = connection.responseCode
            if (status in 300..399) {
                val location = connection.getHeaderField("Location")
                    ?: throw IOException("APK redirect has no destination")
                val next = URL(target, location)
                connection.disconnect()
                target = next
            } else {
                return connection
            }
        }
        throw IOException("Too many APK redirects")
    }

    private fun verifyPackage(file: File, config: UpdateConfig, advertisedVersion: Long) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        @Suppress("DEPRECATION")
        val archive = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageArchiveInfo(file.absolutePath, flags)
        } ?: throw IOException("Downloaded file is not a valid APK")
        if (archive.packageName != config.packageName) throw IOException("APK package name mismatch")
        val version = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode
            else archive.versionCode.toLong()
        if (version <= config.installedVersionCode) throw IOException("APK is not newer than installed version")
        val installed = if (Build.VERSION.SDK_INT >= 33) {
            pm.getPackageInfo(config.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageInfo(config.packageName, flags)
        }
        if (config.releaseTrack != null && version != advertisedVersion) {
            throw IOException("APK version does not match release metadata")
        }
        @Suppress("DEPRECATION")
        val compatible = if (Build.VERSION.SDK_INT >= 28) {
            val incoming = archive.signingInfo
            val current = installed.signingInfo
            signingCertificatesMatch(
                installedSigners = current?.apkContentsSigners?.map { it.toCharsString() }.orEmpty(),
                archiveSigners = incoming?.apkContentsSigners?.map { it.toCharsString() }.orEmpty(),
                archiveHistory = incoming?.signingCertificateHistory?.map { it.toCharsString() }.orEmpty(),
            )
        } else {
            signingCertificatesMatch(
                installedSigners = installed.signatures?.map { it.toCharsString() }.orEmpty(),
                archiveSigners = archive.signatures?.map { it.toCharsString() }.orEmpty(),
                archiveHistory = emptyList(),
            )
        }
        if (!compatible) throw IOException("APK signing certificate does not match installed app")
    }
}
