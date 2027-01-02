package dev.n2k02.updater

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Exercises actual shared ApkTransfer with an injectable typed future port and public fake data. */
class ArneApkTransferTest {
    @get:Rule val folder = TemporaryFolder()
    private val bytes = ByteArray(128 * 1024) { (it * 17 + it / 13).toByte() }
    private val hash = UpdateCacheFiles.hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun release(size: Long? = bytes.size.toLong(), code: Long = 42L, sha: String = hash) =
        UpdateRelease("v4.2", code, emptyList(), "https://example.invalid/update.apk", size, sha, false)
    private val calls = AtomicInteger()
    private val rangeStarts = mutableListOf<Long?>()

    // Legacy fake response retains the original shared transport's real parser/verify/store behavior.
    private fun legacy(url: String, start: Long?): HttpURLConnection {
        calls.incrementAndGet()
        rangeStarts += start
        val offset = (start ?: 0L).toInt()
        return object : HttpURLConnection(URL(url)) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getResponseCode() = if (start == null) 200 else 206
            override fun getContentLengthLong() = (bytes.size - offset).toLong()
            override fun getHeaderField(name: String?): String? =
                if (name == "Content-Range" && start != null) "bytes $offset-${bytes.lastIndex}/${bytes.size}" else null
            override fun getInputStream() = ByteArrayInputStream(bytes.copyOfRange(offset, bytes.size))
        }
    }
    private fun transfer(port: ArneApkTransferPort? = null, verify: (File) -> Unit = {}) =
        ApkTransfer(folder.root, ::legacy, verify, acceleration = port?.let { ArneAcceleration(it) })
    private fun failFetch(block: suspend () -> Unit): IOException = runBlocking {
        try { block(); throw AssertionError("must not succeed") }
        catch (error: IOException) { error }
    }

    @Test fun typedPortCompletionChecksDigestAndIdentityBeforeOneAtomicPromotion() = runBlocking {
        val r = release(); val destination = File(folder.root, UpdateCacheFiles.verifiedName(r))
        val progress = mutableListOf<Float?>(); var verifies = 0
        val port = ArneApkTransferPort { request, emit ->
            assertEquals(r.apkUrl, request.sourceUrl)
            assertEquals(hash, request.expectedSha256)
            assertEquals(r.apkSize, request.expectedSize)
            assertTrue(request.maxStagingBytes >= 3 * bytes.size)
            assertNull(request.mobileBudget) // Wi-Fi only by default, no radio request
            assertEquals(4, request.maxWorkers)
            request.completedFile.writeBytes(bytes)
            emit(32 * 1024); emit(bytes.size.toLong())
            assertFalse(destination.exists())
            ArneApkOutcome.Complete
        }
        val actual = transfer(port) {
            assertArrayEquals(bytes, it.readBytes())
            assertFalse(destination.exists())
            assertFalse(progress.contains(1f))
            verifies++
        }.fetch(r) { progress += it }
        assertArrayEquals(bytes, actual.readBytes())
        assertEquals(destination, actual)
        assertEquals(1, verifies)
        assertEquals(0, calls.get())
        assertEquals(1, progress.count { it == 1f })
        assertFalse(ArneCacheScope.scope(folder.root, r)!!.exists())
    }

    @Test fun defaultTransportAndExplicitPrePayloadDeclineUseLegacyOnce() = runBlocking {
        val r = release()
        assertArrayEquals(bytes, transfer().fetch(r).readBytes())
        assertEquals(1, calls.get())
        val newer = release(code = 43)
        val declined = AtomicInteger()
        val p = ArneApkTransferPort { _, _ ->
            declined.incrementAndGet(); ArneApkOutcome.NotEligibleBeforePayload
        }
        assertArrayEquals(bytes, transfer(p).fetch(newer).readBytes())
        assertEquals(1, declined.get()); assertEquals(2, calls.get())
        assertFalse(ArneCacheScope.scope(folder.root, newer)!!.exists())
    }

    @Test fun explicitWifiOnlyNeverFallsBackToPotentiallyMeteredDefaultRoute() {
        val r = release()
        val declining = ArneApkTransferPort { _, _ -> ArneApkOutcome.NotEligibleBeforePayload }
        val strict = ApkTransfer(folder.root, ::legacy, {}, acceleration =
            ArneAcceleration(declining, allowLegacyFallback = false))
        assertFalse(DownloadRetryPolicy.shouldRetry(failFetch { strict.fetch(r) }, 0))
        assertEquals(0, calls.get())
    }

    @Test fun legacyPartialNeverStartsAnUnboundConnectionDuringWifiOnlySelection() {
        val r = release()
        File(folder.root, UpdateCacheFiles.partialName(r)).writeBytes(bytes.copyOf(100))
        val p = ArneApkTransferPort { _, _ -> throw AssertionError("must not start port") }
        val strict = ApkTransfer(folder.root, ::legacy, {}, acceleration =
            ArneAcceleration(p, allowLegacyFallback = false))
        assertFalse(DownloadRetryPolicy.shouldRetry(failFetch { strict.fetch(r) }, 0))
        assertEquals(0, calls.get())
        assertEquals(100L, File(folder.root, UpdateCacheFiles.partialName(r)).length())
    }

    @Test fun declineAfterRetainedPayloadCannotFallbackOrErasePartial() {
        val r = release(); val scope = ArneCacheScope.scope(folder.root, r)!!
        ArneCacheScope.create(scope)
        File(scope, "payload").writeBytes(bytes.copyOf(100))
        val p = ArneApkTransferPort { _, _ -> ArneApkOutcome.NotEligibleBeforePayload }
        val e = failFetch { transfer(p).fetch(r) }
        assertFalse(DownloadRetryPolicy.shouldRetry(e, 0))
        assertEquals(0, calls.get())
        assertEquals(100, File(scope, "payload").length())
    }

    @Test fun declineAfterProgressCannotFallback() {
        val p = ArneApkTransferPort { _, emit -> emit(1L); ArneApkOutcome.NotEligibleBeforePayload }
        assertFalse(DownloadRetryPolicy.shouldRetry(failFetch { transfer(p).fetch(release()) }, 0))
        assertEquals(0, calls.get())
    }

    @Test fun everyTypedSecurityPolicyAndUnknownFailureIsTerminalNoFallback() {
        val outcomes = listOf(ArneApkOutcome.AccessOrRateLimit, ArneApkOutcome.TrustRejected,
            ArneApkOutcome.InvalidResponse, ArneApkOutcome.DigestMismatch, ArneApkOutcome.PolicyRevoked,
            ArneApkOutcome.StorageFailure, ArneApkOutcome.InternalFailure)
        for ((i, outcome) in outcomes.withIndex()) {
            val r = release(code = 100L + i)
            val diagnostic = mutableListOf<String>()
            val actual = ApkTransfer(folder.root, ::legacy, {}, log = { diagnostic += it },
                acceleration = ArneAcceleration(ArneApkTransferPort { _, _ -> outcome }))
            val err = failFetch { actual.fetch(r) }
            assertEquals(listOf("ARNE transfer outcome: ${outcome.name}"), diagnostic)
            assertFalse(diagnostic.any { it.contains(r.apkUrl) || it.contains(hash) })
            assertFalse(outcome.name, DownloadRetryPolicy.shouldRetry(err, 0))
            assertFalse(File(folder.root, UpdateCacheFiles.verifiedName(r)).exists())
        }
        assertEquals(0, calls.get())
    }

    @Test fun unexpectedTlsOrSocketExceptionsNeverInferRetryFromText() {
        for (err in listOf(IOException("HTTP 503"), SSLHandshakeException("fake rejected certificate"))) {
            val result = failFetch { transfer(ArneApkTransferPort { _, _ -> throw err }).fetch(release()) }
            assertFalse(DownloadRetryPolicy.shouldRetry(result, 0))
        }
        assertEquals(0, calls.get())
    }

    @Test fun typedTransientRetryOnlyReusesExactSamePrivateScope() = runBlocking {
        val r = release(); val tries = AtomicInteger(); var first: File? = null
        val p = ArneApkTransferPort { req, emit ->
            if (tries.incrementAndGet() == 1) {
                first = req.stagingDirectory
                File(req.stagingDirectory, "segment").writeBytes(bytes.copyOf(400))
                emit(400L); ArneApkOutcome.RetryableTransport
            } else {
                assertEquals(first, req.stagingDirectory)
                assertArrayEquals(bytes.copyOf(400), File(req.stagingDirectory, "segment").readBytes())
                req.completedFile.writeBytes(bytes); ArneApkOutcome.Complete
            }
        }
        try { transfer(p).fetch(r); fail("typed transient must reach existing retry policy") }
        catch (failure: IOException) {
            assertTrue(DownloadRetryPolicy.shouldRetry(failure, 0))
            assertFalse(DownloadRetryPolicy.shouldRetry(failure, DownloadRetryPolicy.maxRetries))
        }
        assertArrayEquals(bytes, transfer(p).fetch(r).readBytes())
        assertEquals(2, tries.get()); assertEquals(0, calls.get())
    }

    @Test fun existingLegacyPrefixIsNeverMixedWithAcceleratedPartial() = runBlocking {
        val r = release(); val partial = File(folder.root, UpdateCacheFiles.partialName(r))
        partial.writeBytes(bytes.copyOf(300))
        val scope = ArneCacheScope.scope(folder.root, r)!!
        ArneCacheScope.create(scope); File(scope, "segment").writeBytes(byteArrayOf(5))
        val p = ArneApkTransferPort { _, _ -> throw AssertionError("must not open native") }
        assertArrayEquals(bytes, transfer(p).fetch(r).readBytes())
        assertEquals(listOf<Long?>(300), rangeStarts)
        assertFalse(scope.exists())
    }

    @Test fun completeAcceleratedMarkerRecoveredOfflineEvenWithPortDisabled() = runBlocking {
        val r = release(); val scope = ArneCacheScope.scope(folder.root, r)!!
        ArneCacheScope.create(scope); ArneCacheScope.completed(scope).writeBytes(bytes)
        var verified = false
        assertArrayEquals(bytes, transfer(verify = { verified = true }).fetch(r).readBytes())
        assertTrue(verified); assertEquals(0, calls.get()); assertFalse(scope.exists())
    }

    @Test fun wrongAcceleratedChecksumNeverReachesPackageGateAndIsRemoved() {
        val r = release(); var verified = false
        val p = ArneApkTransferPort { req, _ ->
            req.completedFile.writeBytes(bytes.copyOf().also { it[33] = -1 })
            ArneApkOutcome.Complete
        }
        failFetch { transfer(p) { verified = true }.fetch(r) }
        assertFalse(verified); assertEquals(0, calls.get())
        assertFalse(ArneCacheScope.scope(folder.root, r)!!.exists())
    }

    @Test fun rejectedPackageOrSignerCannotPublishOrFallback() {
        val r = release()
        val p = ArneApkTransferPort { req, _ -> req.completedFile.writeBytes(bytes); ArneApkOutcome.Complete }
        val e = failFetch { transfer(p) { throw IOException("fixture signing mismatch") }.fetch(r) }
        assertFalse(DownloadRetryPolicy.shouldRetry(e, 0))
        assertFalse(File(folder.root, UpdateCacheFiles.partialName(r)).exists())
        assertFalse(File(folder.root, UpdateCacheFiles.verifiedName(r)).exists())
        assertEquals(0, calls.get())
    }

    @Test fun cancelledPackageVerificationRetainsNormalCompletePartialForNextOpen() = runBlocking {
        val r = release()
        val p = ArneApkTransferPort { req, _ -> req.completedFile.writeBytes(bytes); ArneApkOutcome.Complete }
        try { transfer(p) { throw CancellationException("fixture") }.fetch(r); fail("cancel") }
        catch (_: CancellationException) { }
        assertArrayEquals(bytes, File(folder.root, UpdateCacheFiles.partialName(r)).readBytes())
        assertArrayEquals(bytes, transfer().fetch(r).readBytes())
        assertEquals(0, calls.get())
    }

    @Test fun typedCancelRetainsSameIdentityNativePartialWithoutFallback() = runBlocking {
        val r = release()
        val p = ArneApkTransferPort { req, _ ->
            File(req.stagingDirectory, "payload").writeBytes(bytes.copyOf(33))
            ArneApkOutcome.Cancelled
        }
        try { transfer(p).fetch(r); fail("cancelled transfer") }
        catch (_: CancellationException) { }
        assertEquals(33, File(ArneCacheScope.scope(folder.root, r), "payload").length())
        assertEquals(0, calls.get())
    }

    @Test fun oversizedStagingAndSymlinkAreRejectedWithoutFollowingForeignPath() {
        val r = release()
        val oversized = ArneApkTransferPort { req, _ ->
            RandomAccessFile(File(req.stagingDirectory, "oversize"), "rw").use { it.setLength(req.maxStagingBytes + 1) }
            ArneApkOutcome.Complete
        }
        failFetch { transfer(oversized).fetch(r) }
        assertFalse(ArneCacheScope.scope(folder.root, r)!!.exists())
        val foreign = File(folder.root, "unrelated").apply { writeBytes(bytes) }
        val link = ArneApkTransferPort { req, _ ->
            Files.createSymbolicLink(req.completedFile.toPath(), foreign.toPath()); ArneApkOutcome.Complete
        }
        failFetch { transfer(link).fetch(r) }
        assertArrayEquals(bytes, foreign.readBytes()); assertEquals(0, calls.get())
    }

    @Test fun missingSizeOrUnsupportedLargeResourceUsesLegacyWithoutOpeningPort() = runBlocking {
        val p = ArneApkTransferPort { _, _ -> throw AssertionError("no port") }
        assertArrayEquals(bytes, transfer(p).fetch(release(size = null)).readBytes())
        assertEquals(1, calls.get())
    }

    @Test fun newOrClearedOfferPrunesOnlyRecognizedStageAndDoesNotFollowSymlink() {
        val pending = release()
        val old = ArneCacheScope.scope(folder.root, release(code = 41))!!
        val keep = ArneCacheScope.scope(folder.root, pending)!!
        ArneCacheScope.create(old); ArneCacheScope.create(keep)
        val outside = File(folder.root, "unrelated").apply { writeText("keep") }
        Files.createSymbolicLink(File(old, "link").toPath(), outside.toPath())
        assertEquals(1, UpdateCacheFiles.prune(folder.root, pending))
        assertTrue(keep.exists()); assertFalse(old.exists()); assertEquals("keep", outside.readText())
        assertEquals(1, UpdateCacheFiles.prune(folder.root, null))
        assertFalse(keep.exists())
    }

    @Test fun lateFaultyCallbackCannotReviveVerifiedProgress() = runBlocking {
        val r = release(); val updates = mutableListOf<Float?>()
        lateinit var late: (Long) -> Unit
        val p = ArneApkTransferPort { req, emit ->
            late = emit
            req.completedFile.writeBytes(bytes)
            ArneApkOutcome.Complete
        }
        transfer(p).fetch(r) { updates += it }
        val original = updates.toList()
        late(1L); late(bytes.size.toLong())
        assertEquals(original, updates)
    }

    @Test fun cancelledFaultyOversizedStageDoesNotRemainAndCancellationWins() = runBlocking {
        val r = release()
        val p = ArneApkTransferPort { req, _ ->
            RandomAccessFile(File(req.stagingDirectory, "oversize"), "rw").use {
                it.setLength(req.maxStagingBytes + 1)
            }
            throw CancellationException("fixture")
        }
        try { transfer(p).fetch(r); fail("cancel") } catch (_: CancellationException) {}
        assertFalse(ArneCacheScope.scope(folder.root, r)!!.exists())
        assertEquals(0, calls.get())
    }

    @Test fun joinedPortCancellationKeepsExclusiveLockUntilNativeExecuteAndCloseFinish() = runBlocking {
        val entered = CountDownLatch(1); val cancelSignal = CountDownLatch(1)
        val closeEntered = CountDownLatch(1); val permitClose = CountDownLatch(1)
        val pruneEntered = CountDownLatch(1)
        val p = JoinedArnePort {
            object : ArneBlockingSession {
                override fun execute(request: ArneApkRequest, committedBytes: (Long) -> Unit): ArneApkOutcome {
                    File(request.stagingDirectory, "payload").writeBytes(bytes.copyOf(91))
                    entered.countDown()
                    check(cancelSignal.await(5, TimeUnit.SECONDS))
                    return ArneApkOutcome.Cancelled
                }
                override fun cancel() { cancelSignal.countDown() }
                override fun close() {
                    closeEntered.countDown()
                    check(permitClose.await(5, TimeUnit.SECONDS))
                }
            }
        }
        val fetch = async(Dispatchers.IO) { transfer(p).fetch(release()) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            fetch.cancel()
            assertTrue(cancelSignal.await(5, TimeUnit.SECONDS))
            assertTrue(closeEntered.await(5, TimeUnit.SECONDS))
            val prune = async(Dispatchers.IO) { UpdateCacheFiles.exclusive { pruneEntered.countDown() } }
            assertFalse("prune must not enter while closing", pruneEntered.await(150, TimeUnit.MILLISECONDS))
            permitClose.countDown()
            try { fetch.await(); fail("must cancel") } catch (_: CancellationException) {}
            prune.await()
            assertTrue(pruneEntered.await(5, TimeUnit.SECONDS))
        } finally {
            permitClose.countDown()
            fetch.cancel()
        }
        assertEquals(91, File(ArneCacheScope.scope(folder.root, release()), "payload").length())
        assertEquals(0, calls.get())
    }
}
