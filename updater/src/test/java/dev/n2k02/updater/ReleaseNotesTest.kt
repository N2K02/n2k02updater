package dev.n2k02.updater

import org.junit.Assert.assertEquals
import org.junit.Test

class ReleaseNotesTest {
    @Test fun currentSectionOnly() {
        val body = """
            ## App v3
            Version code: 123
            ### What's new
            - Added: A new useful option.
            - Fixed: A startup problem.
            ### Install
            - Download the APK below.
            ### Previous notes
            - Old feature.
            _Built from abc_
        """.trimIndent()
        assertEquals(listOf("Added: A new useful option.", "Fixed: A startup problem."), ReleaseNotes.fromBody(body))
    }

    @Test fun legacyBulletsExcludeMetadataAndLimit() {
        val body = "Version code: 123\n- Fixed: startup\n- Built from abc\n" +
            (1..15).joinToString("\n") { "- Improved: item $it" }
        val result = ReleaseNotes.fromBody(body)
        assertEquals(8, result.size)
        assertEquals("Fixed: startup", result.first())
        assertEquals("Improved: item 7", result.last())
    }

    @Test fun legacyHistoryIsNotCombined() {
        assertEquals(listOf("Fixed: current"), ReleaseNotes.fromBody(
            "- Fixed: current\n## Previous releases\n- Fixed: old"))
        assertEquals(listOf("Fixed: current"), ReleaseNotes.fromBody(
            "## What's new\n- Fixed: current\n## What's new\n- Fixed: old"))
    }

    @Test fun publishedEntriesStripMetadataAndDuplicates() {
        assertEquals(listOf("Useful fix"), ReleaseNotes.fromEntries(
            listOf("Version code: 90", "- Useful fix", "• Useful fix", "Download the APK below", "x".repeat(300))))
    }
}
