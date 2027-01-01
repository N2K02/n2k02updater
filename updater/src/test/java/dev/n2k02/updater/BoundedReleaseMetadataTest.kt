package dev.n2k02.updater

import java.io.ByteArrayInputStream
import java.io.IOException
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

    @Test fun boundedOffsetsMatchPlatformObjectsOnSyntheticCorpus() {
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
            assertEquals(0, expected.size % 2)
            assertTrue(expected.indices.step(2).all { i ->
                expected[i] < expected[i+1] && json[expected[i]] == '{' && json[expected[i+1]-1] == '}'
            })
            val whole = JSONArray(json)
            val objects = (0 until whole.length()).mapNotNull { whole.optJSONObject(it)?.toString() }
            assertEquals(objects, BoundedReleaseMetadata.records(json).map(JSONObject::toString).toList())
        }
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

    @Test fun rejectsMalformedTruncatedAndInvalidUnicode() {
        val bad = listOf("[{},]", "[{]", "[00]", "[1.]", "[-]", "[1e]", "[tru]",
            "[\"\\x\"]", "[\"\\u12z4\"]", "[\"\n\"]", "[{}]x", "[{'a':1}]",
            "[{\"a\":1,}]", "[[1 2]]", "[\"\uD800\"]")
        val valid = "[{\"é\":\"😀 \\uD800\",\"a\":[null,true,1.3e+9]}]"
        for (json in bad + (0 until valid.length).map { valid.substring(0, it) }) {
            assertNull("managed malformed accepted", BoundedReleaseMetadata.scanManaged(json, true))
            assertThrows(IOException::class.java) { BoundedReleaseMetadata.records(json) }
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
            assertThrows(IOException::class.java) { BoundedReleaseMetadata.records(invalid) }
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

    @Test fun boundedLargeFeedHasExactRecordCountAndWinner() {
        val feed = (0 until 100).map {
            JSONObject(release(it)).put("detail", "Synthetic release metadata 😀".repeat(180)).toString()
        }.joinToString(",", "[", "]")
        val spans = requireNotNull(BoundedReleaseMetadata.scanManaged(feed, true))
        assertEquals(200, spans.size)
        assertEquals(100, BoundedReleaseMetadata.records(feed).count())
        assertEquals("experimental-pr-1-run-99", GitHubReleaseSource.parseExperimentalReleases(feed, 0)?.tag)
    }
}
