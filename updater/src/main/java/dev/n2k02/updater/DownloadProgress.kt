package dev.n2k02.updater

/**
 * Report only meaningful changes rather than one StateFlow/Compose update for
 * every socket buffer. No timer is started; a slow transfer still reports
 * movement roughly every second while bytes arrive. Completion is emitted
 * only after verification and atomic promotion of the APK.
 */
internal class DownloadProgress(
    private val total: Long?,
    private val emit: (Float?) -> Unit,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private var last: Float? = null
    private var lastAt = 0L
    private var firstAdvance = true

    fun start(received: Long) = report(fraction(received))

    fun advance(received: Long) {
        val size = total ?: return
        if (received >= size) return
        val next = fraction(received) ?: return
        val previous = last ?: return
        if (next <= previous) return
        val elapsed = nowNanos() - lastAt
        val changedPercent = (next * 100).toInt() != (previous * 100).toInt()
        if (firstAdvance || (elapsed >= MIN_INTERVAL_NS && (changedPercent || elapsed >= HEARTBEAT_NS))) {
            firstAdvance = false
            report(next)
        }
    }

    fun verified() = report(1f)

    private fun fraction(received: Long): Float? = total?.takeIf { it > 0L }?.let {
        // Float rounding of a nearly complete large download must not show 100% prematurely.
        (received.toDouble() / it).toFloat().coerceIn(0f, 0.9999f)
    }

    private fun report(progress: Float?) {
        last = progress
        lastAt = nowNanos()
        emit(progress)
    }

    companion object {
        internal const val MIN_INTERVAL_NS = 100_000_000L
        internal const val HEARTBEAT_NS = 1_000_000_000L
    }
}
