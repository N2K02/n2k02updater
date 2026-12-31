package dev.n2k02.updater

import java.util.concurrent.atomic.AtomicLong

/** Distinguish cancelled downloads from immediate retries of the very same release. */
internal class DownloadGeneration {
    private val active = AtomicLong()

    fun begin(): Long = active.incrementAndGet()
    fun invalidate() { active.incrementAndGet() }
    fun isCurrent(token: Long): Boolean = active.get() == token

    fun progress(token: Long, current: UpdateStatus, release: UpdateRelease, value: Float?): UpdateStatus =
        if (isCurrent(token)) UpdateOfferPolicy.progress(current, release, value) else current
}
