package dev.n2k02.updater

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Per-application update coordinator. The host should retain one instance while
 * the app process runs; do not recreate it on every Activity configuration change.
 * Only the host can start an installation, and host install guards are mandatory.
 */
class UpdaterController(
    context: Context,
    private val config: UpdateConfig,
    private val releaseSource: GitHubReleaseSource = GitHubReleaseSource(),
    private val publishedSource: PublishedUpdateSource? = null,
    private val installer: UpdaterInstaller = UpdaterInstaller(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
    private val offerPreferences: SharedPreferences? = null,
) {
    private val appContext = context.applicationContext
    private val downloader = VerifiedApkDownloader(appContext)
    private val offerCache = UpdateOfferCache(offerPreferences, config)
    private val mutableStatus = MutableStateFlow<UpdateStatus>(
        offerCache.restore()?.let { UpdateStatus.Available(it) } ?: UpdateStatus.Idle
    )
    val status: StateFlow<UpdateStatus> = mutableStatus

    private val mutableLastCheckedAt = MutableStateFlow(offerPreferences?.getLong("lastCheck", 0L) ?: 0L)
    /** Time of most recent attempted network check (successful or failed). */
    val lastCheckedAt: StateFlow<Long> = mutableLastCheckedAt

    private val mutableLastSuccessfulCheckAt = MutableStateFlow(
        offerPreferences?.getLong("lastSuccessfulCheck", 0L) ?: 0L
    )
    /** Time of most recent successful check, separate from failed attempts. */
    val lastSuccessfulCheckAt: StateFlow<Long> = mutableLastSuccessfulCheckAt

    private val mutableLastCheckFailed = MutableStateFlow(
        offerPreferences?.getBoolean("lastCheckFailed", false) ?: false
    )
    val lastCheckFailed: StateFlow<Boolean> = mutableLastCheckFailed

    private var operation: Job? = null
    private val downloadGeneration = DownloadGeneration()
    private var verifiedFile: File? = null
    private var installerOpened = false

    // Consent is per installed application and separate from release channel.
    // The default is disabled, even when Shizuku and existing permissions are detected.
    private val autoPrefs = appContext.getSharedPreferences("n2k02_self_update", Context.MODE_PRIVATE)
    private val mutableAutoEnabled = MutableStateFlow(autoPrefs.getBoolean("enabled", false))
    val autoInstallEnabled: StateFlow<Boolean> = mutableAutoEnabled
    private val mutableAutoAvailable = MutableStateFlow(false)
    val autoInstallAvailable: StateFlow<Boolean> = mutableAutoAvailable
    private val mutableAutoNotice = MutableStateFlow<String?>(null)
    val autoInstallNotice: StateFlow<String?> = mutableAutoNotice
    private val mutableAutoRunning = MutableStateFlow(false)
    val autoInstallRunning: StateFlow<Boolean> = mutableAutoRunning
    private var autoGuard: UpdateAutoInstallGuard? = null
    private var permissionJob: Job? = null
    private var consentGeneration = 0L
    private var autoCommitStarted = false

    /** Explicitly register a non-mutating host guard with a real idle-session reservation.
     * Existing manual-only hosts are unchanged and never gain silent installation.
     */
    fun configureAutoInstall(guard: UpdateAutoInstallGuard) {
        autoGuard = guard
        AutoUpdateJobs.register(appContext, this, mutableAutoEnabled.value)
        refreshAutoAvailability()
    }

    private fun refreshAutoAvailability() {
        mutableAutoAvailable.value = autoGuard != null && ShizukuAutoInstaller.available()
        // A revoked permission while the provider is present requires fresh opt-in.
        if (mutableAutoAvailable.value && mutableAutoEnabled.value && !ShizukuAutoInstaller.authorized()) {
            mutableAutoEnabled.value = false
            autoPrefs.edit().putBoolean("enabled", false).commit()
            AutoUpdateJobs.register(appContext, this, false)
        }
    }

    internal fun observeAutoAvailability(): AutoCloseable =
        ShizukuAutoInstaller.observeAvailability(::refreshAutoAvailability)

    /** Called only from the explicit toggle. Never opens a permission prompt on automatic checks. */
    fun setAutoInstallEnabled(enabled: Boolean) {
        consentGeneration++
        val generation = consentGeneration
        permissionJob?.cancel()
        if (!enabled) {
            mutableAutoEnabled.value = false
            autoPrefs.edit().putBoolean("enabled", false).commit()
            AutoUpdateJobs.register(appContext, this, false)
            if (mutableAutoRunning.value && !autoCommitStarted) cancel()
            return
        }
        refreshAutoAvailability()
        if (!mutableAutoAvailable.value) return
        permissionJob = scope.launch {
            if (!ShizukuAutoInstaller.requestAuthorization() || generation != consentGeneration ||
                autoGuard == null) {
                mutableAutoNotice.value = "Automatic installation not enabled: Shizuku shell permission is required."
                return@launch
            }
            if (!autoPrefs.edit().putBoolean("enabled", true).commit()) {
                mutableAutoNotice.value = "Could not save automatic installation preference."
                return@launch
            }
            mutableAutoEnabled.value = true
            AutoUpdateJobs.register(appContext, this@UpdaterController, true)
            mutableAutoNotice.value = null
            maybeScheduleAutoInstall()
        }
    }

    private fun unmeteredValidated(): Boolean = runCatching {
        val manager = appContext.getSystemService(ConnectivityManager::class.java)
        val caps = manager?.getNetworkCapabilities(manager.activeNetwork)
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }.getOrDefault(false)

    /** Process-local job admission. A host must initialize configuration and guard from Application. */
    internal fun beginScheduledAutoCheck(): Job? {
        if (!mutableAutoEnabled.value || autoGuard == null || !ShizukuAutoInstaller.authorized() ||
            operation?.isActive == true || !unmeteredValidated()) return null
        val previous = operation
        refreshIfDue()
        return operation?.takeIf { it !== previous && it.isActive }
    }

    internal fun stopScheduledAutoCheck(job: Job) {
        if (operation === job && !autoCommitStarted) {
            downloadGeneration.invalidate()
            job.cancel()
            operation = null
            val current = status.value
            if (current is UpdateStatus.Downloading) mutableStatus.value = UpdateStatus.Available(current.release)
        }
    }

    private fun maybeScheduleAutoInstall() {
        if (operation?.isActive == true || !mutableAutoEnabled.value || autoGuard == null) return
        val release = (mutableStatus.value as? UpdateStatus.Available)?.release ?: return
        operation = scope.launch { attemptAutomaticInstallation(release) }
    }

    private fun markManualRequired(release: UpdateRelease, message: String, notify: Boolean = true) {
        val identity = AutoInstallPolicy.identity(release)
        val first = autoPrefs.getString("notifiedManualRequired", null) != identity
        // A blocked version stays a manual update even if the session subsequently ends.
        // No notification storm or auto retry of a blocked version.
        autoPrefs.edit().putString("manualRequired", identity).commit()
        mutableAutoNotice.value = message
        if (notify && first && autoPrefs.edit().putString("notifiedManualRequired", identity).commit()) {
            AutoUpdateNotification.manualRequired(appContext)
        }
    }

    private suspend fun attemptAutomaticInstallation(release: UpdateRelease) {
        val guard = autoGuard ?: return
        if (!mutableAutoEnabled.value) return
        if (autoPrefs.getString("attemptedInstall", null) == AutoInstallPolicy.identity(release)) {
            if (mutableAutoEnabled.value && release.versionCode > liveConfig().installedVersionCode) {
                markManualRequired(release, "The previous installation has not been confirmed. Update manually.")
            }
            return
        }
        if (autoPrefs.getString("manualRequired", null) == AutoInstallPolicy.identity(release)) {
            mutableAutoNotice.value = "This update requires manual installation."
            return
        }
        if (!mutableAutoEnabled.value ||
            !AutoInstallPolicy.eligible(true, true, ShizukuAutoInstaller.authorized(), true,
                release, liveConfig().installedVersionCode, offerPreferences?.getString("skipped", null),
                autoPrefs.getString("manualRequired", null))) return
        if (mutableStatus.value != UpdateStatus.Available(release)) return
        mutableAutoRunning.value = true
        autoCommitStarted = false
        try {
            if (!guard.isIdleForAutomaticUpdate()) {
                markManualRequired(release, "An active session is using this app. Update manually when it has finished.")
                return
            }
            if (!unmeteredValidated()) return // no surprise cellular bytes
            val generation = downloadGeneration.begin()
            verifiedFile = null
            installerOpened = false
            mutableStatus.value = UpdateStatus.Downloading(release, null)
            val file = downloader.download(release, liveConfig()) { progress ->
                mutableStatus.update { current ->
                    downloadGeneration.progress(generation, current, release, progress)
                }
            }
            if (!downloadGeneration.isCurrent(generation)) return
            verifiedFile = file
            mutableStatus.value = UpdateStatus.Ready(release)
            if (!mutableAutoEnabled.value || !ShizukuAutoInstaller.authorized()) {
                markManualRequired(release, "Automatic installation unavailable. The verified APK is ready for manual installation.")
                return
            }
            if (!guard.isIdleForAutomaticUpdate()) {
                markManualRequired(release, "An active session is using this app. Update manually when it has finished.")
                return
            }
            val prepared = ShizukuAutoInstaller.prepare(appContext, file, release)
            try {
                val lease = guard.tryAcquireInstallLease()
                if (lease == null) {
                    markManualRequired(release, "An active session is using this app. Update manually when it has finished.")
                    return
                }
                lease.use {
                    if (!mutableAutoEnabled.value || !ShizukuAutoInstaller.authorized() ||
                        !it.isStillIdle() || !downloadGeneration.isCurrent(generation)) {
                        markManualRequired(release, "Automatic installation deferred. Update manually when it is safe.")
                        return
                    }
                    // Persistent one-attempt record before a self-replacement can kill this process.
                    if (!autoPrefs.edit().putString("attemptedInstall", AutoInstallPolicy.identity(release)).commit()) {
                        markManualRequired(release, "Could not save install state. Update manually.")
                        return
                    }
                    autoCommitStarted = true
                    mutableAutoNotice.value = "Installing verified update…"
                    prepared.commit()
                    if (isVersionInstalled(release.versionCode)) {
                        offerCache.clear()
                        mutableStatus.value = UpdateStatus.Current
                        verifiedFile = null
                    } else {
                        mutableStatus.value = UpdateStatus.Ready(release, "Installation submitted. Check the installed version before retrying.")
                        markManualRequired(release, "Installation was not confirmed. Check the installed version before updating manually.")
                    }
                }
            } finally {
                prepared.close()
            }
        } catch (cancel: CancellationException) {
            if (mutableStatus.value is UpdateStatus.Downloading) mutableStatus.value = UpdateStatus.Available(release)
            throw cancel
        } catch (_: Exception) {
            if (mutableStatus.value is UpdateStatus.Downloading) mutableStatus.value = UpdateStatus.Available(release)
            // Do not expose package-manager raw diagnostics, external URLs or paths.
            // A failed/ambiguous install is never automatically repeated.
            markManualRequired(release, "Automatic installation could not complete. Update manually.")
        } finally {
            autoCommitStarted = false
            mutableAutoRunning.value = false
        }
    }

    init {
        // Drop APKs of releases that are already installed or no longer offered.
        scope.launch(Dispatchers.IO) {
            UpdateCacheFiles.exclusive {
                // Read live status only after the active cache transfer has closed;
                // a pending release can change while this initial cleanup is waiting.
                val pending = when (val current = mutableStatus.value) {
                    is UpdateStatus.Available -> current.release
                    is UpdateStatus.Downloading -> current.release
                    is UpdateStatus.Ready -> current.release
                    is UpdateStatus.NeedsInstallPermission -> current.release
                    is UpdateStatus.Failed -> current.release
                    else -> null
                }
                runCatching { UpdateCacheFiles.prune(File(appContext.cacheDir, "n2k02-updates"), pending) }
            }
        }
    }

    /** Throttled automatic refresh that preserves pending downloads and install state. */
    fun refreshIfDue() {
        refreshAutoAvailability()
        check(manual = false)
        maybeScheduleAutoInstall()
    }

    /** Invoke from Activity.onResume without gating on Idle or Current. */
    fun onHostResume(activity: Activity, installGuard: UpdateInstallGuard) {
        refreshAutoAvailability()
        when (val current = status.value) {
            is UpdateStatus.NeedsInstallPermission -> {
                mutableStatus.value = InstallReturnPolicy.afterPermission(
                    current.release, installer.canRequestInstall(activity)
                )
            }
            is UpdateStatus.Ready -> {
                if (installerOpened) {
                    installerOpened = false
                    val next = InstallReturnPolicy.afterInstaller(
                        current.release, isVersionInstalled(current.release.versionCode)
                    )
                    if (next == UpdateStatus.Current) {
                        offerCache.clear()
                        verifiedFile = null
                    }
                    mutableStatus.value = next
                }
            }
            is UpdateStatus.Downloading -> Unit
            is UpdateStatus.Failed -> {
                if (current.release == null) refreshIfDue()
            }
            else -> refreshIfDue()
        }
    }

    @Suppress("DEPRECATION")
    private fun isVersionInstalled(versionCode: Long): Boolean = runCatching {
        val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        val installed = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
            else info.versionCode.toLong()
        installed >= versionCode
    }.getOrDefault(false)

    /** Refresh the installed build from Android rather than a stale host snapshot. */
    @Suppress("DEPRECATION")
    private fun liveConfig(): UpdateConfig {
        val installedPackage = appContext.packageName
        val installedCode = runCatching {
            val info = appContext.packageManager.getPackageInfo(installedPackage, 0)
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        }.getOrElse { config.installedVersionCode }
        return config.copy(
            packageName = installedPackage,
            installedVersionCode = InstalledVersionPolicy.effectiveCode(config.installedVersionCode, installedCode),
        )
    }

    fun check(manual: Boolean = true) {
        if (mutableAutoRunning.value) return
        // Never cancel a verified install or an active download to run a check.
        when (mutableStatus.value) {
            is UpdateStatus.Downloading, is UpdateStatus.Ready,
            is UpdateStatus.NeedsInstallPermission -> return
            else -> Unit
        }
        if (!manual && operation?.isActive == true) return
        if (!manual && offerPreferences != null && !UpdateOfferPolicy.isDue(
                System.currentTimeMillis(),
                offerPreferences.getLong("lastCheck", 0L),
                if (mutableAutoEnabled.value && autoGuard != null && !mutableLastCheckFailed.value)
                    AutoUpdateJobs.CHECK_INTERVAL_MS else UpdateOfferPolicy.retryInterval(mutableLastCheckFailed.value),
            )) return

        operation?.cancel()
        operation = scope.launch {
            // Record the attempted check as soon as it starts. This drives the
            // user-visible "Last checked" time even if an offline check fails
            // or a previously offered release stays on screen.
            val started = UpdateCheckTimes(
                mutableLastCheckedAt.value, mutableLastSuccessfulCheckAt.value
            ).begin(System.currentTimeMillis())
            offerPreferences?.edit()?.putLong("lastCheck", started.attemptedAt)?.apply()
            mutableLastCheckedAt.value = started.attemptedAt
            val previous = mutableStatus.value
            val previousOffer = when (previous) {
                is UpdateStatus.Available -> previous.release
                is UpdateStatus.Failed -> previous.release
                else -> null
            }
            if (previousOffer == null) mutableStatus.value = UpdateStatus.Checking
            try {
                val release = withContext(Dispatchers.IO) {
                    val currentConfig = liveConfig()
                    UpdateSourceFallback.resolve(
                        published = publishedSource?.let { source -> { source.latest(currentConfig) } },
                        github = { releaseSource.latest(currentConfig) },
                    )
                }
                val offered = release?.takeIf {
                    UpdateOfferPolicy.shouldOffer(
                        it, offerPreferences?.getString("skipped", null), manual
                    )
                }
                if (offered == null) offerCache.clear() else offerCache.save(offered)
                val completed = started.succeeded(System.currentTimeMillis())
                offerPreferences?.edit()
                    ?.putLong("lastCheck", completed.attemptedAt)
                    ?.putLong("lastSuccessfulCheck", completed.succeededAt)
                    ?.putBoolean("lastCheckFailed", false)
                    ?.apply()
                mutableLastCheckedAt.value = completed.attemptedAt
                mutableLastSuccessfulCheckAt.value = completed.succeededAt
                mutableLastCheckFailed.value = false
                mutableStatus.value = UpdateOfferPolicy.checkSuccess(release, offered)
                if (offered != null) attemptAutomaticInstallation(offered)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val failed = started.failed(System.currentTimeMillis())
                offerPreferences?.edit()?.putLong("lastCheck", failed.attemptedAt)
                    ?.putBoolean("lastCheckFailed", true)?.apply()
                mutableLastCheckedAt.value = failed.attemptedAt
                mutableLastCheckFailed.value = true
                // On a temporary network error, never erase an existing known release.
                mutableStatus.value = when {
                    previousOffer != null -> UpdateStatus.Available(previousOffer)
                    else -> UpdateOfferPolicy.checkFailure(manual, error.message)
                }
            }
        }
    }

    /** Explicitly ignore a release for automatic checks. Manual checks still show it. */
    fun skip(release: UpdateRelease) {
        if (autoCommitStarted) return
        offerPreferences?.edit()?.putString("skipped", UpdateOfferPolicy.skippedKey(release))?.apply()
        offerCache.clear()
        downloadGeneration.invalidate()
        operation?.cancel()
        operation = null
        mutableStatus.value = UpdateStatus.Idle
    }

    fun download(release: UpdateRelease) {
        if (!mutableAutoRunning.value) downloadWith(release, downloader)
    }

    /** A one-shot explicit user selection; never silently spends cellular data. */
    internal fun downloadAccelerated(release: UpdateRelease, foregroundAllowed: () -> Boolean) {
        if (!foregroundAllowed() || mutableAutoRunning.value) return
        downloadWith(
            release,
            VerifiedApkDownloader(appContext, networkCoreAcceleration(appContext, foregroundAllowed)),
        )
    }

    private fun downloadWith(release: UpdateRelease, selectedDownloader: VerifiedApkDownloader) {
        if (!InstalledVersionPolicy.canInstall(liveConfig().installedVersionCode, release.versionCode)) return
        val generation = downloadGeneration.begin()
        val previous = operation
        previous?.cancel()
        verifiedFile = null
        installerOpened = false
        mutableStatus.value = UpdateStatus.Downloading(release, null)
        operation = scope.launch {
            // Let the cancelled operation close any outstanding read and cache
            // writer before entering the next transfer, without blocking Main.
            previous?.join()
            try {
                val file = selectedDownloader.download(release, liveConfig()) { progress ->
                    mutableStatus.update { current ->
                        downloadGeneration.progress(generation, current, release, progress)
                    }
                }
                if (downloadGeneration.isCurrent(generation)) {
                    verifiedFile = file
                    mutableStatus.value = UpdateStatus.Ready(release)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (downloadGeneration.isCurrent(generation)) {
                    mutableStatus.value = UpdateStatus.Failed(
                        "Download or verification failed", error.message, release,
                        UpdateRetryAction.DOWNLOAD,
                    )
                }
            }
        }
    }

    fun install(activity: Activity, guard: UpdateInstallGuard) {
        if (mutableAutoRunning.value) return
        val release = when (val current = mutableStatus.value) {
            is UpdateStatus.Ready -> current.release
            is UpdateStatus.NeedsInstallPermission -> current.release
            is UpdateStatus.Failed -> current.release
                ?.takeIf { current.retryAction == UpdateRetryAction.INSTALL }
            else -> null
        } ?: return

        val file = verifiedFile
        if (file == null || !file.isFile) {
            mutableStatus.value = UpdateStatus.Failed(
                "Verified APK is no longer available", "Download the update again.",
                release, UpdateRetryAction.DOWNLOAD,
            )
            return
        }
        operation?.cancel()
        operation = scope.launch {
            try {
                if (!installer.canRequestInstall(activity)) {
                    mutableStatus.value = UpdateStatus.NeedsInstallPermission(release)
                    return@launch
                }
                if (installer.install(activity, file, guard)) {
                    installerOpened = true
                    mutableStatus.value = UpdateStatus.Ready(
                        release, "Android installer opened. Return here if installation is cancelled."
                    )
                } else {
                    mutableStatus.value = UpdateStatus.Ready(
                        release, "Installation paused by this app. Stop recording, casting, or playback, then retry."
                    )
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                mutableStatus.value = UpdateStatus.Failed(
                    "Could not open Android installer", error.message, release,
                    UpdateRetryAction.INSTALL,
                )
            }
        }
    }

    fun openInstallPermission(activity: Activity) = installer.requestInstallPermission(activity)

    fun cancel() {
        if (autoCommitStarted) return // package-manager commit is atomic and no longer cancellable
        consentGeneration++
        permissionJob?.cancel()
        val autoRelease = when (val state = mutableStatus.value) {
            is UpdateStatus.Downloading -> state.release
            is UpdateStatus.Ready -> state.release
            else -> null
        }
        if (mutableAutoRunning.value && autoRelease != null)
            markManualRequired(autoRelease, "Automatic update cancelled. Update manually.", notify = false)
        downloadGeneration.invalidate()
        operation?.cancel()
        operation = null
        mutableStatus.value = when (val current = mutableStatus.value) {
            is UpdateStatus.Downloading -> UpdateStatus.Available(current.release)
            else -> UpdateStatus.Idle
        }
    }

    /** Keep a pending update visible; the user must explicitly skip it to hide it. */
    fun dismiss() {
        if (mutableAutoRunning.value) return
        if (mutableStatus.value is UpdateStatus.Downloading) return
        mutableStatus.value = when (val current = mutableStatus.value) {
            is UpdateStatus.Failed -> current.release?.let { UpdateStatus.Available(it) } ?: UpdateStatus.Idle
            else -> current
        }
    }
}
