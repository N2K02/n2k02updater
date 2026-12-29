package dev.n2k02.updater

import java.io.File
import java.security.MessageDigest

/** Names, reuse and pruning of APK files in the app-private update cache. */
internal object UpdateCacheFiles {
    const val MAX_BYTES = 1024L * 1024L * 1024L

    fun partialName(release: UpdateRelease): String = "partial-${key(release)}.part"
    fun verifiedName(release: UpdateRelease): String = "verified-${key(release)}.apk"

    private fun key(release: UpdateRelease): String =
        "${release.versionCode}-${release.sha256.orEmpty().take(16).lowercase()}"

    /**
     * Remove APKs and partial downloads of every other release. Without this each
     * update leaves a full APK behind, because Android clears app caches only when
     * the phone is already short of space. Pass null when no release is pending.
     */
    fun prune(directory: File, keep: UpdateRelease?): Int {
        val keepNames = keep?.let { setOf(partialName(it), verifiedName(it)) }.orEmpty()
        return directory.listFiles().orEmpty().count { file ->
            file.isFile && file.name !in keepNames &&
                (file.name.startsWith("partial-") || file.name.startsWith("verified-")) &&
                file.delete()
        }
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                digest.update(bytes, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** A complete earlier download is reusable only when every byte still matches. */
    fun matches(file: File, release: UpdateRelease): Boolean =
        file.isFile && file.length() > 0L &&
            (release.apkSize == null || file.length() == release.apkSize) &&
            sha256(file).equals(release.sha256, ignoreCase = true)

    /**
     * The release's APK when every byte is already here, checked earlier or not. Files that can't
     * become it are removed: a damaged APK, and a partial that is as long as the release or longer
     * but holds other bytes. An unfinished partial stays, to be resumed.
     */
    fun complete(directory: File, release: UpdateRelease): File? {
        val verified = File(directory, verifiedName(release))
        if (matches(verified, release)) return verified
        verified.delete()
        val partial = File(directory, partialName(release))
        if (partial.length() >= MAX_BYTES) partial.delete()
        if (matches(partial, release)) return partial
        if (release.apkSize != null && partial.length() >= release.apkSize) partial.delete()
        return null
    }
}
