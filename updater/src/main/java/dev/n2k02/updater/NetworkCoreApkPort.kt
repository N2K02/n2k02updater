package dev.n2k02.updater

import android.content.Context
import dev.n2k02.networkcore.AndroidVerifiedUpdateTransfer
import dev.n2k02.networkcore.VerifiedUpdateOutcome
import dev.n2k02.networkcore.VerifiedUpdateRequest

internal fun networkCoreAcceleration(
    context: Context,
    foregroundAllowed: () -> Boolean,
    maxWorkers: Int = 4,
    mobileBudget: ArneMobileBudget? = null,
): ArneAcceleration {
    val application = context.applicationContext
    return ArneAcceleration(
        port = JoinedArnePort { request ->
            val session = AndroidVerifiedUpdateTransfer.open(
                application,
                VerifiedUpdateRequest(
                    sourceUrl = request.sourceUrl,
                    expectedSize = request.expectedSize,
                    expectedSha256 = request.expectedSha256,
                    stagingDirectory = request.stagingDirectory,
                    completedFile = request.completedFile,
                    maxStagingBytes = request.maxStagingBytes,
                    maxWorkers = request.maxWorkers,
                    dailyMobileBytes = request.mobileBudget?.dailyBytes ?: 0L,
                    monthlyMobileBytes = request.mobileBudget?.monthlyBytes ?: 0L,
                ),
                foregroundAllowed,
            )
            object : ArneBlockingSession {
                override fun execute(request: ArneApkRequest, committedBytes: (Long) -> Unit): ArneApkOutcome =
                    session.execute(committedBytes).toUpdaterOutcome()
                override fun cancel() = session.cancel()
                override fun close() = session.close()
            }
        },
        maxWorkers = maxWorkers,
        mobileBudget = mobileBudget,
        allowLegacyFallback = false,
    )
}

internal fun VerifiedUpdateOutcome.toUpdaterOutcome(): ArneApkOutcome = when (this) {
    VerifiedUpdateOutcome.NotEligibleBeforePayload -> ArneApkOutcome.NotEligibleBeforePayload
    VerifiedUpdateOutcome.Complete -> ArneApkOutcome.Complete
    VerifiedUpdateOutcome.RetryableTransport -> ArneApkOutcome.RetryableTransport
    VerifiedUpdateOutcome.AccessOrRateLimit -> ArneApkOutcome.AccessOrRateLimit
    VerifiedUpdateOutcome.TrustRejected -> ArneApkOutcome.TrustRejected
    VerifiedUpdateOutcome.InvalidResponse -> ArneApkOutcome.InvalidResponse
    VerifiedUpdateOutcome.DigestMismatch -> ArneApkOutcome.DigestMismatch
    VerifiedUpdateOutcome.PolicyRevoked -> ArneApkOutcome.PolicyRevoked
    VerifiedUpdateOutcome.StorageFailure -> ArneApkOutcome.StorageFailure
    VerifiedUpdateOutcome.InternalFailure -> ArneApkOutcome.InternalFailure
    VerifiedUpdateOutcome.Cancelled -> ArneApkOutcome.Cancelled
}
