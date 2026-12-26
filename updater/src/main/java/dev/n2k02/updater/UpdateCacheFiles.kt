package dev.n2k02.updater

import java.io.File
import java.security.MessageDigest

/** Names, reuse and pruning of APK files in the app-private update cache. */
internal object UpdateCacheFiles {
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
}
