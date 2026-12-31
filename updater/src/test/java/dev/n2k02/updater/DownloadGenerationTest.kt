package dev.n2k02.updater

import org.junit.Assert.*
import org.junit.Test

class DownloadGenerationTest {
    private val release = UpdateRelease("v2", 2L, emptyList(), "https://example.org/app.apk",
        1000L, "0".repeat(64), false)

    @Test fun lateProgressFromCancelledSameReleaseCannotChangeReplacementState() {
        val generation = DownloadGeneration()
        val first = generation.begin()
        val current = UpdateStatus.Downloading(release, null)
        generation.invalidate()
        assertSame(current, generation.progress(first, current, release, 0.9f))
        val replacement = generation.begin()
        assertFalse(generation.isCurrent(first))
        assertTrue(generation.isCurrent(replacement))
        assertSame(current, generation.progress(first, current, release, 0.9f))
        assertEquals(UpdateStatus.Downloading(release, 0.2f),
            generation.progress(replacement, current, release, 0.2f))
        generation.invalidate()
        assertSame(current, generation.progress(replacement, current, release, 1f))
    }
}
