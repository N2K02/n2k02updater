package dev.n2k02.updater.smoke

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class)
class ArneUpdaterSmokeTest {
    @get:Rule val compose = createAndroidComposeRule<SmokeActivity>()

    @Test fun realUpdatePageDownloadsAndVerifiesSyntheticSignedNewerApk() {
        val accelerate = "Accelerated Wi-Fi download (experimental)"
        compose.waitUntil(90_000) {
            compose.onAllNodesWithText(accelerate).fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText(accelerate).performScrollTo().performClick()
        compose.onNodeWithText("Accelerated Wi-Fi download?").assertIsDisplayed()
        compose.onNodeWithText("Accelerate").performClick()
        compose.waitUntil(150_000) {
            compose.onAllNodesWithText("Install update").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText("Ready to install").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Install update").performScrollTo().assertIsDisplayed()
        // A successful exact-range transfer proves native load: the core preflight
        // declines if Rust is unavailable, and Wi-Fi selection cannot fall back.
        android.util.Log.i("UpdaterArneSmoke", "ARNE_UPDATER_NATIVE_OK")
        // Host guard denies installation; the synthetic fixture is tested only up to verified Ready.
    }
}
