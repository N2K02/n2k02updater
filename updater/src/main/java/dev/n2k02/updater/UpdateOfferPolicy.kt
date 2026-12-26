package dev.n2k02.updater

/**
 * Pure policy for optional automatic checks and skipped releases.
 * Manual checks always bypass the interval and skipped-version preference.
 */
object UpdateOfferPolicy {
    const val DEFAULT_INTERVAL_MS = 12L * 60 * 60 * 1000
    const val FAILURE_RETRY_INTERVAL_MS = 15L * 60 * 1000

    /** Failed background checks retry sooner than healthy ones; avoid retry storms. */
    fun retryInterval(previousAttemptFailed: Boolean): Long =
        if (previousAttemptFailed) FAILURE_RETRY_INTERVAL_MS else DEFAULT_INTERVAL_MS

    fun isDue(nowMillis: Long, lastCheckMillis: Long, intervalMillis: Long = DEFAULT_INTERVAL_MS): Boolean {
        require(intervalMillis > 0)
        return lastCheckMillis <= 0L || nowMillis < lastCheckMillis ||
            nowMillis - lastCheckMillis >= intervalMillis
    }

    fun skippedKey(release: UpdateRelease): String =
        (if (release.experimental) "experimental:" else "stable:") + release.tag

    fun shouldOffer(release: UpdateRelease, skippedTag: String?, manual: Boolean): Boolean =
        manual || (skippedTag != release.tag && skippedTag != skippedKey(release))
    /**
     * Result of a check that reached GitHub. A skipped release must not read as "up to date",
     * so only a check that found nothing newer reports Current.
     */
    fun checkSuccess(found: UpdateRelease?, offered: UpdateRelease?): UpdateStatus = when {
        offered != null -> UpdateStatus.Available(offered)
        found == null -> UpdateStatus.Current
        else -> UpdateStatus.Idle
    }

    /**
     * Late progress from a cancelled transfer must not bring back its Downloading state:
     * nothing would be running behind it and further checks would be refused.
     */
    fun progress(current: UpdateStatus, release: UpdateRelease, progress: Float?): UpdateStatus =
        if (current is UpdateStatus.Downloading && current.release == release)
            UpdateStatus.Downloading(release, progress)
        else current

    /** Background checks fail quietly; explicit user checks report the error. */
    fun checkFailure(manual: Boolean, diagnostics: String?): UpdateStatus =
        if (manual) UpdateStatus.Failed("Could not check for updates", diagnostics)
        else UpdateStatus.Idle
}
