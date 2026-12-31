package dev.n2k02.updater

import java.io.File
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** The whole download path against a real HTTP server that answers Range requests like GitHub does. */
class ApkTransferTest {
    private val apk = ByteArray(300_000) { (it * 31 + it / 7).toByte() }
    private val directory: File = Files.createTempDirectory("updates").toFile()
    private val ranges = java.util.Collections.synchronizedList(mutableListOf<String?>())
    private val sent = AtomicLong()
    private val bytesSent get() = sent.get()
    private var verified = 0
    @Volatile private var ignoreRange = false
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))

    @Before fun start() {
        thread(isDaemon = true) {
            while (!server.isClosed) runCatching { server.accept().use(::answer) }
        }
    }

    @After fun stop() {
        server.close()
        directory.deleteRecursively()
    }

    // Plain sockets: the JDK's own HTTP server is not on the classpath of Android unit tests.
    private fun answer(socket: Socket) {
        val request = generateSequence(socket.getInputStream().bufferedReader()::readLine).takeWhile { it.isNotEmpty() }.toList()
        val range = request.firstOrNull { it.startsWith("Range:", ignoreCase = true) }?.substringAfter(':')?.trim()
        ranges += range
        val from = if (ignoreRange) 0 else range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
        val out = socket.getOutputStream()
        fun head(status: String, length: Int, contentRange: String?) = out.write(buildString {
            append("HTTP/1.1 $status\r\nContent-Length: $length\r\nConnection: close\r\n")
            if (contentRange != null) append("Content-Range: $contentRange\r\n")
            append("\r\n")
        }.toByteArray())
        if (range != null && from >= apk.size) {
            head("416 Range Not Satisfiable", 0, "bytes */${apk.size}")
        } else {
            sent.addAndGet((apk.size - from).toLong())
            if (range == null || ignoreRange) head("200 OK", apk.size, null)
            else head("206 Partial Content", apk.size - from, "bytes $from-${apk.size - 1}/${apk.size}")
            out.write(apk, from, apk.size - from)
        }
        out.flush()
    }

    private fun release(size: Long? = apk.size.toLong(), content: ByteArray = apk) = UpdateRelease(
        tag = "v2.0", versionCode = 20, notes = emptyList(),
        apkUrl = "http://127.0.0.1:${server.localPort}/app.apk", apkSize = size,
        sha256 = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) },
        experimental = false,
    )

    private fun fetch(
        release: UpdateRelease, progress: MutableList<Float?> = mutableListOf(), verify: (File) -> Unit = { verified++ },
    ): File = runBlocking {
        ApkTransfer(directory, open = { url, from ->
            (URL(url).openConnection() as HttpURLConnection).apply {
                if (from != null) setRequestProperty("Range", "bytes=$from-")
            }
        }, verify = verify).fetch(release) { progress += it }
    }

    private fun partial(release: UpdateRelease, bytes: ByteArray) =
        File(directory, UpdateCacheFiles.partialName(release)).apply { writeBytes(bytes) }

    @Test fun cancellationPreservesOnlyPartialAndRetryResumesAtExactByte() {
        val release = release()
        runBlocking {
            val attempt = async {
                val self = coroutineContext[Job]!!
                ApkTransfer(directory, open = { url, from ->
                    (URL(url).openConnection() as HttpURLConnection).apply {
                        if (from != null) setRequestProperty("Range", "bytes=$from-")
                    }
                }, verify = { verified++ }).fetch(release) { progress ->
                    if (progress != null && progress > 0f) self.cancel()
                }
            }
            try {
                attempt.await()
                fail("cancelled attempt must not complete")
            } catch (_: CancellationException) { }
        }
        val partial = File(directory, UpdateCacheFiles.partialName(release))
        val offset = partial.length()
        assertTrue(offset in 1 until apk.size.toLong())
        assertFalse(File(directory, UpdateCacheFiles.verifiedName(release)).exists())
        assertEquals(0, verified)
        assertArrayEquals(apk, fetch(release).readBytes())
        assertEquals(listOf<String?>(null, "bytes=$offset-"), ranges)
        assertEquals(1, verified)
    }

    @Test fun aFreshDownloadIsStoredAndVerifiedOnce() {
        val file = fetch(release())
        assertArrayEquals(apk, file.readBytes())
        assertEquals(1, verified)
        assertEquals(apk.size.toLong(), bytesSent)
    }

    @Test fun anInterruptedDownloadContinuesWhereItStopped() {
        val release = release()
        partial(release, apk.copyOf(120_000))
        assertArrayEquals(apk, fetch(release).readBytes())
        assertEquals(listOf<String?>("bytes=120000-"), ranges)
        assertEquals(apk.size - 120_000L, bytesSent)
    }

    /** The connection or the app can end after the last byte but before the file is checked. */
    @Test fun aCompletePartialIsNotDownloadedAgain() {
        for (size in listOf(apk.size.toLong(), null)) {
            val release = release(size)
            val partial = partial(release, apk)
            val progress = mutableListOf<Float?>()
            val file = fetch(release, progress)
            assertArrayEquals(apk, file.readBytes())
            assertFalse(partial.exists())
            assertEquals("No byte is fetched twice (size known: ${size != null})", 0L, bytesSent)
            assertTrue("The server isn't even asked", ranges.isEmpty())
            assertEquals(1f, progress.last())
            file.delete()
        }
        assertEquals("Still checked before it can be installed", 2, verified)
    }

    @Test fun aCompletePartialWithDamagedBytesStartsOver() {
        val release = release()
        partial(release, apk.copyOf().also { it[5] = (it[5] + 1).toByte() })
        assertArrayEquals(apk, fetch(release).readBytes())
        assertEquals("One plain download, no useless range request", listOf<String?>(null), ranges)
    }

    @Test fun aPartialLongerThanTheReleaseStartsOver() {
        val release = release()
        partial(release, apk + 1)
        assertArrayEquals(apk, fetch(release).readBytes())
        assertEquals(listOf<String?>(null), ranges)
    }

    @Test fun aCompletePartialThatIsNoUpdateIsRefusedAndRemoved() {
        val release = release()
        val partial = partial(release, apk)
        try {
            fetch(release) { throw IOException("APK package name mismatch") }
            fail("must not be accepted")
        } catch (error: IOException) {
            assertEquals("APK package name mismatch", error.message)
        }
        assertFalse(partial.exists())
        assertFalse(File(directory, UpdateCacheFiles.verifiedName(release)).exists())
        assertEquals(0L, bytesSent)
    }

    @Test fun aVerifiedApkIsReusedAndADamagedOneReplaced() {
        val release = release()
        val stored = fetch(release)
        fetch(release)
        assertEquals("The second time comes from the phone", apk.size.toLong(), bytesSent)
        stored.writeBytes(apk.copyOf(1_000))
        assertArrayEquals(apk, fetch(release).readBytes())
        assertEquals(2L * apk.size, bytesSent)
    }

    @Test fun wrongBytesFromTheServerNeverStay() {
        val release = release(content = apk.copyOf().also { it[0] = 99 })
        try {
            fetch(release)
            fail("must not be accepted")
        } catch (error: IOException) {
            assertEquals("APK checksum mismatch", error.message)
        }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test fun ignoredRangeReusesTheAlreadyOpenFullResponseInsteadOfDownloadingTwice() {
        val release = release()
        partial(release, apk.copyOf(120_000))
        ignoreRange = true
        assertArrayEquals(apk, fetch(release).readBytes())
        assertEquals("Exactly one HTTP request", listOf<String?>("bytes=120000-"), ranges)
        assertEquals("Exactly one full response", apk.size.toLong(), bytesSent)
    }

    private fun fakeConnection(
        input: InputStream, length: Long = -1L, status: Int = 200, contentRange: String? = null,
        onDisconnect: () -> Unit = {}, onInput: () -> Unit = {},
    ) = object : HttpURLConnection(URL("http://127.0.0.1/app.apk")) {
        override fun connect() = Unit
        override fun disconnect() = onDisconnect()
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getContentLengthLong() = length
        override fun getHeaderField(name: String?): String? = if (name.equals("Content-Range", true)) contentRange else null
        override fun getInputStream(): InputStream {
            onInput()
            return input
        }
    }

    @Test fun invalidMetadataAndOverlongContentLengthDoNotOpenBodyOrVerify() = runBlocking {
        val opened = AtomicBoolean(false)
        for (size in listOf(0L, UpdateCacheFiles.MAX_BYTES + 1)) {
            val transfer = ApkTransfer(directory, { _, _ ->
                opened.set(true); fakeConnection(ByteArrayInputStream(apk))
            }, { fail("must not verify") })
            try { transfer.fetch(release(size)); fail("invalid metadata") }
            catch (_: IOException) { }
        }
        assertFalse(opened.get())
        val inputOpened = AtomicBoolean(false)
        val transfer = ApkTransfer(directory, { _, _ -> fakeConnection(ByteArrayInputStream(apk),
            length = apk.size.toLong() + 1, onInput = { inputOpened.set(true) }) },
            { fail("must not verify") })
        try { transfer.fetch(release()); fail("oversized content length") }
        catch (e: IOException) { assertTrue(e.message!!.contains("exceeds advertised")) }
        assertFalse(inputOpened.get())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test fun chunkedOverrunReadsOnlyOneSentinelAndNeverWritesPastAdvertisedSize() = runBlocking {
        val release = release()
        val payload = apk + ByteArray(64_000) { 99 }
        var read = 0
        var maximumWritten = 0L
        val partial = File(directory, UpdateCacheFiles.partialName(release))
        val input = object : InputStream() {
            override fun read(): Int = if (read >= payload.size) -1 else payload[read++].toInt() and 255
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                maximumWritten = maxOf(maximumWritten, partial.length())
                val n = minOf(len, payload.size - read)
                if (n == 0) return -1
                payload.copyInto(bytes, off, read, read + n)
                read += n
                return n
            }
        }
        val transfer = ApkTransfer(directory, { _, _ -> fakeConnection(input) }, { fail("must not verify") })
        try { transfer.fetch(release); fail("overlong chunked response") }
        catch (e: IOException) { assertTrue(e.message!!.contains("exceeds advertised")) }
        assertEquals(apk.size + 1, read)
        assertTrue(maximumWritten <= apk.size.toLong())
        assertFalse(partial.exists())
        assertFalse(File(directory, UpdateCacheFiles.verifiedName(release)).exists())
    }

    @Test fun validShortRangeResumesNextSegmentAndNeverMarksReadyPrematurely() = runBlocking {
        val release = release()
        partial(release, apk.copyOf(100_000))
        val firstBody = apk.copyOfRange(100_000, 200_000)
        val transfer = ApkTransfer(directory, { _, from ->
            assertEquals(100_000L, from)
            fakeConnection(ByteArrayInputStream(firstBody), firstBody.size.toLong(), 206,
                "bytes 100000-199999/${apk.size}")
        }, { fail("must not verify incomplete response") })
        try { transfer.fetch(release); fail("range shorter than whole release") }
        catch (_: java.io.EOFException) { }
        assertEquals(200_000L, File(directory, UpdateCacheFiles.partialName(release)).length())
        assertFalse(File(directory, UpdateCacheFiles.verifiedName(release)).exists())
    }

    @Test fun cancelledVerificationRetainsCompleteVerifiedChecksumPartialForRecovery() {
        val release = release()
        val pending = partial(release, apk)
        try {
            fetch(release) { throw CancellationException("cancel during identity verification") }
            fail("cancel must not complete")
        } catch (_: CancellationException) { }
        assertTrue(pending.exists())
        assertFalse(File(directory, UpdateCacheFiles.verifiedName(release)).exists())
        assertArrayEquals(apk, fetch(release).readBytes())
        assertFalse(pending.exists())
        assertTrue(ranges.isEmpty())
    }

    @Test fun replacementAndPruneWaitForCancelledBlockingWriterToClose() = runBlocking {
        val release = release()
        val reading = CountDownLatch(1)
        val unblockRead = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val nextStarted = CountDownLatch(1)
        val nextOpened = CountDownLatch(1)
        val pruneStarted = CountDownLatch(1)
        val pruneEntered = CountDownLatch(1)
        val blocked = object : InputStream() {
            override fun read(): Int = error("buffered read expected")
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                reading.countDown()
                check(unblockRead.await(5, TimeUnit.SECONDS))
                val n = minOf(len, 8192)
                apk.copyInto(bytes, off, 0, n)
                return n
            }
        }
        val first = async(Dispatchers.IO) {
            ApkTransfer(directory, { _, _ -> fakeConnection(blocked, onDisconnect = { closed.set(true) }) },
                { fail("cancelled transfer must not verify") }).fetch(release)
        }
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            first.cancel()
            val second = async(Dispatchers.IO) {
                nextStarted.countDown()
                ApkTransfer(directory, { _, from ->
                    assertTrue("old connection must have disconnected", closed.get())
                    assertEquals(null, from)
                    nextOpened.countDown()
                    fakeConnection(ByteArrayInputStream(apk), apk.size.toLong())
                }, { verified++ }).fetch(release)
            }
            val prune = async(Dispatchers.IO) {
                pruneStarted.countDown()
                UpdateCacheFiles.exclusive {
                    assertTrue("old connection must have disconnected before pruning", closed.get())
                    pruneEntered.countDown()
                    UpdateCacheFiles.prune(directory, release)
                }
            }
            assertTrue(nextStarted.await(5, TimeUnit.SECONDS))
            assertTrue(pruneStarted.await(5, TimeUnit.SECONDS))
            assertFalse(nextOpened.await(100, TimeUnit.MILLISECONDS))
            assertFalse(pruneEntered.await(100, TimeUnit.MILLISECONDS))
            unblockRead.countDown()
            try { first.await(); fail("cancelled transfer") }
            catch (_: CancellationException) { }
            assertArrayEquals(apk, second.await().readBytes())
            prune.await()
            assertEquals(0L, bytesSent) // fake connections only
            assertEquals(1, verified)
        } finally {
            unblockRead.countDown()
        }
    }

    @Test fun fullProgressIsEmittedOnlyAfterIdentityVerificationAndAtomicPromotion() {
        val release = release()
        val progress = mutableListOf<Float?>()
        val file = fetch(release, progress) {
            assertTrue(progress.none { it == 1f })
            assertFalse(File(directory, UpdateCacheFiles.verifiedName(release)).exists())
        }
        assertEquals(1f, progress.last())
        assertTrue(file.exists())
        assertFalse(File(directory, UpdateCacheFiles.partialName(release)).exists())
    }
}
