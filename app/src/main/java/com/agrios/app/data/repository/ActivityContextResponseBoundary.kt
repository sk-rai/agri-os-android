package com.agrios.app.data.repository

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import okhttp3.ResponseBody

internal enum class ActivityContextFailure { INVALID, BODY_LIMIT, STRING_LIMIT, DEPTH_LIMIT, NODE_LIMIT, NUMBER_LIMIT }
internal class ActivityContextRejected(val category: ActivityContextFailure = ActivityContextFailure.INVALID) :
    IllegalArgumentException("ACTIVITY_CONTEXT_${category.name}")

/** Independent bounded grammar; no changes to closed wire or settlement readers. */
internal object ActivityContextResponseBoundary {
    const val BODY = 1048576
    const val STRING = 262144
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    fun canonicalId(value: String) = uuid.matches(value)
    fun canonicalCode(value: String): Boolean = value.isNotEmpty() && value.length <= 50 &&
        value.all { it.code in 1..127 } && value.none { it in 'a'..'z' || it == ' ' } &&
        value.first().code !in whitespace && value.last().code !in whitespace
    // Python ASCII str.strip includes U+001C..U+001F as well as conventional whitespace.
    private val whitespace = setOf(9, 10, 11, 12, 13, 28, 29, 30, 31, 32)
    internal class Facts(val tenant: String, val actor: String, val farmer: String,
        val cycle: String, val stage: String, val code: String) {
        override fun toString() = "ActivityContextFacts(REDACTED)"
    }
    private fun need(ok: Boolean) { if (!ok) throw ActivityContextRejected() }
    private fun limit(ok: Boolean, kind: ActivityContextFailure) { if (!ok) throw ActivityContextRejected(kind) }
    // Streaming cap applies even when declared length is -1. Caller owns/ closes body.
    fun decode(body: ResponseBody): Facts {
        limit(body.contentLength() <= BODY, ActivityContextFailure.BODY_LIMIT)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        val input = body.byteStream()
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) throw ActivityContextRejected()
            limit(out.size().toLong() + n <= BODY, ActivityContextFailure.BODY_LIMIT)
            out.write(buffer, 0, n)
        }
        return decode(out.toByteArray())
    }
    private sealed class V {
        class Obj(val fields: Map<String, V>) : V()
        class Text(val text: String) : V()
        object Other : V()
        final override fun toString() = "ContextJson(REDACTED)"
    }
    private fun read(bytes: ByteArray): V {
        try {
            limit(bytes.size <= BODY, ActivityContextFailure.BODY_LIMIT)
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            need(!text.startsWith('\ufeff'))
            return Reader(text).document()
        } catch (e: ActivityContextRejected) { throw e }
        catch (_: Exception) { throw ActivityContextRejected() }
    }
    // Grammar-only seam: cannot issue facts/capabilities. Distinct fixed limit categories.
    internal fun inspectJson(bytes: ByteArray) { read(bytes) }
    fun decode(bytes: ByteArray): Facts {
        val m = (read(bytes) as? V.Obj)?.fields ?: throw ActivityContextRejected()
        need(m.keys == setOf("context_version", "tenant_id", "actor_id", "role", "relationship", "farmer_id",
            "crop_cycle_id", "cycle_status", "stage_instance_id", "stage_code", "stage_status"))
        fun text(k: String) = (m[k] as? V.Text)?.text ?: throw ActivityContextRejected()
        need(text("context_version") == "crop_activity_context.v1" && text("role") == "FARMER" &&
            text("relationship") == "SELF" && text("cycle_status") == "ACTIVE" && text("stage_status") == "ACTIVE")
        for (k in listOf("tenant_id", "actor_id", "farmer_id", "crop_cycle_id", "stage_instance_id")) need(canonicalId(text(k)))
        need(canonicalCode(text("stage_code")))
        return Facts(text("tenant_id"), text("actor_id"), text("farmer_id"), text("crop_cycle_id"),
            text("stage_instance_id"), text("stage_code"))
    }
    private class Reader(private val s: String) {
        private var p = 0
        private var nodes = 0
        private fun node() { limit(++nodes <= 32768, ActivityContextFailure.NODE_LIMIT) }
        private fun ws() { while (p < s.length && s[p] in " \t\r\n") p++ }
        private fun take(c: Char): Boolean = if (p < s.length && s[p] == c) { p++; true } else false
        private fun expect(c: Char) { need(take(c)) }
        fun document(): V { ws(); val v = value(1); ws(); need(p == s.length); return v }
        private fun string(): String {
            expect('"'); val out = StringBuilder(); var bytes = 0; var high: Char? = null
            fun append(c: Char) {
                if (c.isHighSurrogate()) { need(high == null); high = c; return }
                val pending = high
                val width = if (c.isLowSurrogate()) { need(pending != null); 4 }
                    else { need(pending == null); if (c.code <= 127) 1 else if (c.code <= 2047) 2 else 3 }
                limit(bytes + width <= STRING, ActivityContextFailure.STRING_LIMIT); bytes += width
                if (pending != null) { out.append(pending); high = null }; out.append(c)
            }
            while (p < s.length) {
                val c = s[p++]
                if (c == '"') { need(high == null); return out.toString() }
                need(c.code >= 32)
                if (c != '\\') append(c) else {
                    need(p < s.length)
                    when (val e = s[p++]) {
                        '"', '\\', '/' -> append(e)
                        'b' -> append('\b')
                        'f' -> append('\u000c')
                        'n' -> append('\n')
                        'r' -> append('\r')
                        't' -> append('\t')
                        'u' -> { need(p + 4 <= s.length); val h = s.substring(p, p + 4)
                            need(h.all { it in "0123456789abcdefABCDEF" }); append(h.toInt(16).toChar()); p += 4 }
                        else -> throw ActivityContextRejected()
                    }
                }
            }
            throw ActivityContextRejected()
        }
        private fun value(depth: Int): V {
            node(); limit(depth <= 32, ActivityContextFailure.DEPTH_LIMIT); ws(); need(p < s.length)
            return when (s[p]) {
                '"' -> V.Text(string())
                '{' -> { p++; ws(); val m = linkedMapOf<String, V>()
                    if (!take('}')) while (true) {
                        ws(); node(); val k = string(); need(k !in m); ws(); expect(':'); m[k] = value(depth + 1)
                        ws(); if (take('}')) break; expect(',')
                    }; V.Obj(m) }
                '[' -> { p++; ws(); if (!take(']')) while (true) {
                    value(depth + 1); ws(); if (take(']')) break; expect(',')
                }; V.Other }
                'n', 't', 'f' -> { val word = when (s[p]) { 'n' -> "null"; 't' -> "true"; else -> "false" }
                    need(s.startsWith(word, p)); p += word.length; V.Other }
                '-', in '0'..'9' -> {
                    val start = p
                    fun digit() = p < s.length && s[p] in '0'..'9'
                    fun advance() { p++; limit(p - start <= 1024, ActivityContextFailure.NUMBER_LIMIT) }
                    if (s[p] == '-') advance()
                    need(digit())
                    if (s[p] == '0') advance() else while (digit()) advance()
                    if (p < s.length && s[p] == '.') { advance(); need(digit()); while (digit()) advance() }
                    if (p < s.length && s[p] in "eE") {
                        advance(); if (p < s.length && s[p] in "+-") advance()
                        need(digit()); while (digit()) advance()
                    }; V.Other
                }
                else -> throw ActivityContextRejected()
            }
        }
    }
}
