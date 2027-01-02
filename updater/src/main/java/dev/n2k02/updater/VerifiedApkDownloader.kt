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
import kotlin.coroutines.coroutineContext

/**
 * Downloads into app-private cache and validates APK identity before it is exposed to an installer.
 * This does not grant install permission or start an installation.
 */
class VerifiedApkDownloader internal constructor(
    private val context: Context,
    private val acceleration: ArneAcceleration?,
) {
    // The existing public constructor remains unchanged: ordinary updater consumers use
    // the existing trusted transport. A future verified internal binding supplies the port.
    constructor(context: Context) : this(context, null)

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
        ApkTransfer(
            directory = File(context.cacheDir, "n2k02-updates"),
            open = ::openSecureConnection,
            verify = { file -> verifyPackage(file, config, release.versionCode) },
            log = { Log.i("N2K02Updater", it) },
            acceleration = acceleration,
        ).fetch(release, onProgress)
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

    internal fun verifyPackage(file: File, config: UpdateConfig, advertisedVersion: Long, requireExactVersion: Boolean = config.releaseTrack != null) {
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
        if (requireExactVersion && version != advertisedVersion) {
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
