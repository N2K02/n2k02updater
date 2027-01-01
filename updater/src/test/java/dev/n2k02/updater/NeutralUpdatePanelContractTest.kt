package dev.n2k02.updater

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class NeutralUpdatePanelContractTest {
    @Test fun broadPanelsUsePairedSurfaceAndCompactAccentOnly() {
        val file = listOf(File("src/main/java/dev/n2k02/updater/UpdateScreen.kt"),
            File("updater/src/main/java/dev/n2k02/updater/UpdateScreen.kt")).first { it.isFile }
        val ui = file.readText()
        val status = ui.substringAfter("private fun StatusPanel(")
        val details = ui.substringAfter("private fun ExpandableDetailsCard(").substringBefore("private fun StatusPanel(")
        assertTrue(status.contains("color = MaterialTheme.colorScheme.surfaceContainerHigh"))
        assertTrue(status.contains("contentColor = MaterialTheme.colorScheme.onSurface"))
        assertTrue(status.contains("UpdatePanelAccent.PRIMARY -> MaterialTheme.colorScheme.primary"))
        assertTrue(status.contains("UpdatePanelAccent.SUCCEEDED -> MaterialTheme.colorScheme.tertiary"))
        assertTrue(status.contains("UpdatePanelAccent.ATTENTION -> MaterialTheme.colorScheme.error"))
        assertTrue(details.contains("containerColor = MaterialTheme.colorScheme.surfaceContainerHigh"))
        assertTrue(details.contains("contentColor = MaterialTheme.colorScheme.onSurface"))
        assertTrue(details.contains("tint = if (isError) MaterialTheme.colorScheme.error"))
        for (tint in listOf("primaryContainer", "tertiaryContainer", "errorContainer")) {
            assertFalse(status.contains(tint))
            assertFalse(details.contains(tint))
        }
        assertTrue(status.contains("text = when (phase)"))
        assertTrue(ui.contains("CenteredAction(primaryIcon, current.primaryActionLabel())"))
    }
}
