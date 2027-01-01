package dev.n2k02.updater

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.json.JSONException
import org.json.JSONTokener

/**
 * Bounds public network metadata before any JSON object allocation. A feed is
 * scanned once and only its release objects are decoded individually; no
 * unbounded JSONArray, no list of all decoded offers. URL/track/version/
 * checksum decisions still belong to the original managed parser; Android
 * verifies the downloaded APK package, version and signing identity.
 */
internal object BoundedReleaseMetadata {
    const val MAX_FEED = 8 * 1024 * 1024
    const val MAX_MANIFEST = 256 * 1024
    const val MAX_RECORDS = 100 // GitHub per_page=100
    private const val MAX_DEPTH = 32
    private const val MAX_MEMBERS = 512
    private const val MAX_VALUES = 100_000
    private const val MAX_CURSOR_GAP_CHARS = 16 * 1024

    /** Read only the configured limit plus one byte, never trust Content-Length. */
    fun read(input: InputStream, limit: Int): String {
        require(limit in 1..MAX_FEED)
        val bytes = ByteArrayOutputStream(minOf(limit, 8192))
        val buffer = ByteArray(minOf(limit, 8192))
        while (true) {
            val remaining = limit - bytes.size()
            val n = input.read(buffer, 0, minOf(buffer.size, remaining + 1))
            if (n < 0) break
            if (n == 0) {
                val one = input.read()
                if (one < 0) break
                if (remaining == 0) throw IOException("Update metadata exceeds size limit")
                bytes.write(one)
            } else {
                if (n > remaining) throw IOException("Update metadata exceeds size limit")
                bytes.write(buffer, 0, n)
            }
        }
        return Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    }

    fun validateObject(json: String, limit: Int = MAX_FEED) {
        scan(json, false, limit)
    }

    fun records(json: String): Sequence<JSONObject> {
        val spans = scan(json, true, MAX_FEED)
        // Scan every span before returning an offer. A malformed record does
        // not become invisible by stopping on an earlier eligible release.
        if (spans.isEmpty()) return emptySequence()
        // A normal release feed is dense. The platform tokener has no portable
        // allocation-free seek operation; for unusually sparse feeds, retain
        // the previous isolated-record path instead of walking megabytes of
        // ignored non-object values one character at a time.
        var gapChars = 0
        var prior = 0
        for (i in spans.indices step 2) {
            gapChars += spans[i] - prior
            if (gapChars > MAX_CURSOR_GAP_CHARS) {
                return sequence {
                    for (j in spans.indices step 2) {
                        yield(JSONObject(json.substring(spans[j], spans[j + 1])))
                    }
                }
            }
            prior = spans[i + 1]
        }
        return sequence {
            // Both scanner paths return exact UTF-16 object boundaries. Keep one
            // platform tokener over the already validated immutable feed: the
            // same JSONObject parser decodes each object without copying that
            // entire record or constructing a DOM for skipped non-object values.
            val cursor = JSONTokener(json)
            var previousEnd = 0
            for (i in spans.indices step 2) {
                val start = spans[i]
                val end = spans[i + 1]
                // The platform cursor has no portable position getter. Confirm
                // it stays synchronized across every gap, including whitespace,
                // commas, nested non-object entries and escaped UTF-16 content.
                for (at in previousEnd until start) {
                    if (cursor.next() != json[at]) throw IOException("Invalid update metadata cursor")
                }
                val record = try {
                    JSONObject(cursor)
                } catch (_: JSONException) {
                    // Some platform implementations include their entire source
                    // in syntaxException messages. Preserve rejection without
                    // exposing release metadata that a caller might log.
                    throw JSONException("Invalid update metadata record")
                }
                // A validated array record is always followed by another code
                // unit. Verify the parser stopped at its exact boundary, then
                // leave that unit for the next gap.
                if (end >= json.length || cursor.next() != json[end])
                    throw IOException("Invalid update metadata cursor")
                cursor.back()
                previousEnd = end
                yield(record)
            }
        }
    }

    private fun scan(json: String, array: Boolean, limit: Int): IntArray {
        if (json.length > limit) throw IOException("Update metadata exceeds size limit")
        return NativeMetadataScanner.scan(json, array) ?: scanManaged(json, array)
            ?: throw IOException("Invalid or oversized update metadata JSON")
    }

    internal fun scanManaged(json: String, array: Boolean): IntArray? {
        if (json.length > MAX_FEED) return null
        return try { Scanner(json).scan(array) } catch (_: Invalid) { null }
    }

    private class Invalid : Exception()

    /** Same limits, grammar and offsets as the Rust kernel. No JSON DOM allocation. */
    private class Scanner(private val text: String) {
        private var pos = 0
        private var nodes = 0
        private fun peek(): Char? = text.getOrNull(pos)
        private fun take(c: Char): Boolean {
            if (peek() != c) return false
            pos++
            return true
        }
        private fun need(c: Char) { if (!take(c)) throw Invalid() }
        private fun whitespace() {
            while (peek() == ' ' || peek() == '\t' || peek() == '\r' || peek() == '\n') pos++
        }
        private fun digit() = peek() in '0'..'9'
        private fun digits() {
            if (!digit()) throw Invalid()
            while (digit()) pos++
        }
        private fun literal(value: String) { value.forEach { need(it) } }
        private fun number() {
            take('-')
            if (take('0')) {
                if (digit()) throw Invalid()
            } else digits()
            if (take('.')) digits()
            if (take('e') || take('E')) {
                if (!take('+')) take('-')
                digits()
            }
        }
        private fun string() {
            need('"')
            while (pos < text.length) {
                val c = text[pos++]
                when {
                    c == '"' -> return
                    c < ' ' -> throw Invalid()
                    c == '\\' -> {
                        val escaped = peek() ?: throw Invalid()
                        pos++
                        if (escaped == 'u') repeat(4) {
                            val hex = peek() ?: throw Invalid()
                            if (hex !in '0'..'9' && hex !in 'A'..'F' && hex !in 'a'..'f') throw Invalid()
                            pos++
                        } else if (escaped !in "\"/\\bfnrt") throw Invalid()
                    }
                    c.isHighSurrogate() -> {
                        if (peek()?.isLowSurrogate() != true) throw Invalid()
                        pos++
                    }
                    c.isLowSurrogate() -> throw Invalid()
                }
            }
            throw Invalid()
        }
        private fun value(depth: Int) {
            if (depth > MAX_DEPTH || nodes >= MAX_VALUES) throw Invalid()
            nodes++
            whitespace()
            when (peek()) {
                '{' -> container(true, depth)
                '[' -> container(false, depth)
                '"' -> string()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                '-', in '0'..'9' -> number()
                else -> throw Invalid()
            }
        }
        private fun container(obj: Boolean, depth: Int) {
            need(if (obj) '{' else '[')
            val close = if (obj) '}' else ']'
            whitespace()
            if (take(close)) return
            repeat(MAX_MEMBERS) {
                if (obj) {
                    whitespace()
                    string()
                    whitespace()
                    need(':')
                }
                value(depth + 1)
                whitespace()
                if (take(close)) return
                need(',')
            }
            throw Invalid()
        }
        fun scan(array: Boolean): IntArray {
            whitespace()
            val spans = IntArray(MAX_RECORDS * 2)
            var count = 0
            if (array) {
                need('[')
                nodes = 1
                whitespace()
                if (!take(']')) {
                    var closed = false
                    for (i in 0 until MAX_RECORDS) {
                        whitespace()
                        val begin = pos
                        val obj = peek() == '{'
                        value(2)
                        if (obj) {
                            spans[count++] = begin
                            spans[count++] = pos
                        }
                        whitespace()
                        if (take(']')) {
                            closed = true
                            break
                        }
                        need(',')
                    }
                    if (!closed) throw Invalid()
                }
            } else {
                if (peek() != '{') throw Invalid()
                value(1)
            }
            whitespace()
            if (pos != text.length) throw Invalid()
            return spans.copyOf(count)
        }
    }
}

/** No JNI trusts, authorizes or selects a release; only bounded offsets cross back. */
internal object NativeMetadataScanner {
    private const val OUTPUT_BYTES = BoundedReleaseMetadata.MAX_RECORDS * 8
    private val buffer = object : ThreadLocal<ByteBuffer>() {
        override fun initialValue() = ByteBuffer.allocateDirect(OUTPUT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    }
    @Volatile private var enabled = try {
        System.loadLibrary("n2k02_updater_metadata")
        true
    } catch (_: LinkageError) {
        false
    } catch (_: SecurityException) {
        false
    }
    private val objectUsed = AtomicBoolean(false)
    private val arrayUsed = AtomicBoolean(false)
    internal val nativeUsedForTesting: Boolean get() = enabled && (objectUsed.get() || arrayUsed.get())
    internal val available: Boolean get() = enabled

    @JvmStatic private external fun nativeInstallReady(uid: Int, version: Int, permission: Int, same: Int): Int

    fun installReady(uid: Int, version: Int, permission: Int, same: Boolean): Boolean = try {
        enabled && nativeInstallReady(uid, version, permission, if (same) 1 else 0) == 1
    } catch (_: LinkageError) {
        false
    }

    @JvmStatic private external fun nativeResumeRange(input:String, offset:Long, status:Int,
        expected:Long, cap:Long, output:ByteBuffer):Int

    /** Null = unavailable; empty = invalid; three values = validated range. */
    internal fun resumeRange(input:String,offset:Long,status:Int,expected:Long?,cap:Long):LongArray? {
        if(!enabled || input.length>128)return null
        if(expected!=null && expected<0)return LongArray(0)
        val out=buffer.get()?:return null
        val result=try{nativeResumeRange(input,offset,status,expected?:-1L,cap,out)}
            catch(_:LinkageError){return null} catch(_:SecurityException){return null}
        return when(result){
            -2 -> null
            -1 -> LongArray(0)
            0 -> LongArray(3){out.getLong(it*8)}
            else -> null
        }
    }

    @JvmStatic private external fun nativeScan(input: String, array: Int, output: ByteBuffer): Int

    /** Null means native unavailable; a native syntax/limit rejection is terminal. */
    @Throws(IOException::class)
    fun scan(json: String, array: Boolean): IntArray? {
        if (!enabled) return null
        if (json.length > BoundedReleaseMetadata.MAX_FEED) throw IOException("Update metadata exceeds size limit")
        val out = buffer.get() ?: return null
        val count = try {
            nativeScan(json, if (array) 1 else 0, out)
        } catch (_: LinkageError) {
            enabled = false
            return null
        } catch (_: SecurityException) {
            enabled = false
            return null
        }
        if (count == -2) return null
        if (count !in 0..BoundedReleaseMetadata.MAX_RECORDS || !array && count != 0)
            throw IOException("Invalid or oversized update metadata JSON")
        val result = IntArray(count * 2) { out.getInt(it * 4) }
        var previous = 0
        for (i in result.indices step 2) {
            val start = result[i]
            val end = result[i + 1]
            if (start < previous || end <= start || end > json.length ||
                json[start] != '{' || json[end - 1] != '}') throw IOException("Invalid update metadata index")
            previous = end
        }
        val used = if (array) arrayUsed else objectUsed
        if (used.compareAndSet(false, true)) {
            // Only a privacy-safe marker: never URLs, digests, release text or counts.
            // Android's local JVM test stub can throw for an unavailable Log API.
            try {
                android.util.Log.i("N2K02Updater", if (array) "Rust metadata array scan active"
                    else "Rust metadata object scan active")
            } catch (_: RuntimeException) { /* diagnostic only */ }
        }
        return result
    }
}
