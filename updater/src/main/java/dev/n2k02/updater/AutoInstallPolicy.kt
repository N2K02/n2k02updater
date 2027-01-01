package dev.n2k02.updater

/** Legacy host API only; the updater no longer performs automatic installations. */
@Deprecated("Updates require manual installation")
interface UpdateAutoInstallGuard {
    /** Read-only preflight. Unknown state returns false. */
    suspend fun isIdleForAutomaticUpdate(): Boolean

    /** Reserve the final idle install boundary against new app-owned sessions.
     * Return null if an operation is active or the reservation cannot be proven.
     * Never stop, cancel, or manipulate a user session to obtain this lease.
     */
    suspend fun tryAcquireInstallLease(): UpdateAutoInstallLease?
}

@Deprecated("Updates require manual installation")
interface UpdateAutoInstallLease : AutoCloseable {
    /** Final read-only recheck after staging and immediately before commit. */
    suspend fun isStillIdle(): Boolean
}


