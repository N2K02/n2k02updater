package dev.n2k02.updater

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Names, reuse and pruning of APK files in the app-private update cache. */
internal object UpdateCacheFiles {
    const val MAX_BYTES = 1024L * 1024L * 1024L
    const val BUFFER_SIZE = 64 * 1024
    private val cacheMutex = Mutex()

    /**
     * Downloads, including cancelled writers unwinding from a blocking read,
     * and pruning use the same process-wide lock. A restarted transfer cannot
     * append, promote or remove the same partial while its predecessor closes.
     */
    suspend fun <T> exclusive(block: suspend () -> T): T = cacheMutex.withLock { block() }

    fun partialName(release: UpdateRelease): String = "partial-${key(release)}.part"
    fun verifiedName(release: UpdateRelease): String = "verified-${key(release)}.apk"

    private fun key(release: UpdateRelease): String =
        "${release.versionCode}-${release.sha256.orEmpty().take(16).lowercase()}"

    /**
     * Remove APKs and partial downloads of every other release. Without this each
     * update leaves a full APK behind, because Android clears app caches only when
     * the phone is already short of space. Pass null when no release is pending.
     * Production calls this while holding [exclusive].
     */
    fun prune(directory: File, keep: UpdateRelease?): Int {
        val keepNames = keep?.let { setOf(partialName(it), verifiedName(it)) }.orEmpty()
        val legacyRemoved = directory.listFiles().orEmpty().count { file ->
            file.isFile && file.name !in keepNames &&
                (file.name.startsWith("partial-") || file.name.startsWith("verified-")) &&
                file.delete()
        }
        return legacyRemoved + ArneCacheScope.prune(directory, keep)
    }

    fun sha256(
        file: File, buffer: ByteArray = ByteArray(BUFFER_SIZE), checkpoint: () -> Unit = {},
    ): String {
        require(buffer.isNotEmpty())
        val digest = MessageDigest.getInstance("SHA-256")
        val expectedLength = file.length()
        if (expectedLength > MAX_BYTES) throw IOException("Cached APK exceeds download limit")
        file.inputStream().use { input ->
            var scanned = 0L
            while (true) {
                checkpoint()
                val count = minOf(buffer.size.toLong(), expectedLength - scanned + 1L).toInt()
                val n = input.read(buffer, 0, count)
                if (n < 0) break
                checkpoint()
                if (n.toLong() > expectedLength - scanned) throw IOException("Cached APK changed while verifying")
                digest.update(buffer, 0, n)
                scanned += n
            }
            if (scanned != expectedLength) throw IOException("Cached APK changed while verifying")
        }
        checkpoint()
        return hex(digest.digest())
    }

    /** Fixed-width lowercase digest encoding without per-byte Formatter allocation. */
    internal fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val result = CharArray(bytes.size * 2)
        bytes.forEachIndexed { i, byte ->
            val value = byte.toInt() and 0xff
            result[i * 2] = digits[value ushr 4]
            result[i * 2 + 1] = digits[value and 0xf]
        }
        return String(result)
    }

    /** A complete earlier download is reusable only when every byte still matches. */
    fun matches(
        file: File, release: UpdateRelease, buffer: ByteArray? = null, checkpoint: () -> Unit = {},
    ): Boolean {
        if (!file.isFile) return false
        val length = file.length()
        if (length !in 1..MAX_BYTES || (release.apkSize != null && length != release.apkSize)) return false
        return sha256(file, buffer ?: ByteArray(BUFFER_SIZE), checkpoint).equals(release.sha256, ignoreCase = true)
    }

    /**
     * The release's APK when every byte is already here, checked earlier or not. Files that can't
     * become it are removed: a damaged APK, and a partial that is as long as the release or longer
     * but holds other bytes. An unfinished partial stays, to be resumed.
     */
    fun complete(
        directory: File, release: UpdateRelease, buffer: ByteArray, checkpoint: () -> Unit,
    ): File? {
        checkpoint()
        val verified = File(directory, verifiedName(release))
        if (matches(verified, release, buffer, checkpoint)) return verified
        checkpoint()
        verified.delete()
        val partial = File(directory, partialName(release))
        if (partial.length() > MAX_BYTES) partial.delete()
        if (matches(partial, release, buffer, checkpoint)) return partial
        checkpoint()
        if (discardIncomplete(partial.length(), release.apkSize)) partial.delete()
        return null
    }

    internal fun discardIncomplete(length: Long, expectedSize: Long?): Boolean =
        length >= MAX_BYTES || (expectedSize != null && length >= expectedSize)
}
