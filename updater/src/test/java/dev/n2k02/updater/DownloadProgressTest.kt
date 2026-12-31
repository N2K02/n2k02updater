package dev.n2k02.updater

import org.junit.Assert.*
import org.junit.Test

class DownloadProgressTest {
    @Test fun burstOfSmallReadsDoesNotFloodUiAndFinalVerifiedStateIsImmediate() {
        val total = 20L * 1024 * 1024
        val events = mutableListOf<Float?>()
        var now = 0L
        val p = DownloadProgress(total, { events += it }) { now }
        p.start(0L)
        var received = 0L
        var reads = 0
        while (received < total) {
            received += 8192
            now += 50_000L
            reads++
            p.advance(received)
        }
        assertEquals(2560, reads)
        assertTrue(events.size in 2..5)
        assertTrue(events.filterNotNull().zipWithNext().all { (a, b) -> a < b })
        assertTrue(events.last()!! < 1f)
        p.verified()
        assertEquals(1f, events.last())
        println("20 MiB / $reads socket reads: ${events.size} progress emissions including verified completion")
    }

    @Test fun slowMovementWithinOnePercentStillReportsWithoutATimer() {
        val events = mutableListOf<Float?>()
        var now = 0L
        val p = DownloadProgress(1_000_000, { events += it }) { now }
        p.start(0L)
        p.advance(1000)
        now += 500_000_000L
        p.advance(2000)
        assertEquals(2, events.size)
        now += 600_000_000L
        p.advance(3000)
        assertEquals(3, events.size)
        assertEquals(0.003f, events.last()!!, 0.00001f)
        // With no read callback there is no timer and nothing emits.
        now += 5_000_000_000L
        assertEquals(3, events.size)
    }

    @Test fun unknownLengthIsIndeterminateUntilVerifiedAndResumeNeverRoundsToComplete() {
        val events = mutableListOf<Float?>()
        val unknown = DownloadProgress(null, { events += it }) { 0L }
        unknown.start(0)
        repeat(100) { unknown.advance((it * 4096).toLong()) }
        unknown.verified()
        assertEquals(listOf<Float?>(null, 1f), events)
        val resume = DownloadProgress(UpdateCacheFiles.MAX_BYTES, { events += it }) { 0L }
        resume.start(UpdateCacheFiles.MAX_BYTES - 1)
        resume.advance(UpdateCacheFiles.MAX_BYTES)
        assertTrue(events.last()!! < 1f)
        resume.verified()
        assertEquals(1f, events.last())
    }
}
