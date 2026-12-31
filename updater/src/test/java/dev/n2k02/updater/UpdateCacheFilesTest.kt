package dev.n2k02.updater

import java.io.File
import java.io.RandomAccessFile
import java.net.SocketException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateCacheFilesTest {
    @get:Rule val folder = TemporaryFolder()

    private val content = "signed apk bytes".toByteArray()
    private fun release(code: Long, sha: String, size: Long? = content.size.toLong()) = UpdateRelease(
        tag = "v$code", versionCode = code, notes = emptyList(),
        apkUrl = "https://github.com/N2K02/App/releases/download/v$code/App.apk",
        apkSize = size, sha256 = sha, experimental = false,
    )

    private fun file(name: String, bytes: ByteArray = content): File =
        folder.newFile(name).apply { writeBytes(bytes) }

    @Test fun pruneRemovesOldApksAndKeepsThePendingRelease() {
        val pending = release(30, "b".repeat(64))
        val keepApk = file(UpdateCacheFiles.verifiedName(pending))
        val keepPart = file(UpdateCacheFiles.partialName(pending))
        val oldApk = file(UpdateCacheFiles.verifiedName(release(20, "a".repeat(64))))
        val oldPart = file(UpdateCacheFiles.partialName(release(10, "c".repeat(64))))
        val unrelated = file("notes.txt")

        assertEquals(2, UpdateCacheFiles.prune(folder.root, pending))
        assertTrue(keepApk.exists() && keepPart.exists() && unrelated.exists())
        assertFalse(oldApk.exists() || oldPart.exists())
    }

    @Test fun pruneWithoutPendingReleaseClearsEveryApkAndToleratesMissingFolder() {
        file(UpdateCacheFiles.verifiedName(release(20, "a".repeat(64))))
        assertEquals(1, UpdateCacheFiles.prune(folder.root, null))
        assertEquals(0, UpdateCacheFiles.prune(File(folder.root, "missing"), null))
    }

    @Test fun earlierDownloadIsReusedOnlyWhenEveryByteMatches() {
        val apk = file("verified.apk")
        val sha = UpdateCacheFiles.sha256(apk)
        assertTrue(UpdateCacheFiles.matches(apk, release(30, sha)))
        assertTrue(UpdateCacheFiles.matches(apk, release(30, sha.uppercase(), size = null)))
        assertFalse(UpdateCacheFiles.matches(apk, release(30, "0".repeat(64))))
        assertFalse(UpdateCacheFiles.matches(apk, release(30, sha, size = 1L)))
        assertFalse(UpdateCacheFiles.matches(File(folder.root, "none.apk"), release(30, sha)))
        apk.writeBytes(ByteArray(content.size))
        assertFalse(UpdateCacheFiles.matches(apk, release(30, sha)))
    }

    @Test fun sha256MatchesKnownVector() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            UpdateCacheFiles.sha256(file("abc", "abc".toByteArray())),
        )
    }

    @Test fun lateProgressNeverRevivesACancelledDownload() {
        val release = release(30, "a".repeat(64))
        val running = UpdateStatus.Downloading(release, 0.2f)
        assertEquals(UpdateStatus.Downloading(release, 0.5f), UpdateOfferPolicy.progress(running, release, 0.5f))
        val cancelled = UpdateStatus.Available(release)
        assertEquals(cancelled, UpdateOfferPolicy.progress(cancelled, release, 0.5f))
        val other = UpdateStatus.Downloading(release(31, "b".repeat(64)), 0.1f)
        assertEquals(other, UpdateOfferPolicy.progress(other, release, 0.5f))
    }

    @Test fun successfulCheckReportsUpToDateButNeverForASkippedRelease() {
        val release = release(30, "a".repeat(64))
        assertEquals(UpdateStatus.Current, UpdateOfferPolicy.checkSuccess(null, null))
        assertEquals(UpdateStatus.Available(release), UpdateOfferPolicy.checkSuccess(release, release))
        assertEquals(UpdateStatus.Idle, UpdateOfferPolicy.checkSuccess(release, null))
    }

    @Test fun droppedConnectionsRetryAndRateLimitsExplainThemselves() {
        assertTrue(DownloadRetryPolicy.shouldRetry(SocketException("Connection reset"), 0))
        assertFalse(DownloadRetryPolicy.shouldRetry(SocketException("Connection reset"), 3))
        assertTrue(GitHubReleaseSource.requestFailure(403).contains("Try again in about an hour"))
        assertTrue(GitHubReleaseSource.requestFailure(500).contains("HTTP 500"))
    }
    @Test fun oversizedCachedApkIsRejectedBeforeHashing() {
        val apk = folder.newFile("oversized.apk")
        RandomAccessFile(apk, "rw").use { it.setLength(UpdateCacheFiles.MAX_BYTES + 1) }
        try {
            var hashed = false
            assertFalse(UpdateCacheFiles.matches(apk, release(30, "a".repeat(64), size = null),
                checkpoint = { hashed = true }))
            assertFalse("Do not scan a file above the cache limit", hashed)
        } finally {
            apk.delete()
        }
    }

    @Test fun digestHexMatchesLegacyEncodingForAllByteValues() {
        val bytes = ByteArray(256) { it.toByte() }
        assertEquals(bytes.joinToString("") { "%02x".format(it) }, UpdateCacheFiles.hex(bytes))
    }
    @Test fun cancelledCachedHashLeavesCompletePartialIntactForRecovery() {
        val bytes = ByteArray(300_000) { (it * 31).toByte() }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val release = release(30, hash, bytes.size.toLong())
        val candidate = file(UpdateCacheFiles.partialName(release), bytes)
        var checkpoints = 0
        try {
            UpdateCacheFiles.complete(folder.root, release, ByteArray(UpdateCacheFiles.BUFFER_SIZE)) {
                if (++checkpoints == 5) throw CancellationException("cancel cached scan")
            }
            org.junit.Assert.fail("must not finish cached scan after cancellation")
        } catch (_: CancellationException) { }
        assertTrue(candidate.exists())
        assertFalse(File(folder.root, UpdateCacheFiles.verifiedName(release)).exists())
        assertEquals(candidate, UpdateCacheFiles.complete(folder.root, release,
            ByteArray(UpdateCacheFiles.BUFFER_SIZE)) {})
    }
    @Test fun unmatchedPartialAtTheMaximumCannotBeResumedEvenWhenSizeIsUnknown() {
        assertFalse(UpdateCacheFiles.discardIncomplete(UpdateCacheFiles.MAX_BYTES - 1, null))
        assertTrue(UpdateCacheFiles.discardIncomplete(UpdateCacheFiles.MAX_BYTES, null))
        assertTrue(UpdateCacheFiles.discardIncomplete(100, 100))
        assertFalse(UpdateCacheFiles.discardIncomplete(99, 100))
    }

    @Test fun growingCachedFileCannotExtendHashPastInitialLength() {
        val apk = file("changing", ByteArray(8) { 1 })
        var calls = 0
        try {
            UpdateCacheFiles.sha256(apk, ByteArray(4)) {
                if (++calls == 2) apk.appendBytes(byteArrayOf(9))
            }
            org.junit.Assert.fail("must not hash bytes beyond initial file length")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("changed while verifying"))
        }
    }
}
