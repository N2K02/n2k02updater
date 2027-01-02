package dev.n2k02.updater

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Separate opt-in is required to construct a non-null acceleration. Null budget is Wi-Fi only. */
internal data class ArneMobileBudget(val dailyBytes: Long, val monthlyBytes: Long) {
    init { require(dailyBytes > 0 && monthlyBytes > 0 && dailyBytes <= monthlyBytes) }
}

internal data class ArneAcceleration(
    val port: ArneApkTransferPort,
    val maxWorkers: Int = 4,
    val mobileBudget: ArneMobileBudget? = null,
    val allowLegacyFallback: Boolean = true,
) {
    init { require(maxWorkers in 1..8) }
}

/**
 * Host-owned isolated paths; never let an arbitrary native-returned path reach the installer.
 * The port must enforce maxStagingBytes BEFORE writes (including journals/temps), an exact
 * strong-ETag/known-length 206 preflight with secure bounded HTTPS redirects, Android trust,
 * validated unmetered Wi-Fi and data saver/VPN/proxy/thermal policy throughout the transfer.
 * No native TLS activation without trust parity. Mobile may open only with explicit budget
 * after consent and durable per-span reservation; never override an unavailable network.
 * No global process routing, detached workers, credentials in diagnostics or retries hidden
 * inside the core. Own and close all response bodies and callbacks before returning.
 */
internal data class ArneApkRequest(
    val sourceUrl: String,
    val expectedSize: Long,
    val expectedSha256: String,
    val stagingDirectory: File,
    val completedFile: File,
    val maxStagingBytes: Long,
    val maxWorkers: Int,
    val mobileBudget: ArneMobileBudget?,
)

/** Only an explicit pre-payload decline may fall back. Generic exceptions are terminal. */
internal enum class ArneApkOutcome {
    NotEligibleBeforePayload, Complete, RetryableTransport,
    AccessOrRateLimit, TrustRejected, InvalidResponse, DigestMismatch,
    PolicyRevoked, StorageFailure, InternalFailure, Cancelled
}

internal fun interface ArneApkTransferPort {
    /**
     * Return only after writers and callbacks have closed, even on cancellation. The completion
     * marker at request.completedFile is installed by the port atomically after full assembly;
     * it must never contain a partial. Report monotonically committed payload bytes (not 100% UI).
     * On cancellation throw CancellationException; preserve private same-identity partial state.
     * NotEligibleBeforePayload means no completed or retained payload and no body consumed that
     * would otherwise be thrown away. A server's ignored Range full response must be reused by
     * the port or otherwise handled without downloading its body twice.
     */
    suspend fun fetch(request: ArneApkRequest, committedBytes: (Long) -> Unit): ArneApkOutcome
}

/**
 * Binding seam for a future compatible AAR. Native/HTTP blocking sessions need an explicit
 * cancellation signal; Thread.interrupt alone cannot guarantee a native socket closes.
 * Creation must be quick, allocate no active network I/O; cancel is thread-safe and non-blocking.
 * close waits for all writers/callbacks to stop and retains private partial/completion markers.
 */
internal interface ArneBlockingSession : AutoCloseable {
    fun execute(request: ArneApkRequest, committedBytes: (Long) -> Unit): ArneApkOutcome
    fun cancel()
    override fun close()
}

internal class JoinedArnePort(
    private val create: (ArneApkRequest) -> ArneBlockingSession,
) : ArneApkTransferPort {
    override suspend fun fetch(
        request: ArneApkRequest,
        committedBytes: (Long) -> Unit,
    ): ArneApkOutcome = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        val session = create(request)
        coroutineScope {
            // The watcher is already suspended before the blocking native call starts.
            // Parent cancellation wakes it on a non-blocking dispatcher, not the blocked I/O thread.
            val cancellation = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    session.cancel()
                }
            }
            try {
                coroutineContext.ensureActive()
                session.execute(request, committedBytes)
            } finally {
                // No caller (including a competing prune) may regain the cache lock before
                // execute returns, cancel signal completes, and close joins all live writers.
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        cancellation.cancelAndJoin()
                    } finally {
                        session.close()
                    }
                }
            }
        }
    }
}

/** Explicit typed transient; never infer retry/fallback from a raw exception or URL. */
internal class ArneRetryableTransfer : java.net.SocketException("ARNE transient transport failure")
internal class ArneTerminalTransfer : IOException("Accelerated Wi-Fi download could not complete")
