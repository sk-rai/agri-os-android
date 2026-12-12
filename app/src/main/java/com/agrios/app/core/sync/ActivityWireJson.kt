package com.agrios.app.core.sync

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Restricted activity JSON, not the paused general sync canonicalization profile. */
internal sealed class ActivityJson {
    data class Obj(val members: Map<String, ActivityJson>) : ActivityJson()
    data class Seq(val values: List<ActivityJson>) : ActivityJson()
    data class Str(val value: String) : ActivityJson()
    data class Truth(val value: Boolean) : ActivityJson()
    object One : ActivityJson()
    object Nil : ActivityJson()
    final override fun toString() = "ActivityJson(REDACTED)"
}

internal enum class ActivityWireError { INVALID_INPUT, JSON_INVALID, LIMIT, ID, DATE, DECIMAL, CODE, UNSUPPORTED_UNICODE_PROFILE }
internal class ActivityWireRejected(val code: ActivityWireError) : IllegalArgumentException("ACTIVITY_WIRE_${code.name}")
internal fun activityCheck(ok: Boolean, code: ActivityWireError = ActivityWireError.INVALID_INPUT) {
    if (!ok) throw ActivityWireRejected(code)
}

internal object ActivityWireJson {
    const val BODY_BYTES = 2 * 1024 * 1024
    const val STRING_BYTES = 262144
    private const val HEX = "0123456789abcdef"
    val scalarOrder = Comparator<String> { a, b ->
        scalars(a); scalars(b)
        var i = 0
        var j = 0
        var result = 0
        while (i < a.length && j < b.length && result == 0) {
            val x = a.codePointAt(i)
            val y = b.codePointAt(j)
            result = x.compareTo(y)
            i += Character.charCount(x)
            j += Character.charCount(y)
        }
        if (result != 0) result else (a.length - i).compareTo(b.length - j)
    }

    fun scalars(value: String) {
        var i = 0
        while (i < value.length) {
            val c = value[i++]
            when {
                c.isHighSurrogate() -> activityCheck(i < value.length && value[i++].isLowSurrogate(), ActivityWireError.JSON_INVALID)
                c.isLowSurrogate() -> throw ActivityWireRejected(ActivityWireError.JSON_INVALID)
            }
        }
    }

    fun inputString(value: String) {
        scalars(value)
        activityCheck(value.toByteArray(Charsets.UTF_8).size <= STRING_BYTES, ActivityWireError.LIMIT)
    }

    fun render(value: ActivityJson, sortKeys: Boolean = false): String {
        val out = StringBuilder()
        var nodes = 0
        fun string(s: String) {
            scalars(s)
            out.append('"')
            for (c in s) when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000c' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (c.code < 32) {
                    out.append("\\u00").append(HEX[c.code shr 4]).append(HEX[c.code and 15])
                } else out.append(c)
            }
            out.append('"')
        }
        fun emit(v: ActivityJson, depth: Int) {
            activityCheck(++nodes <= 1000000 && depth <= 128 && out.length <= BODY_BYTES * 4, ActivityWireError.LIMIT)
            when (v) {
                is ActivityJson.Str -> string(v.value)
                is ActivityJson.Truth -> out.append(if (v.value) "true" else "false")
                ActivityJson.One -> out.append('1')
                ActivityJson.Nil -> out.append("null")
                is ActivityJson.Seq -> {
                    out.append('[')
                    v.values.forEachIndexed { i, item -> if (i != 0) out.append(','); emit(item, depth + 1) }
                    out.append(']')
                }
                is ActivityJson.Obj -> {
                    out.append('{')
                    val keys = if (sortKeys) v.members.keys.sortedWith(scalarOrder) else v.members.keys.toList()
                    keys.forEachIndexed { i, key ->
                        if (i != 0) out.append(',')
                        string(key); out.append(':'); emit(v.members.getValue(key), depth + 1)
                    }
                    out.append('}')
                }
            }
        }
        emit(value, 0)
        activityCheck(out.toString().toByteArray(Charsets.UTF_8).size <= BODY_BYTES * 4, ActivityWireError.LIMIT)
        return out.toString()
    }

    fun envelope(value: ActivityJson): String {
        fun tag(v: ActivityJson): ActivityJson.Seq = ActivityJson.Seq(when (v) {
            ActivityJson.Nil -> listOf(ActivityJson.Str("null"))
            ActivityJson.One -> listOf(ActivityJson.Str("number"), ActivityJson.Str("1"), ActivityJson.Str("1"))
            is ActivityJson.Str -> listOf(ActivityJson.Str("string"), v)
            is ActivityJson.Truth -> listOf(ActivityJson.Str("boolean"), v)
            is ActivityJson.Seq -> listOf(ActivityJson.Str("array"), ActivityJson.Seq(v.values.map(::tag)))
            is ActivityJson.Obj -> listOf(ActivityJson.Str("object"), ActivityJson.Seq(v.members.keys.sortedWith(scalarOrder).map {
                ActivityJson.Seq(listOf(ActivityJson.Str(it), tag(v.members.getValue(it))))
            }))
        })
        return render(ActivityJson.Seq(listOf(ActivityJson.Str("sync_envelope.v1"), tag(value))))
    }

    fun parse(bytes: ByteArray): ActivityJson {
        activityCheck(bytes.size <= BODY_BYTES, ActivityWireError.LIMIT)
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { throw ActivityWireRejected(ActivityWireError.JSON_INVALID) }
        activityCheck(!text.startsWith('\ufeff'), ActivityWireError.JSON_INVALID)
        return Parser(text).document()
    }

    private class Parser(private val text: String) {
        private var pos = 0
        private var nodes = 0
        private fun invalid(): Nothing = throw ActivityWireRejected(ActivityWireError.JSON_INVALID)
        private fun whitespace() { while (pos < text.length && text[pos] in " \t\r\n") pos++ }
        private fun take(c: Char): Boolean = if (pos < text.length && text[pos] == c) { pos++; true } else false
        private fun expect(c: Char) { if (!take(c)) invalid() }
        fun document(): ActivityJson {
            whitespace()
            val result = value(1)
            whitespace()
            if (pos != text.length) invalid()
            return result
        }
        private fun string(): String {
            expect('"')
            val out = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                if (c == '"') return out.toString().also { ActivityWireJson.inputString(it) }
                if (c.code < 32) invalid()
                if (c != '\\') out.append(c) else {
                    if (pos >= text.length) invalid()
                    when (val escape = text[pos++]) {
                        '"', '\\', '/' -> out.append(escape)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (pos + 4 > text.length) invalid()
                            val hex = text.substring(pos, pos + 4)
                            if (!hex.all { it in "0123456789abcdefABCDEF" }) invalid()
                            out.append(hex.toInt(16).toChar()); pos += 4
                        }
                        else -> invalid()
                    }
                }
            }
            invalid()
        }
        private fun literal(word: String, result: ActivityJson): ActivityJson {
            if (!text.startsWith(word, pos)) invalid()
            pos += word.length
            return result
        }
        private fun value(depth: Int): ActivityJson {
            activityCheck(++nodes <= 100000 && depth <= 32, ActivityWireError.LIMIT)
            whitespace()
            if (pos >= text.length) invalid()
            return when (text[pos]) {
                '"' -> ActivityJson.Str(string())
                'n' -> literal("null", ActivityJson.Nil)
                't' -> literal("true", ActivityJson.Truth(true))
                'f' -> literal("false", ActivityJson.Truth(false))
                '1' -> { pos++; ActivityJson.One } // Closed producer: version 1 is its sole JSON number.
                '[' -> {
                    pos++; whitespace()
                    val values = mutableListOf<ActivityJson>()
                    if (!take(']')) while (true) {
                        values.add(value(depth + 1)); whitespace()
                        if (take(']')) break
                        expect(',')
                    }
                    ActivityJson.Seq(values.toList())
                }
                '{' -> {
                    pos++; whitespace()
                    val values = linkedMapOf<String, ActivityJson>()
                    if (!take('}')) while (true) {
                        whitespace()
                        val key = string()
                        if (values.containsKey(key)) invalid()
                        whitespace(); expect(':')
                        values[key] = value(depth + 1); whitespace()
                        if (take('}')) break
                        expect(',')
                    }
                    ActivityJson.Obj(values.toMap())
                }
                else -> invalid()
            }
        }
    }
}
