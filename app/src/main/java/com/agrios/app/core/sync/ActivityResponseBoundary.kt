package com.agrios.app.core.sync

import com.agrios.app.data.repository.ActivityPair
import com.agrios.app.data.repository.QueuedActivityStore
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal enum class ActivityResponseFailure { INVALID, BODY_LIMIT, STRING_LIMIT, DEPTH_LIMIT, NODE_LIMIT }
internal class ActivityResponseRejected(val category: ActivityResponseFailure = ActivityResponseFailure.INVALID) :
    IllegalArgumentException("ACTIVITY_RESPONSE_${category.name}")

/** Separate response grammar: does not broaden the frozen-wire parser's version-only number. */
internal object ActivityResponseBoundary {
    internal class Outcomes(val accepted: List<QueuedActivityStore.Acceptance>,
        val held: Map<String, QueuedActivityStore.HeldOutcome>) {
        override fun toString() = "ActivityOutcomes(REDACTED)"
    }
    private sealed class V {
        class Obj(val fields: Map<String, V>) : V()
        class Arr(val items: List<V>) : V()
        class Text(val text: String) : V()
        class Count(val count: Int) : V()
        object Nil : V()
        final override fun toString() = "ResponseValue(REDACTED)"
    }
    private fun need(ok: Boolean) { if (!ok) throw ActivityResponseRejected() }
    private fun limit(ok: Boolean, category: ActivityResponseFailure) { if (!ok) throw ActivityResponseRejected(category) }

    // Reader-only test seam has no outcome/settlement authority. Uses the identical production reader.
    internal fun inspectJson(bytes: ByteArray) { read(bytes) }

    private fun read(bytes: ByteArray): V {
        try {
            limit(bytes.size <= 2 * 1024 * 1024, ActivityResponseFailure.BODY_LIMIT)
            val source = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            need(!source.startsWith('\ufeff'))
            return Reader(source).document()
        } catch (failure: ActivityResponseRejected) { throw failure }
        catch (_: Exception) { throw ActivityResponseRejected() }
    }
    private fun obj(v: V): Map<String, V> = (v as? V.Obj)?.fields ?: throw ActivityResponseRejected()
    private fun arr(v: V?): List<V> = (v as? V.Arr)?.items ?: throw ActivityResponseRejected()
    private fun text(v: V?): String = (v as? V.Text)?.text ?: throw ActivityResponseRejected()
    private fun shape(m: Map<String, V>, required: Set<String>, optional: Set<String> = emptySet()) {
        need(m.keys.containsAll(required) && m.keys.all { it in required || it in optional })
    }
    private fun nullable(m: Map<String, V>, key: String) {
        if (key in m && m[key] !== V.Nil) text(m[key])
    }
    fun decode(bytes: ByteArray, submitted: List<ActivityPair>): Outcomes {
        try {
            need(submitted.isNotEmpty() && submitted.size <= 20)
            val byId = submitted.associateBy { it.queue.eventId }
            need(byId.size == submitted.size)
            val top = obj(read(bytes))
            shape(top, setOf("accepted", "accepted_details", "failed", "conflicts", "total_processed"))
            need((top["total_processed"] as? V.Count)?.count == submitted.size)
            val acceptedIds = arr(top["accepted"]).map(::text)
            need(acceptedIds.toSet().size == acceptedIds.size)
            val seen = mutableSetOf<String>()
            val details = arr(top["accepted_details"]).map { raw ->
                val d = obj(raw)
                shape(d, setOf("event_id", "entity_type", "entity_id", "activity_id", "outcome", "intent_version", "intent_sha256"))
                val id = text(d["event_id"])
                need(seen.add(id))
                val i = byId[id]?.intent ?: throw ActivityResponseRejected()
                val outcome = text(d["outcome"])
                need(text(d["entity_type"]) == "crop_activity" && text(d["activity_id"]) == i.activityId &&
                    text(d["entity_id"]) == i.activityId && text(d["intent_version"]) == i.intentVersion &&
                    i.intentVersion == ActivityWirePreparation.VERSION && text(d["intent_sha256"]) == i.intentSha256 &&
                    Regex("[0-9a-f]{64}").matches(i.intentSha256) && outcome in setOf("COMMITTED", "EXACT_REPLAY"))
                QueuedActivityStore.Acceptance(id, i.activityId, "crop_activity", i.activityId, i.intentVersion, i.intentSha256, outcome)
            }
            need(acceptedIds.toSet() == seen)
            val held = mutableMapOf<String, QueuedActivityStore.HeldOutcome>()
            for (raw in arr(top["failed"])) {
                val d = obj(raw)
                shape(d, setOf("event_id", "error_code", "message"), setOf("detail_code"))
                val id = text(d["event_id"])
                need(id in byId && seen.add(id))
                text(d["error_code"]); text(d["message"]); nullable(d, "detail_code")
                held[id] = QueuedActivityStore.HeldOutcome.REJECTED_HELD
            }
            for (raw in arr(top["conflicts"])) {
                val d = obj(raw)
                shape(d, setOf("event_id", "conflict_type"), setOf("resolution_strategy", "detail"))
                val id = text(d["event_id"])
                need(id in byId && seen.add(id))
                text(d["conflict_type"]); nullable(d, "resolution_strategy")
                if ("detail" in d) text(d["detail"])
                held[id] = QueuedActivityStore.HeldOutcome.CONFLICT_HELD
            }
            for (id in byId.keys - seen) held[id] = QueuedActivityStore.HeldOutcome.UNCERTAIN_HELD
            return Outcomes(details.toList(), held.toMap())
        } catch (failure: ActivityResponseRejected) { throw failure }
        catch (_: Exception) { throw ActivityResponseRejected() }
    }
    private class Reader(private val source: String) {
        private var p = 0
        private var nodes = 0
        private fun ws() { while (p < source.length && source[p] in " \t\r\n") p++ }
        private fun take(c: Char): Boolean = if (p < source.length && source[p] == c) { p++; true } else false
        private fun expect(c: Char) { need(take(c)) }
        fun document(): V { ws(); val v = value(1); ws(); need(p == source.length); return v }
        private fun node() { limit(++nodes <= 100000, ActivityResponseFailure.NODE_LIMIT) }
        private fun string(): String {
            expect('"')
            val out = StringBuilder()
            var decodedBytes = 0
            var high: Char? = null
            fun append(c: Char) {
                if (c.isHighSurrogate()) {
                    need(high == null); high = c; return
                }
                val pending = high
                val width = when {
                    c.isLowSurrogate() -> { need(pending != null); 4 }
                    else -> { need(pending == null); if (c.code <= 0x7f) 1 else if (c.code <= 0x7ff) 2 else 3 }
                }
                // Check decoded UTF-8 size BEFORE appending the next complete scalar.
                limit(decodedBytes + width <= 262144, ActivityResponseFailure.STRING_LIMIT)
                decodedBytes += width
                if (pending != null) { out.append(pending); high = null }
                out.append(c)
            }
            while (p < source.length) {
                val c = source[p++]
                if (c == '"') { need(high == null); return out.toString() }
                need(c.code >= 32)
                if (c != '\\') append(c) else {
                    need(p < source.length)
                    when (val e = source[p++]) {
                        '"', '\\', '/' -> append(e)
                        'b' -> append('\b')
                        'f' -> append('\u000c')
                        'n' -> append('\n')
                        'r' -> append('\r')
                        't' -> append('\t')
                        'u' -> {
                            need(p + 4 <= source.length)
                            val h = source.substring(p, p + 4)
                            need(h.all { it in "0123456789abcdefABCDEF" })
                            append(h.toInt(16).toChar()); p += 4
                        }
                        else -> throw ActivityResponseRejected()
                    }
                }
            }
            throw ActivityResponseRejected()
        }
        private fun value(depth: Int): V {
            node(); limit(depth <= 32, ActivityResponseFailure.DEPTH_LIMIT); ws(); need(p < source.length)
            return when (source[p]) {
                '"' -> V.Text(string())
                'n' -> { need(source.startsWith("null", p)); p += 4; V.Nil }
                '[' -> {
                    p++; ws(); val items = mutableListOf<V>()
                    if (!take(']')) while (true) { items.add(value(depth + 1)); ws(); if (take(']')) break; expect(',') }
                    V.Arr(items)
                }
                '{' -> {
                    p++; ws(); val fields = linkedMapOf<String, V>()
                    if (!take('}')) while (true) {
                        // Node ceiling counts every JSON value AND every object member name.
                        // Depth counts value nesting; names add nodes, not an extra nesting level.
                        ws(); node(); val key = string(); need(key !in fields); ws(); expect(':')
                        fields[key] = value(depth + 1); ws(); if (take('}')) break; expect(',')
                    }
                    V.Obj(fields)
                }
                in '0'..'9' -> {
                    val start = p
                    while (p < source.length && source[p] in '0'..'9') p++
                    val token = source.substring(start, p)
                    need(token.length == 1 || token[0] != '0')
                    V.Count(token.toIntOrNull() ?: throw ActivityResponseRejected())
                }
                else -> throw ActivityResponseRejected()
            }
        }
    }
}
