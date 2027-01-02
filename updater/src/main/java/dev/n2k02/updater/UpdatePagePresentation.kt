package dev.n2k02.updater

/**
 * Stable phases for transitions: download progress and incidental error text must
 * not restart the entire Expressive animation on each StateFlow update.
 */
enum class UpdatePagePhase {
    IDLE, CHECKING, CURRENT, AVAILABLE, DOWNLOADING, READY, PERMISSION, FAILED
}

fun UpdateStatus.pagePhase(): UpdatePagePhase = when (this) {
    UpdateStatus.Idle -> UpdatePagePhase.IDLE
    UpdateStatus.Checking -> UpdatePagePhase.CHECKING
    UpdateStatus.Current -> UpdatePagePhase.CURRENT
    is UpdateStatus.Available -> UpdatePagePhase.AVAILABLE
    is UpdateStatus.Downloading -> UpdatePagePhase.DOWNLOADING
    is UpdateStatus.Ready -> UpdatePagePhase.READY
    is UpdateStatus.NeedsInstallPermission -> UpdatePagePhase.PERMISSION
    is UpdateStatus.Failed -> UpdatePagePhase.FAILED
}

/** Keep one primary action, and never imply that we install in the background. */
fun UpdateStatus.primaryActionLabel(): String = when (this) {
    UpdateStatus.Idle -> "Check for updates"
    UpdateStatus.Checking -> "Checking…"
    UpdateStatus.Current -> "Check again"
    is UpdateStatus.Available -> "Download update"
    is UpdateStatus.Downloading -> "Downloading…"
    is UpdateStatus.Ready -> "Install update"
    is UpdateStatus.NeedsInstallPermission -> "Allow installation"
    is UpdateStatus.Failed -> when (retryAction) {
        UpdateRetryAction.DOWNLOAD -> when {
            release == null -> "Check again"
            acceleratedDownloadFailed -> "Normal download"
            else -> "Retry download"
        }
        UpdateRetryAction.INSTALL -> if (release != null) "Retry installation" else "Check again"
        UpdateRetryAction.CHECK -> "Check again"
    }
}

/** Bounded icon accent only; phase panels always use the host's paired surface roles. */
internal enum class UpdatePanelAccent { PRIMARY, SUCCEEDED, ATTENTION, NEUTRAL }

internal fun UpdatePagePhase.panelAccent(): UpdatePanelAccent = when (this) {
    UpdatePagePhase.AVAILABLE, UpdatePagePhase.READY, UpdatePagePhase.CHECKING,
    UpdatePagePhase.DOWNLOADING -> UpdatePanelAccent.PRIMARY
    UpdatePagePhase.CURRENT -> UpdatePanelAccent.SUCCEEDED
    UpdatePagePhase.FAILED, UpdatePagePhase.PERMISSION -> UpdatePanelAccent.ATTENTION
    UpdatePagePhase.IDLE -> UpdatePanelAccent.NEUTRAL
}

/** A failed Wi-Fi-only attempt never implicitly consents to metered data. */
internal fun requiresMeteredDownloadConfirmation(size: Long?, metered: Boolean, afterAcceleratedFailure: Boolean): Boolean =
    metered && (afterAcceleratedFailure || (size ?: 0L) >= 20L * 1024 * 1024)
