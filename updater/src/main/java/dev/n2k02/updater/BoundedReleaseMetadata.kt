package dev.n2k02.updater

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import org.json.JSONObject
import org.json.JSONException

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

    fun records(json: String): Sequence<JSONObject> =
        records(json, { index ->
            java.util.logging.Logger.getLogger("N2K02Updater")
                .warning("Skipped invalid update record #$index")
        }, ::JSONObject)

    /** Only independently bounded records can be skipped. A syntactically
     * corrupt feed or a breached global resource cap remains a rejection.
     * Never log the record text or a platform exception containing it. */
    internal fun records(json: String, onSkipped: (Int) -> Unit,
                         decode: (String) -> JSONObject): Sequence<JSONObject> {
        val spans = scan(json, true, MAX_FEED)
        return sequence {
            for (i in spans.indices step 2) {
                val record = try {
                    decode(json.substring(spans[i], spans[i + 1]))
                } catch (_: JSONException) {
                    onSkipped(i / 2 + 1)
                    continue
                }
                yield(record)
            }
        }
    }

    private fun scan(json: String, array: Boolean, limit: Int): IntArray {
        if (json.length > limit) throw IOException("Update metadata exceeds size limit")
        return scanManaged(json, array)
            ?: throw IOException("Invalid or oversized update metadata JSON")
    }

    internal fun scanManaged(json: String, array: Boolean): IntArray? {
        if (json.length > MAX_FEED) return null
        return try { Scanner(json).scan(array) } catch (_: Invalid) { null }
    }

    private class Invalid : Exception()

    /** Single bounded structural parser. No JSON DOM allocation during indexing. */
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
