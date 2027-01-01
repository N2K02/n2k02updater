package dev.n2k02.updater

import org.junit.Assert.*
import org.junit.Test

class UpdatePagePresentationTest {
    @Test fun failedAcceleratedDownloadOffersNormalDownloadWithMeteredConfirmation() {
        val failed = UpdateStatus.Failed("Download did not finish", release = offer,
            retryAction = UpdateRetryAction.DOWNLOAD, acceleratedDownloadFailed = true)
        assertEquals("Normal download", failed.primaryActionLabel())
        for (size in listOf(null, 1024L, 50L * 1024 * 1024)) {
            assertTrue(requiresMeteredDownloadConfirmation(size, true, true))
            assertFalse(requiresMeteredDownloadConfirmation(size, false, true))
        }
        assertFalse(requiresMeteredDownloadConfirmation(1024L, true, false))
        assertTrue(requiresMeteredDownloadConfirmation(20L * 1024 * 1024, true, false))
    }
    private val offer = UpdateRelease(
        tag = "v4.0", versionCode = 400L, notes = listOf("Stability"),
        apkUrl = "https://example.org/app.apk", apkSize = 1024L,
        sha256 = "a".repeat(64), experimental = false,
    )

    @Test fun eachLifecycleStateMapsToOneStableAnimationPhase() {
        val expectations = listOf(
            UpdateStatus.Idle to UpdatePagePhase.IDLE,
            UpdateStatus.Checking to UpdatePagePhase.CHECKING,
            UpdateStatus.Current to UpdatePagePhase.CURRENT,
            UpdateStatus.Available(offer) to UpdatePagePhase.AVAILABLE,
            UpdateStatus.Downloading(offer, null) to UpdatePagePhase.DOWNLOADING,
            UpdateStatus.Downloading(offer, 0.25f) to UpdatePagePhase.DOWNLOADING,
            UpdateStatus.Ready(offer) to UpdatePagePhase.READY,
            UpdateStatus.NeedsInstallPermission(offer) to UpdatePagePhase.PERMISSION,
            UpdateStatus.Failed("offline") to UpdatePagePhase.FAILED,
        )
        expectations.forEach { (state, phase) -> assertEquals(phase, state.pagePhase()) }
    }

    @Test fun primaryActionReflectsActualAllowedRecovery() {
        assertEquals("Check again", UpdateStatus.Current.primaryActionLabel())
        assertEquals("Download update", UpdateStatus.Available(offer).primaryActionLabel())
        assertEquals("Install update", UpdateStatus.Ready(offer).primaryActionLabel())
        assertEquals("Allow installation", UpdateStatus.NeedsInstallPermission(offer).primaryActionLabel())
        assertEquals("Retry download", UpdateStatus.Failed("error", release = offer,
            retryAction = UpdateRetryAction.DOWNLOAD).primaryActionLabel())
        assertEquals("Retry installation", UpdateStatus.Failed("error", release = offer,
            retryAction = UpdateRetryAction.INSTALL).primaryActionLabel())
        assertEquals("Check again", UpdateStatus.Failed("error",
            retryAction = UpdateRetryAction.DOWNLOAD).primaryActionLabel())
    }
    @Test fun everyPhaseHasAnExplicitBoundedIconAccent() {
        val expected = mapOf(
            UpdatePagePhase.IDLE to UpdatePanelAccent.NEUTRAL,
            UpdatePagePhase.CHECKING to UpdatePanelAccent.PRIMARY,
            UpdatePagePhase.CURRENT to UpdatePanelAccent.SUCCEEDED,
            UpdatePagePhase.AVAILABLE to UpdatePanelAccent.PRIMARY,
            UpdatePagePhase.DOWNLOADING to UpdatePanelAccent.PRIMARY,
            UpdatePagePhase.READY to UpdatePanelAccent.PRIMARY,
            UpdatePagePhase.PERMISSION to UpdatePanelAccent.ATTENTION,
            UpdatePagePhase.FAILED to UpdatePanelAccent.ATTENTION,
        )
        assertEquals(expected, UpdatePagePhase.entries.associateWith { it.panelAccent() })
    }
}
