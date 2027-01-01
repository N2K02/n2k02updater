package dev.n2k02.updater

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class AutoInstallPolicyTest {
    private fun source(path: String) = listOf(File(path), File("../$path")).first { it.isFile }.readText()
    @Test fun manualInstallationIsTheOnlyPath() {
        val root = "updater/src/main/"
        val controller = source(root + "java/dev/n2k02/updater/UpdaterController.kt")
        val screen = source(root + "java/dev/n2k02/updater/UpdateScreen.kt")
        val manifest = source(root + "AndroidManifest.xml")
        val build = source("updater/build.gradle.kts")
        for (removed in listOf("configureAutoInstall", "setAutoInstallEnabled", "autoInstallEnabled",
            "autoInstallAvailable", "autoInstallRunning", "autoInstallNotice", "UpdateAutoInstallGuard")) {
            assertFalse("Removed automatic installer API: $removed", controller.contains(removed))
        }
        val sources = listOf(File(root), File("../$root")).first { it.isDirectory }
        for (removed in listOf("SelfUpdateUserService.kt", "ISelfUpdateService.aidl", "AutoInstallPolicy.kt")) {
            assertFalse(sources.walkTopDown().any { it.name == removed })
        }
        assertFalse(source("updater/consumer-rules.pro").contains("SelfUpdateUserService"))
        assertFalse(source(root + "java/dev/n2k02/updater/BoundedReleaseMetadata.kt").contains("nativeInstallReady"))
        assertFalse(listOf(File("native/metadata"), File("../native/metadata")).any { it.exists() })
        assertFalse(build.contains("buildMetadataJni"))
        assertFalse(source(root + "java/dev/n2k02/updater/BoundedReleaseMetadata.kt").contains("NativeMetadataScanner"))
        assertFalse(build.contains("aidl = true"))
        assertTrue(controller.contains("?.cancel(0x4e324b02)"))
        assertFalse(controller.contains("attemptAutomaticInstallation"))
        assertFalse(controller.contains("ShizukuAutoInstaller"))
        assertFalse(screen.contains("Automatic installation (Shizuku)"))
        assertFalse(manifest.contains("AutoUpdateJobService"))
        assertFalse(build.contains("dev.rikka.shizuku"))
        assertTrue(controller.contains("installer.install(activity, file, guard)"))
    }
}
