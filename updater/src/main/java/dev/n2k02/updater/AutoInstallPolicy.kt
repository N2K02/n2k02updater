package dev.n2k02.updater

/** A separate, read-only host guard; absence or an exception must never enable automatic installs. */
interface UpdateAutoInstallGuard {
    /** Read-only preflight. Unknown state returns false. */
    suspend fun isIdleForAutomaticUpdate(): Boolean

    /** Reserve the final idle install boundary against new app-owned sessions.
     * Return null if an operation is active or the reservation cannot be proven.
     * Never stop, cancel, or manipulate a user session to obtain this lease.
     */
    suspend fun tryAcquireInstallLease(): UpdateAutoInstallLease?
}

interface UpdateAutoInstallLease : AutoCloseable {
    /** Final read-only recheck after staging and immediately before commit. */
    suspend fun isStillIdle(): Boolean
}


internal object AutoInstallPolicy {
    private val digest = Regex("[a-fA-F0-9]{64}")

    fun validRelease(release: UpdateRelease, installed: Long): Boolean =
        release.versionCode > installed && release.sha256?.matches(digest) == true &&
            release.apkSize?.let { it in 1..UpdateCacheFiles.MAX_BYTES } != false

    fun identity(release: UpdateRelease): String =
        "${UpdateOfferPolicy.skippedKey(release)}:${release.versionCode}:${release.sha256.orEmpty().lowercase()}"

    fun eligible(
        enabled: Boolean, hostGuardPresent: Boolean, authorized: Boolean, unmetered: Boolean,
        release: UpdateRelease, installed: Long, skipped: String?, manualRequired: String?,
    ): Boolean = enabled && hostGuardPresent && authorized && unmetered &&
        validRelease(release, installed) && UpdateOfferPolicy.shouldOffer(release, skipped, false) &&
        identity(release) != manualRequired
}
