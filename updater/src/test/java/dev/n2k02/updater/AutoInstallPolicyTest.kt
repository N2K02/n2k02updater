package dev.n2k02.updater

import org.junit.Assert.*
import org.junit.Test

class AutoInstallPolicyTest {
    @Test fun nativeInstallSessionRejectsStaleOrDeniedAccess() {
        val policy = NativeMetadataScanner
        assertFalse(policy.installReady(2000, 13, 0, false))
        assertFalse(policy.installReady(2000, 13, -1, true))
        assertFalse(policy.installReady(0, 13, 0, true))
        if (System.getProperty("n2k02.updater.metadata.native.required") == "true") {
            assertTrue(policy.installReady(2000, 13, 0, true))
        }
    }

    private val newer = UpdateRelease("experimental-pr-1-run-9", 100009L, listOf("Improved playback"),
        "https://github.com/example/example/releases/download/test/update.apk", 30_000_000L,
        "a".repeat(64), true)
    private fun allowed(
        enabled: Boolean = true, guard: Boolean = true, authorized: Boolean = true,
        unmetered: Boolean = true, release: UpdateRelease = newer, installed: Long = 100008,
        skipped: String? = null, manual: String? = null,
    ) = AutoInstallPolicy.eligible(enabled, guard, authorized, unmetered, release, installed, skipped, manual)

    @Test fun strictlyOptInAndFailClosed() {
        assertTrue(allowed())
        for (i in 0..3) {
            val flags = BooleanArray(4) { it != i }
            assertFalse(allowed(flags[0], flags[1], flags[2], flags[3]))
        }
    }
    @Test fun requireNewSignedReleaseMetadata() {
        assertFalse(allowed(installed = newer.versionCode))
        assertFalse(allowed(installed = newer.versionCode + 1))
        assertFalse(allowed(release = newer.copy(sha256 = null)))
        assertFalse(allowed(release = newer.copy(sha256 = "invalid")))
        assertFalse(allowed(release = newer.copy(apkSize = 0)))
        assertFalse(allowed(release = newer.copy(apkSize = UpdateCacheFiles.MAX_BYTES + 1)))
    }
    @Test fun blockedOrSkippedVersionNeverRetriedAutomatically() {
        assertFalse(allowed(skipped = UpdateOfferPolicy.skippedKey(newer)))
        assertFalse(allowed(manual = AutoInstallPolicy.identity(newer)))
        val next = newer.copy(tag = "experimental-pr-1-run-10", versionCode = 100010, sha256 = "b".repeat(64))
        assertTrue(allowed(release = next, manual = AutoInstallPolicy.identity(newer)))
        assertNotEquals(AutoInstallPolicy.identity(newer), AutoInstallPolicy.identity(newer.copy(experimental = false)))
    }
}
