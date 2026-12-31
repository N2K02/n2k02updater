package dev.n2k02.updater

import android.graphics.Bitmap
import androidx.compose.material3.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class RenderedLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun lightNormal() = render(false, 1f, "light-normal")
    @Test fun darkLargeText() = render(true, 1.3f, "dark-large")

    private fun render(dark: Boolean, scale: Float, name: String) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config = UpdateConfig("example/demo", context.packageName, 1L, experimentalEnabled = true)
        val release = UpdateRelease("v2.0", 20L, listOf("Synthetic release notes"),
            "https://example.invalid/app.apk", 100_000L, "a".repeat(64), false)
        val prefs = context.getSharedPreferences("render-$name", Context.MODE_PRIVATE)
        prefs.edit().clear().putString(UpdateOfferSnapshot.KEY, UpdateOfferSnapshot.encode(config, release))
            .putLong("lastCheck", System.currentTimeMillis()).commit()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val controller = UpdaterController(context, config, offerPreferences = prefs, scope = scope)
            compose.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                        Surface {
                            N2K02UpdatePage(controller, UpdateInstallGuard { false },
                                experimentalEnabled = true, onExperimentalEnabledChange = {})
                        }
                    }
                }
            }
            compose.onNodeWithText("Installed").assertIsDisplayed()
            compose.onNodeWithText("Last updated").assertIsDisplayed()
            compose.onNodeWithText("Last checked").assertIsDisplayed()
            compose.onNodeWithText("New update available").performScrollTo().assertIsDisplayed()
            capture(name, scale)
            val skip = compose.onNodeWithText("Skip this version").performScrollTo().assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            val download = compose.onNode(hasText("Download", substring = true) and hasClickAction())
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Download and Skip must not overlap", skip.right <= download.left)
            capture("$name-actions", scale)
            assertTrue("Fixture should remain local", controller.status.value is UpdateStatus.Available)
        } finally {
            scope.cancel()
        }
    }

    // These are first-run evidence, not hand-authored pixel goldens or a device startup benchmark.
    private fun capture(name: String, fontScale: Float) {
        val started = System.nanoTime()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val elapsed = System.nanoTime() - started
        assertTrue(bitmap.width > 0 && bitmap.height > 0)
        val colors = (0..9).flatMap { y -> (0..9).map { x ->
            bitmap.getPixel(x * (bitmap.width - 1) / 9, y * (bitmap.height - 1) / 9)
        } }.toSet()
        assertTrue("Rendered surface must not be blank", colors.size > 1)
        val module = File("updater").takeIf { it.isDirectory } ?: File(".")
        val directory = File(module, "build/reports/ui-screenshots").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        File(directory, "$name.txt").writeText(
            "renderer=Robolectric-native API 35\nfontScale=$fontScale\nwidth=${bitmap.width}\nheight=${bitmap.height}\ncaptureNanos=$elapsed\n"
        )
    }

}
