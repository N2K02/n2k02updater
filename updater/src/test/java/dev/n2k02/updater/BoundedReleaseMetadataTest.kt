package dev.n2k02.updater

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Random
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BoundedReleaseMetadataTest {
    private fun release(index: Int, code: Long = 1000L + index): String = JSONObject()
        .put("tag_name", "experimental-pr-1-run-$index").put("draft", false).put("prerelease", true)
        .put("body", "Version code: $code\n- Synthetic Unicode 😀 écran")
        .put("assets", JSONArray().put(JSONObject().put("name", "fixture.apk")
            .put("browser_download_url", "https://github.com/example/fixture/releases/download/v$index/fixture.apk")
            .put("digest", "sha256:" + "a".repeat(64)).put("size", 1234))).toString()

    @Test fun nativeAndManagedOffsetsAgreeOnSyntheticCorpus() {
        val rng = Random(20270101)
        val cases = mutableListOf(
            " [null, {\"a\":\"😀,{}[]\\uD800\"}, 3.2e-2, {\"B\":[{}]} ] ",
            "[]", "[{\"é\":\"\\uD834\\uDD1E\"}]",
        )
        val feed = (0 until 100).map { release(it) }.joinToString(",", "[", "]")
        cases += feed
        repeat(600) {
            val value = JSONObject().put("index", it).put("text", "😀 $ \\ \" " + rng.nextInt())
                .put("array", JSONArray().put(false).put(JSONObject.NULL).put(rng.nextDouble())).toString()
            cases += "[$value,null,$value]"
        }
        for (json in cases) {
            val expected = requireNotNull(BoundedReleaseMetadata.scanManaged(json, true))
            if (NativeMetadataScanner.available) {
                assertArrayEquals(expected, NativeMetadataScanner.scan(json, true))
            }
            val whole = JSONArray(json)
            val objects = (0 until whole.length()).mapNotNull { whole.optJSONObject(it)?.toString() }
            assertEquals(objects, BoundedReleaseMetadata.records(json).map(JSONObject::toString).toList())
        }
        if (System.getProperty("n2k02.updater.metadata.native.required") == "true")
            assertTrue("actual native scanner must have run", NativeMetadataScanner.nativeUsedForTesting)
    }

    @Test fun cursorMatchesExactIsolatedObjectsAcrossSkippedNestedValues() {
        val first = release(1, 1300)
        val high = release(9, 1500)
        val tied = release(7, 1500)
        val ignored = JSONArray().put(JSONObject().put("hidden", "ignored { } 😀"))
            .put("escaped \\uD800 \" comma, {} []")
            .put(JSONArray().put(1).put(JSONObject().put("nested", true)))
        val bigSkipped = "😀".repeat(20_000)
        val nestedSkipped = JSONArray().put(JSONObject().put("not a release", "x"))
        val feeds = listOf(
            " \r\n[ $first,\n null,\t$ignored, -2.3e+9, true, \"\\u0000\", $high, $tied ] \t",
            "[\"$bigSkipped\", $first, $nestedSkipped, $high]",
            "[{\"a\":1,\"a\":2},$first]", // retain platform duplicate-key behavior
            "[{}, $first, {}, $high, null]",
        )
        for (json in feeds) {
            val spans = requireNotNull(BoundedReleaseMetadata.scanManaged(json, true))
            val before = (spans.indices step 2).mapNotNull { i ->
                try { JSONObject(json.substring(spans[i], spans[i + 1])).toString() }
                catch (_: org.json.JSONException) { null }
            }
            val sequence = BoundedReleaseMetadata.records(json)
            assertEquals(before, sequence.map(JSONObject::toString).toList())
            assertEquals("sequence must be fresh for every iteration", before,
                sequence.map(JSONObject::toString).toList())
        }
        val winner = requireNotNull(GitHubReleaseSource.parseExperimentalReleases(feeds.first(), 0))
        assertEquals("experimental-pr-1-run-9", winner.tag)
        assertThrows(IOException::class.java) {
            BoundedReleaseMetadata.records("[$first, $high")
        }
    }

    @Test fun oneInvalidRecordDoesNotHideOtherBoundedRecords() {
        val first = release(1)
        val last = release(3)
        val skipped = mutableListOf<Int>()
        val json = "[$first,{\"invalid\":true},$last]"
        val records = BoundedReleaseMetadata.records(json, { skipped += it }) { raw ->
            if (raw.contains("\"invalid\"")) throw org.json.JSONException("fixture rejection")
            JSONObject(raw)
        }.toList()
        assertEquals(listOf(JSONObject(first).toString(), JSONObject(last).toString()),
            records.map(JSONObject::toString))
        assertEquals(listOf(2), skipped)
        assertThrows(IOException::class.java) {
            BoundedReleaseMetadata.records("[$first,{broken,$last]", {}, ::JSONObject)
        }
    }

    @Test fun rejectsMalformedTruncatedAndInvalidUnicodeInBothPaths() {
        val bad = listOf("[{},]", "[{]", "[00]", "[1.]", "[-]", "[1e]", "[tru]",
            "[\"\\x\"]", "[\"\\u12z4\"]", "[\"\n\"]", "[{}]x", "[{'a':1}]",
            "[{\"a\":1,}]", "[[1 2]]", "[\"\uD800\"]")
        val valid = "[{\"é\":\"😀 \\uD800\",\"a\":[null,true,1.3e+9]}]"
        for (json in bad + (0 until valid.length).map { valid.substring(0, it) }) {
            assertNull("managed malformed accepted", BoundedReleaseMetadata.scanManaged(json, true))
            if (NativeMetadataScanner.available)
                assertThrows(IOException::class.java) { NativeMetadataScanner.scan(json, true) }
        }
        assertThrows(IOException::class.java) { PublishedUpdateSource.parse("{broken", 0L, false) }
        assertThrows(IOException::class.java) { GitHubReleaseSource.parseExperimentalReleases("[{}]x", 0L) }
        assertNull(GitHubReleaseSource.parseTrackedReleases("[{}]x",
            UpdateConfig("example/fixture", "dev.fixture", 0, true, "adb")))
    }

    @Test fun capsBytesRecordsMembersDepthAndTotalNodes() {
        val exactly = List(100) { "0" }.joinToString(",", "[", "]")
        assertNotNull(BoundedReleaseMetadata.scanManaged(exactly, true))
        val oversized = List(101) { "0" }.joinToString(",", "[", "]")
        val members = List(513) { "0" }.joinToString(",", "[[", "]]")
        val nested = "[".repeat(32) + "0" + "]".repeat(32)
        val many = List(100) {
            List(2) { List(512) { "0" }.joinToString(",", "[", "]") }.joinToString(",", "[", "]")
        }.joinToString(",", "[", "]")
        for (invalid in listOf(oversized, members, nested, many)) {
            assertNull(BoundedReleaseMetadata.scanManaged(invalid, true))
            if (NativeMetadataScanner.available)
                assertThrows(IOException::class.java) { NativeMetadataScanner.scan(invalid, true) }
        }
        assertThrows(IOException::class.java) {
            PublishedUpdateSource.parse("{\"note\":\"" + "a".repeat(BoundedReleaseMetadata.MAX_MANIFEST) + "\"}", 1, false)
        }
        assertThrows(IOException::class.java) {
            GitHubReleaseSource.parseExperimentalReleases(" ".repeat(BoundedReleaseMetadata.MAX_FEED + 1), 0)
        }
        assertEquals("é", BoundedReleaseMetadata.read(ByteArrayInputStream("é".toByteArray()), 2))
        assertThrows(IOException::class.java) { BoundedReleaseMetadata.read(ByteArrayInputStream("é".toByteArray()), 1) }
        assertThrows(IOException::class.java) { BoundedReleaseMetadata.read(ByteArrayInputStream(byteArrayOf(0xc3.toByte())), 4) }
        var bytesRead = 0
        val endless = object : java.io.InputStream() {
            override fun read(): Int { bytesRead++; return 32 }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                b.fill(32, off, off + len); bytesRead += len; return len
            }
        }
        assertThrows(IOException::class.java) { BoundedReleaseMetadata.read(endless, 64) }
        assertEquals(65, bytesRead)
    }

    @Test fun stableTieOrderAndExistingEligibilityStillDecideOffers() {
        val feed = listOf(release(1, 1300), "null", release(9, 1300), release(3, 1299))
            .joinToString(",", "[", "]")
        val selected = requireNotNull(GitHubReleaseSource.parseExperimentalReleases(feed, 1))
        assertEquals("experimental-pr-1-run-1", selected.tag)
        assertEquals("a".repeat(64), selected.sha256)
        assertNull(GitHubReleaseSource.parseExperimentalReleases(feed, 1300))
        val rejected = release(5, 1500).replace("https://github.com/", "http://github.com/")
        assertEquals(selected, GitHubReleaseSource.parseExperimentalReleases(
            "[$rejected,${release(1,1300)}]", 1))
    }

    @Test fun stableVersionMappingRejectsOverflowWithoutChangingValidCodes() {
        assertEquals(Long.MAX_VALUE, GitHubReleaseSource.defaultVersionCode("v922337203685477580.7"))
        assertNull(GitHubReleaseSource.defaultVersionCode("v922337203685477580.8"))
        assertNull(GitHubReleaseSource.defaultVersionCode("v922337203685477580.9"))
        assertEquals(83L, GitHubReleaseSource.defaultVersionCode("v8.3"))
    }

    @Test fun actualJniRejectsWrongBufferWithoutMutation() {
        if (!NativeMetadataScanner.available) return
        val method = NativeMetadataScanner::class.java.getDeclaredMethod("nativeScan",
            String::class.java, Int::class.javaPrimitiveType, ByteBuffer::class.java).apply { isAccessible = true }
        assertEquals(-2, method.invoke(null, "[]", 1, ByteBuffer.allocate(800)))
        assertEquals(-2, method.invoke(null, "[]", 1, ByteBuffer.allocateDirect(4)))
        assertEquals(-2, method.invoke(null, "[]", 2, ByteBuffer.allocateDirect(800)))
        val sink = ByteBuffer.allocateDirect(800)
        sink.putInt(0, 0x12345678)
        assertEquals(-1, method.invoke(null, "[{", 1, sink))
        assertEquals(0x12345678, sink.getInt(0))
    }

    @Test fun syntheticScannerBenchmarkReportsActualPath() {
        val feed = (0 until 100).map {
            JSONObject(release(it)).put("detail", "Synthetic release metadata 😀".repeat(180)).toString()
        }.joinToString(",", "[", "]")
        val expected = requireNotNull(BoundedReleaseMetadata.scanManaged(feed, true))
        fun run(native: Boolean, loops: Int): Pair<Long, Long> {
            var checksum = 0L
            val start = System.nanoTime()
            repeat(loops) {
                val spans = if (native) NativeMetadataScanner.scan(feed, true)
                    ?: BoundedReleaseMetadata.scanManaged(feed, true)
                else BoundedReleaseMetadata.scanManaged(feed, true)
                checksum += requireNotNull(spans).sum()
            }
            return System.nanoTime() - start to checksum
        }
        assertEquals(run(false, 5).second, run(true, 5).second)
        val samples = (1..3).map { i ->
            if (i % 2 == 0) { val n = run(true, 15); run(false, 15) to n }
            else run(false, 15) to run(true, 15)
        }
        samples.forEach { (k,n) -> assertEquals(k.second,n.second) }
        assertEquals(200, expected.size)
        println("Synthetic 100-record metadata scan ${feed.length} UTF-16 units, 15 loops: managed median " +
            "${samples.map { it.first.first }.sorted()[1] / 1e6} ms; native/fallback median " +
            "${samples.map { it.second.first }.sorted()[1] / 1e6} ms, JNI=${NativeMetadataScanner.nativeUsedForTesting}")
    }
}
