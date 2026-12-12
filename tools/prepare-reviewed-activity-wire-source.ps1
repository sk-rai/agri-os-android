# Source generation only. Compatible with Windows PowerShell 5.1 and PowerShell 7.
# Does not compile, run tests/application code, open databases, access devices/network,
# provision dependencies, stage, commit, or push. Never overwrites an existing target.
[CmdletBinding()]
param(
    [string]$Worksheet = 'C:\Users\SANTOSH\.codex\visualizations\2026\08\04\019fcd95-b573-7a23-8de2-bcf7bbb4d5ae\android-queued-crop-activity-expectation-v1.json'
)
$ErrorActionPreference = 'Stop'
$root = 'C:\Users\SANTOSH\Documents\FarmInt'
$utf8 = New-Object System.Text.UTF8Encoding($false, $true)
$fixtureHash = '862C9F891CCE0384C1C4125043CA8038F58F2DE5F42A077FF7F356F8C26DD4C9'
if ((Get-FileHash -LiteralPath $Worksheet -Algorithm SHA256).Hash -cne $fixtureHash) {
    throw 'ACTIVITY_WORKSHEET_HASH_MISMATCH'
}
$fixtureBytes = [IO.File]::ReadAllBytes($Worksheet)
try { $fixture = $utf8.GetString($fixtureBytes) | ConvertFrom-Json }
catch { throw 'ACTIVITY_WORKSHEET_JSON_INVALID' }
if ($fixture.pinned_backend_commit -cne 'ee522f68ce68fa18d88b729accda73160ab24c48') {
    throw 'ACTIVITY_WORKSHEET_BACKEND_PIN_MISMATCH'
}
$decoded = @{}
$texts = @{}
foreach ($name in @('wire', 'tagged_envelope', 'canonical_intent')) {
    $artifact = $fixture.artifacts.$name
    try {
        $bytes = [Convert]::FromBase64String($artifact.base64)
        if ([Convert]::ToBase64String($bytes) -cne $artifact.base64) { throw 'base64' }
        $text = $utf8.GetString($bytes)
        $decoded[$name] = $text | ConvertFrom-Json
        $texts[$name] = $text
        $sha = [Security.Cryptography.SHA256]::Create()
        try { $hash = [BitConverter]::ToString($sha.ComputeHash($bytes)).Replace('-', '').ToLowerInvariant() }
        finally { $sha.Dispose() }
        if ($bytes.Length -ne $artifact.utf8_byte_length -or $hash -cne $artifact.sha256) { throw 'identity' }
    } catch { throw "ACTIVITY_WORKSHEET_ARTIFACT_INVALID_$name" }
}
if (-not [string]::Equals($decoded.canonical_intent.sync_envelope_canonical,
        $texts.tagged_envelope, [StringComparison]::Ordinal) -or
    $decoded.canonical_intent.tenant_id -cne '00000000-0000-0000-0000-000000000010' -or
    $decoded.canonical_intent.actor_id -cne '00000000-0000-0000-0000-000000000011') {
    throw 'ACTIVITY_WORKSHEET_CONTEXT_MISMATCH'
}
$files = [ordered]@{}
$files['app/src/main/java/com/agrios/app/core/sync/ActivityWireJson.kt'] = @'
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
'@
$files['app/src/main/java/com/agrios/app/core/sync/ActivityWirePreparation.kt'] = @'
package com.agrios.app.core.sync

import com.agrios.app.data.local.entity.QueuedActivityIntentEntity
import com.agrios.app.data.local.entity.SyncQueueEntity
import com.agrios.app.data.repository.ActivityPair
import com.agrios.app.data.repository.ActivityProofVerifier
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Locale

/** A trusted normalization capability, NOT user-supplied "already normalized" text. */
internal fun interface ActivityBusinessNfc {
    /** Exact backend-compatible NFC or null if this input is outside the verified profile. */
    fun normalize(raw: String): String?
}
internal object ActivityAsciiNfc : ActivityBusinessNfc {
    override fun normalize(raw: String): String? = raw.takeIf { it.all { c -> c.code <= 127 } }
}

/** Data only; this object confers no farmer/cycle/owner or authenticated-lease authority. */
internal class ActivityPreparationInput(
    val tenantId: String, val actorId: String, val activityId: String, val eventId: String,
    fields: Map<String, String?>, dependencies: List<String>, val createdAt: Long
) {
    val fields = fields.toMap()
    val dependencies = dependencies.toList()
    override fun toString() = "ActivityPreparationInput(REDACTED)"
}

/** No callers, database, HTTP, scheduler, ID replacement or UI integration are installed. */
internal class ActivityWirePreparation(private val nfc: ActivityBusinessNfc = ActivityAsciiNfc) {
    companion object {
        const val VERSION = "crop_activity_intent.v1"
        val payloadOrder = listOf("activity_id", "activity_type", "input_code", "input_name", "requested_stage_id",
            "requested_stage_code", "quantity", "quantity_unit", "area_applied", "area_unit", "input_rule_id",
            "product_id", "product_code", "package_id", "package_sku", "recommended_quantity", "recommended_quantity_unit",
            "actual_quantity", "actual_quantity_unit", "dosage_variance_reason", "cost_amount", "cost_currency", "activity_date",
            "gps_lat", "gps_lng", "notes", "irrigation_source", "duration_hours", "farmer_id", "crop_cycle_id")
        private val eventOrder = listOf("event_id", "entity_type", "entity_id", "operation", "payload", "version", "dependency_ids", "metadata")
        private val uuidPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val ids = setOf("farmer_id", "crop_cycle_id", "requested_stage_id", "input_rule_id", "product_id", "package_id")
        private val codes = mapOf("activity_type" to 30, "input_code" to 50, "requested_stage_code" to 50,
            "product_code" to 80, "package_sku" to 100, "quantity_unit" to 20, "area_unit" to 20,
            "recommended_quantity_unit" to 20, "actual_quantity_unit" to 20, "irrigation_source" to 100)
        private val decimalFields = setOf("quantity", "area_applied", "recommended_quantity", "actual_quantity",
            "cost_amount", "gps_lat", "gps_lng", "duration_hours")
        private val freeText = setOf("input_name", "notes", "dosage_variance_reason")
        private val types = setOf("FERTILIZER", "PESTICIDE", "IRRIGATION", "LABOR", "MACHINERY", "HARVEST", "SEED", "OTHER")
        private fun str(value: String?) = value?.let { ActivityJson.Str(it) } ?: ActivityJson.Nil
        private fun text(value: ActivityJson): String? = when (value) {
            ActivityJson.Nil -> null
            is ActivityJson.Str -> value.value
            else -> throw ActivityWireRejected(ActivityWireError.INVALID_INPUT)
        }
        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 255) }
    }

    private fun uuid(value: String): String = value.also { activityCheck(uuidPattern.matches(it), ActivityWireError.ID) }
    private fun businessText(raw: String, limit: Int? = null): String {
        ActivityWireJson.inputString(raw)
        activityCheck('\u0000' !in raw)
        activityCheck(limit == null || raw.codePointCount(0, raw.length) <= limit, ActivityWireError.LIMIT)
        val normalized = nfc.normalize(raw) ?: throw ActivityWireRejected(ActivityWireError.UNSUPPORTED_UNICODE_PROFILE)
        ActivityWireJson.inputString(normalized)
        activityCheck('\u0000' !in normalized)
        activityCheck(limit == null || normalized.codePointCount(0, normalized.length) <= limit, ActivityWireError.LIMIT)
        return normalized
    }
    private fun code(raw: String, limit: Int): String? {
        ActivityWireJson.inputString(raw)
        activityCheck('\u0000' !in raw)
        activityCheck(raw.all { it.code <= 127 }, ActivityWireError.UNSUPPORTED_UNICODE_PROFILE)
        activityCheck(raw.length <= limit, ActivityWireError.LIMIT)
        // Explicit ASCII subset of Python whitespace; no JVM/locale-dependent Unicode upper/strip.
        val stripped = raw.trim { it in "\t\n\u000b\u000c\r \u001c\u001d\u001e\u001f" }
        val result = stripped.map { if (it in 'a'..'z') (it.code - 32).toChar() else if (it == ' ') '_' else it }.joinToString("")
        activityCheck(result.length <= limit, ActivityWireError.LIMIT)
        return result.takeIf { it.isNotEmpty() }
    }
    private fun decimal(name: String, raw: String): String {
        activityCheck(raw.length <= 1024 && Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?").matches(raw), ActivityWireError.DECIMAL)
        val value = BigDecimal(raw).stripTrailingZeros()
        val scale = when (name) { "recommended_quantity", "actual_quantity" -> 3; "gps_lat", "gps_lng" -> 8; else -> 2 }
        val max = when (name) {
            "recommended_quantity", "actual_quantity" -> "999999999.999"
            "cost_amount" -> "9999999999.99"
            "gps_lat" -> "90"
            "gps_lng" -> "180"
            else -> "99999999.99"
        }
        activityCheck(value.scale() <= scale && value.abs() <= BigDecimal(max) &&
            (name in setOf("gps_lat", "gps_lng") || value.signum() >= 0), ActivityWireError.DECIMAL)
        return if (value.signum() == 0) "0" else value.toPlainString()
    }
    private fun date(raw: String): String {
        activityCheck(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(raw), ActivityWireError.DATE)
        val date = try { LocalDate.parse(raw) } catch (_: Exception) { throw ActivityWireRejected(ActivityWireError.DATE) }
        activityCheck(date.year in 1..9999, ActivityWireError.DATE)
        return raw
    }

    fun prepare(input: ActivityPreparationInput): ActivityPair = try { prepareChecked(input) }
    catch (e: ActivityWireRejected) { throw e }
    catch (_: Exception) { throw ActivityWireRejected(ActivityWireError.INVALID_INPUT) }

    private fun prepareChecked(input: ActivityPreparationInput): ActivityPair {
        uuid(input.tenantId); uuid(input.actorId); uuid(input.activityId); uuid(input.eventId)
        activityCheck(input.createdAt >= 0)
        val allowed = payloadOrder.toSet() - setOf("activity_id", "cost_currency")
        activityCheck(input.fields.keys.all { it in allowed })
        val deps = input.dependencies.map(::uuid)
        val payload = linkedMapOf<String, ActivityJson>()
        val normalizedFree = linkedMapOf<String, String>()
        for (name in payloadOrder) {
            val raw = input.fields[name]
            val value = when {
                name == "activity_id" -> input.activityId
                name == "cost_currency" -> "INR"
                raw == null -> null
                name in ids -> uuid(raw)
                name in codes -> code(raw, codes.getValue(name))
                name in decimalFields -> decimal(name, raw)
                name == "activity_date" -> date(raw)
                name in freeText -> { normalizedFree[name] = businessText(raw, if (name == "input_name") 200 else null); raw }
                else -> throw ActivityWireRejected(ActivityWireError.INVALID_INPUT)
            }
            payload[name] = str(value)
        }
        for (name in listOf("farmer_id", "crop_cycle_id", "activity_type", "activity_date")) {
            activityCheck(payload[name] is ActivityJson.Str)
        }
        activityCheck(text(payload.getValue("activity_type")) in types, ActivityWireError.CODE)
        val payloadObject = ActivityJson.Obj(payload.toMap())
        val dependencies = ActivityJson.Seq(deps.map { ActivityJson.Str(it) })
        val event = ActivityJson.Obj(linkedMapOf(
            "event_id" to str(input.eventId), "entity_type" to str("crop_activity"), "entity_id" to str(input.activityId),
            "operation" to str("CREATE"), "payload" to payloadObject, "version" to ActivityJson.One,
            "dependency_ids" to dependencies, "metadata" to ActivityJson.Obj(emptyMap())))
        val wire = ActivityWireJson.render(event)
        activityCheck(("{\"events\":[" + wire + "]}").toByteArray(Charsets.UTF_8).size <= ActivityWireJson.BODY_BYTES, ActivityWireError.LIMIT)
        val tagged = ActivityWireJson.envelope(event)
        val normalized = payload.mapValues { (key, v) ->
            if (key in freeText && v is ActivityJson.Str) str(normalizedFree.getValue(key)) else v
        }.toMutableMap()
        normalized.putAll(mapOf(
            "intent_version" to str(VERSION), "tenant_id" to str(input.tenantId), "actor_id" to str(input.actorId),
            "origin_kind" to str("SYNC"), "event_id" to str(input.eventId), "entity_type" to str("crop_activity"),
            "operation" to str("CREATE"), "client_version" to ActivityJson.One, "dependency_ids" to dependencies,
            "sync_envelope_canonical" to str(tagged)))
        val canonical = ActivityWireJson.render(ActivityJson.Obj(normalized.toMap()), sortKeys = true)
        val queue = SyncQueueEntity(input.eventId, "crop_activity", input.activityId, "CREATE", ActivityWireJson.render(payloadObject),
            createdAt = input.createdAt, originTenantId = input.tenantId, originUserId = input.actorId,
            dependencyIds = deps.takeIf { it.isNotEmpty() }?.joinToString(","), activityIntentId = input.activityId)
        val intent = QueuedActivityIntentEntity(input.activityId, input.eventId, input.tenantId, input.actorId,
            text(payload.getValue("farmer_id"))!!, text(payload.getValue("crop_cycle_id"))!!,
            text(payload.getValue("requested_stage_id")), text(payload.getValue("requested_stage_code")),
            VERSION, canonical, sha256(canonical.toByteArray(Charsets.UTF_8)), wire.toByteArray(Charsets.UTF_8), "PENDING", null, null, null)
        return ActivityPair(queue, intent)
    }

    /** Verification is not lease admission and does not authorize any state transition. Unwired. */
    fun verifier() = ActivityProofVerifier { q, i ->
        try {
            val frozenWire = i.eventWireUtf8.copyOf()
            val event = ActivityWireJson.parse(frozenWire) as? ActivityJson.Obj
                ?: throw ActivityWireRejected(ActivityWireError.INVALID_INPUT)
            activityCheck(event.members.keys.toList() == eventOrder)
            activityCheck(text(event.members.getValue("entity_type")) == "crop_activity" && text(event.members.getValue("operation")) == "CREATE")
            activityCheck(event.members["version"] === ActivityJson.One && (event.members["metadata"] as? ActivityJson.Obj)?.members?.isEmpty() == true)
            val payload = event.members["payload"] as? ActivityJson.Obj ?: throw ActivityWireRejected(ActivityWireError.INVALID_INPUT)
            activityCheck(payload.members.keys.toList() == payloadOrder)
            val fields = payload.members.mapValues { text(it.value) }
            activityCheck(fields["cost_currency"] == "INR" && fields["activity_id"] == i.activityId && q.activityIntentId == i.activityId && q.entityId == i.activityId)
            activityCheck(text(event.members.getValue("entity_id")) == i.activityId && text(event.members.getValue("event_id")) == i.eventId && q.eventId == i.eventId)
            val deps = (event.members["dependency_ids"] as? ActivityJson.Seq)?.values?.map { text(it) ?: throw ActivityWireRejected(ActivityWireError.ID) }
                ?: throw ActivityWireRejected(ActivityWireError.INVALID_INPUT)
            val rebuilt = prepare(ActivityPreparationInput(i.tenantId, i.userId, i.activityId, i.eventId,
                fields - setOf("activity_id", "cost_currency"), deps, q.createdAt))
            val expected = rebuilt.intent
            q.entityType == "crop_activity" && q.operation == "CREATE" && q.version == 1 &&
                q.originTenantId == i.tenantId && q.originUserId == i.userId &&
                q.payload == rebuilt.queue.payload && q.dependencyIds == rebuilt.queue.dependencyIds &&
                i.farmerId == expected.farmerId && i.cropCycleId == expected.cropCycleId &&
                i.requestedStageId == expected.requestedStageId && i.requestedStageCode == expected.requestedStageCode &&
                i.intentVersion == VERSION && i.intentSha256 == expected.intentSha256 &&
                i.canonicalIntentText == expected.canonicalIntentText && frozenWire.contentEquals(expected.eventWireUtf8)
        } catch (_: Exception) { false }
    }
}
'@
$files['app/src/test/java/com/agrios/app/core/sync/ActivityWirePreparationTest.kt'] = @'
package com.agrios.app.core.sync

import com.google.gson.JsonParser
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

/** Literal worksheet parity only; no Room, application, transport or backend is started. */
class ActivityWirePreparationTest {
    private val emoji = "\uD83D\uDE00"
    private val inputName = "Cafe\u0301 $emoji"
    private val notes = "quote \" slash \\ newline\n decomposed e\u0301 supplementary $emoji"
    private val fixtureNfc = ActivityBusinessNfc { raw -> when {
        raw.all { it.code <= 127 } -> raw
        raw == inputName -> "Caf\u00e9 $emoji"
        raw == notes -> "quote \" slash \\ newline\n decomposed \u00e9 supplementary $emoji"
        else -> null
    } }
    private val preparation = ActivityWirePreparation(fixtureNfc)
    private val resource by lazy {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/activity-wire/android-queued-crop-activity-expectation-v1.json")).use { it.readBytes() }
        assertEquals("862c9f891cce0384c1c4125043ca8038f58f2de5f42a077ff7f356f8c26dd4c9", ActivityWirePreparation.sha256(bytes))
        JsonParser.parseString(String(bytes, Charsets.UTF_8)).asJsonObject
    }
    private fun artifact(name: String): ByteArray {
        val node = resource.getAsJsonObject("artifacts").getAsJsonObject(name)
        val bytes = Base64.getDecoder().decode(node.get("base64").asString)
        assertEquals(node.get("utf8_byte_length").asInt, bytes.size)
        assertEquals(node.get("sha256").asString, ActivityWirePreparation.sha256(bytes))
        return bytes
    }
    private fun input(fields: Map<String, String?>? = null, deps: List<String>? = null): ActivityPreparationInput {
        val wire = JsonParser.parseString(String(artifact("wire"), Charsets.UTF_8)).asJsonObject
        val context = resource.getAsJsonObject("authenticated_context")
        val payload = wire.getAsJsonObject("payload").entrySet().associate { it.key to if (it.value.isJsonNull) null else it.value.asString }
        return ActivityPreparationInput(context.get("tenant_id").asString, context.get("actor_id").asString,
            wire.get("entity_id").asString, wire.get("event_id").asString,
            fields ?: (payload - setOf("activity_id", "cost_currency")), deps ?: wire.getAsJsonArray("dependency_ids").map { it.asString }, 1)
    }
    private fun rejected(block: () -> Unit): ActivityWireError {
        try { block() } catch (e: ActivityWireRejected) {
            assertEquals("ACTIVITY_WIRE_${e.code.name}", e.message)
            assertNull(e.cause)
            return e.code
        }
        error("EXPECTED_ACTIVITY_WIRE_REJECTION")
    }

    @Test fun matchesAllThreeIndependentArtifactsAndLocalDigest() {
        val pair = preparation.prepare(input())
        assertArrayEquals(artifact("wire"), pair.intent.eventWireUtf8)
        assertEquals(String(artifact("canonical_intent"), Charsets.UTF_8), pair.intent.canonicalIntentText)
        val canonical = JsonParser.parseString(pair.intent.canonicalIntentText).asJsonObject
        assertArrayEquals(artifact("tagged_envelope"), canonical.get("sync_envelope_canonical").asString.toByteArray(Charsets.UTF_8))
        assertEquals("6510c213d62606cf90002a347d51edbe99c7423d1fe82304b4064f3d0bf34e80", pair.intent.intentSha256)
        assertTrue(preparation.verifier().verifies(pair.queue, pair.intent))
        assertFalse(pair.queue.dispatchReserved)
        assertEquals("PENDING", pair.intent.disposition)
    }

    @Test fun defaultProfileRejectsUnsupportedUnicodeInsteadOfUsingJvmNormalization() {
        assertEquals(ActivityWireError.UNSUPPORTED_UNICODE_PROFILE, rejected { ActivityWirePreparation().prepare(input()) })
        val fields = input().fields + mapOf("input_name" to "ASCII", "notes" to "ASCII", "input_code" to "\u0131")
        assertEquals(ActivityWireError.UNSUPPORTED_UNICODE_PROFILE, rejected { preparation.prepare(input(fields)) })
    }

    @Test fun asciiCodesAndDecimalFormSpellingsFreezeToTheSamePermittedWire() {
        val fields = input().fields + mapOf("input_code" to " water pump ", "requested_stage_code" to " nursery stage ",
            "irrigation_source" to " canal east ", "quantity" to "1.00", "duration_hours" to "-0.00", "gps_lat" to "90.00000000")
        assertArrayEquals(artifact("wire"), preparation.prepare(input(fields)).intent.eventWireUtf8)
        val trimmed = input().fields + mapOf("input_code" to "\u001c\t \r")
        val payload = JsonParser.parseString(preparation.prepare(input(trimmed)).queue.payload).asJsonObject
        assertTrue(payload.get("input_code").isJsonNull)
    }

    @Test fun rejectsDecimalSyntaxScaleAndRangeWithoutRoundingOrFloatingPoint() {
        val cases = listOf("quantity" to "1e1", "quantity" to "+1", "quantity" to "01", "quantity" to ".5",
            "quantity" to "1.", "quantity" to "-1", "quantity" to "1.001", "quantity" to "100000000",
            "cost_amount" to "10000000000", "recommended_quantity" to "1000000000", "actual_quantity" to "0.0001",
            "gps_lat" to "90.00000001", "gps_lng" to "-180.00000001", "gps_lat" to "1.000000001")
        for ((field, value) in cases) assertEquals(ActivityWireError.DECIMAL, rejected {
            preparation.prepare(input(input().fields + (field to value)))
        })
    }

    @Test fun rejectsUnknownMembersBadIdsDatesNulAndTextLimits() {
        for (patch in listOf(mapOf("unknown" to "x"), mapOf("cost_currency" to "USD"), mapOf("farmer_id" to "not-a-uuid"),
            mapOf("activity_date" to "2026-02-29"), mapOf("activity_date" to "0000-01-01"), mapOf("input_name" to "\u0000"),
            mapOf("input_code" to "x".repeat(51)), mapOf("input_name" to "x".repeat(201)), mapOf("notes" to "x".repeat(262145)))) {
            rejected { preparation.prepare(input(input().fields + patch)) }
        }
        rejected { preparation.prepare(input(input().fields - "farmer_id")) }
    }

    @Test fun preservesDependenciesAndDefensivelyCopiesPreparedWire() {
        val pair = preparation.prepare(input())
        val bytes = pair.intent.eventWireUtf8
        bytes[0] = 0
        assertArrayEquals(artifact("wire"), pair.intent.eventWireUtf8)
        val reversed = preparation.prepare(input(deps = input().dependencies.reversed()))
        val unique = preparation.prepare(input(deps = input().dependencies.distinct()))
        assertNotEquals(pair.intent.intentSha256, reversed.intent.intentSha256)
        assertNotEquals(pair.intent.intentSha256, unique.intent.intentSha256)
        assertEquals(input().dependencies.joinToString(","), pair.queue.dependencyIds)
    }

    @Test fun verifierRejectsImmutableTamperingButDoesNotReplaceStoreStateGuards() {
        val pair = preparation.prepare(input())
        val verifier = preparation.verifier()
        assertFalse(verifier.verifies(pair.queue.copy(payload = "{}"), pair.intent))
        assertFalse(verifier.verifies(pair.queue.copy(dependencyIds = null), pair.intent))
        assertFalse(verifier.verifies(pair.queue.copy(entityType = "CrOpAcTiViTy"), pair.intent))
        assertFalse(verifier.verifies(pair.queue, pair.intent.copy(intentSha256 = "0".repeat(64))))
        assertFalse(verifier.verifies(pair.queue, pair.intent.copy(canonicalIntentText = "{}")))
        assertFalse(verifier.verifies(pair.queue, pair.intent.copy(userId = "00000000-0000-0000-0000-000000000099")))
        assertFalse(verifier.verifies(pair.queue, pair.intent.copy(farmerId = "00000000-0000-0000-0000-000000000099")))
        fun rejectWire(change: (com.google.gson.JsonObject) -> Unit) {
            val event = JsonParser.parseString(String(artifact("wire"), Charsets.UTF_8)).asJsonObject
            change(event)
            assertFalse(verifier.verifies(pair.queue, pair.intent.copy(eventWireUtf8 = event.toString().toByteArray(Charsets.UTF_8))))
        }
        rejectWire { it.getAsJsonObject("metadata").addProperty("extra", "x") }
        rejectWire { it.getAsJsonObject("payload").remove("dosage_variance_reason") }
        rejectWire { it.getAsJsonObject("payload").add("cost_currency", com.google.gson.JsonNull.INSTANCE) }
        rejectWire { it.getAsJsonObject("payload").addProperty("duration_hours", "-0") }
        rejectWire { it.addProperty("version", 1.0) }
        rejectWire { it.addProperty("actor_id", input().actorId) }
        assertTrue(verifier.verifies(pair.queue.copy(syncStatus = "SYNCING", dispatchReserved = true, dispatchClaimId = "claim", retryCount = 3),
            pair.intent.copy(disposition = "IN_FLIGHT", dispatchClaimId = "claim")))
    }

    @Test fun scalarKeyOrderAndJsonEscapesAreLiteralNotJvmStringOrder() {
        val obj = ActivityJson.Obj(linkedMapOf("\uD800\uDC00" to ActivityJson.Str("supp"), "\uE000" to ActivityJson.Str("bmp")))
        assertEquals("{\"\uE000\":\"bmp\",\"\uD800\uDC00\":\"supp\"}", ActivityWireJson.render(obj, sortKeys = true))
        val text = "\"\\/\b\u000c\n\r\t\u0000\u2028\u2029$emoji"
        assertEquals("\"\\\"\\\\/\\b\\f\\n\\r\\t\\u0000\u2028\u2029$emoji\"", ActivityWireJson.render(ActivityJson.Str(text)))
        assertNotEquals(ActivityWireJson.render(ActivityJson.Str("e\u0301")), ActivityWireJson.render(ActivityJson.Str("\u00e9")))
    }

    @Test fun parserRejectsDuplicateDecodedKeysInvalidUtf8BomSurrogatesAndTrailingData() {
        for (text in listOf("{\"x\":null,\"\\u0078\":null}", "\"\\ud800\"", "\"\\udc00\"", "{} {}", "{\"x\":1.0}", "[1,]")) {
            rejected { ActivityWireJson.parse(text.toByteArray(Charsets.UTF_8)) }
        }
        rejected { ActivityWireJson.parse(byteArrayOf(0xc3.toByte(), 0x28)) }
        rejected { ActivityWireJson.parse(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + "{}".toByteArray()) }
        rejected { ActivityWireJson.render(ActivityJson.Str("\uD800")) }
    }

    @Test fun parserAndProducerEnforceResourceBounds() {
        rejected { ActivityWireJson.parse(ByteArray(ActivityWireJson.BODY_BYTES + 1)) }
        rejected { ActivityWireJson.parse(("[".repeat(34) + "null" + "]".repeat(34)).toByteArray()) }
        rejected { ActivityWireJson.parse(("[" + List(100001) { "null" }.joinToString(",") + "]").toByteArray()) }
        val dependency = input().dependencies.first()
        rejected { preparation.prepare(input(deps = List(60000) { dependency })) }
    }
}
'@
$files['docs/android-activity-wire-preparation-source.md'] = @'
# Activity-only wire preparation: source review checkpoint

No build/test, schema change, database, device, API, scheduler, staging, commit or
push is authorized by this source-generation step. Room v12 remains closed and
unchanged. Activity submission, direct fallback and stage transitions stay blocked.

## Scope and authority

This is a new, unwired activity-only preparation/verifier implementation. It does
not install a production caller or the verifier in AppDatabase quarantine. It does
not change DTOs, Retrofit, queue dispatch, paired storage, migrations or Home.
The sole authority is the accepted activity proposal and backend source commit
ee522f68ce68fa18d88b729accda73160ab24c48. No deployment is implied.

The independent worksheet is retained byte-for-byte at
`app/src/test/resources/activity-wire/android-queued-crop-activity-expectation-v1.json`.
File SHA-256: 862c9f891cce0384c1c4125043ca8038f58f2de5f42a077ff7f356f8c26dd4c9.
Expected artifact SHA-256 values are wire 3e23b0fd8cf419661207a652ecf3379c7b74aa72a2bbd658f3fa1b943313cdd7,
tagged envelope 57a8c3a08edcef3b6978d74b155d57c678db64e9813d692ab5fcd3105e07734b,
and canonical intent 6510c213d62606cf90002a347d51edbe99c7423d1fe82304b4064f3d0bf34e80.
Their byte lengths are 1251, 1773 and 3379 respectively. Test expectations are
decoded from this independently supplied resource, never generated by Kotlin.

## Closed profile

The fixed eight event members and thirty payload members follow the retained
worksheet's exact order. Unknown producer fields reject. Optional fields emit
explicit null, currency is inaccessible as a form override and always emits INR,
version is numeric 1, and metadata is an empty object. Dependencies preserve order
and duplicates. Input identities must be canonical lowercase UUID strings; date
validation is strict Gregorian YYYY-MM-DD with years 1 through 9999.

The caller supplies one already allocated activity/event identity pair; preparation
never generates replacement IDs or mutates an existing result. The data-only input
confers no subject provenance or lease authority. Future UI integration must capture
a live exact lease and proven farmer/cycle/stage context and commit through the
existing guarded store. This implementation performs no write or scheduling.

Decimal form strings are parsed with BigDecimal without float/double or rounding.
Signed zero form input collapses to wire "0"; a negative-zero wire cannot pass
verification against the canonical producer. Exponents, leading plus/zeros and
noncanonical grammar reject. Bounds/scales follow the activity contract. No
numeric payload values are emitted. Decimal form text has an additional local
1024-character resource cap; this is not described as the backend's decoded-string
limit. Empty dependencies use NULL queue dependency
text and an explicit empty wire array; otherwise queue text is the ordered comma
join. createdAt is local queue history, not an extra event member.

JSON uses strict scalar validation, scalar-value key sorting, compact UTF-8 and
the Python-compatible escape rules. The parser is deliberately NOT a generic
number canonicalizer: version token 1 is its only supported JSON number. It rejects
duplicate decoded keys, invalid UTF-8/BOM, unpaired surrogates, trailing input,
excessive depth/nodes/decoded strings/body size and non-profile numeric tokens.
Tags preserve raw decoded Unicode, nulls, arrays and field presence. Only business
free text is passed to the separate NFC capability. Wire is never rebuilt by Gson.

## Explicit Unicode limitation

No general Python/JVM Unicode parity is claimed or approximated. Code normalization
accepts only ASCII, using an explicit Python-compatible ASCII whitespace set and
manual ASCII uppercase/space replacement. Non-ASCII codes reject. Request-stage
raw and normalized code limits are both applied; unsupported inputs fail closed.

The default business-text capability accepts ASCII only. Non-ASCII free text
requires a separately reviewed backend-compatible NFC capability; none is wired
in production. The parity test supplies only two exact literal fixture mappings
plus ASCII identity. It does not call JVM Normalizer, uppercasing or strip, and
does not prove broader NFC behavior. These restrictions are explicit source-slice
boundaries, not an approved multilingual UI policy or permission to enable it.

The verifier recomputes canonical proof from strict frozen wire and explicit
retained owner context and compares wire, payload/dependencies, all context, version,
text and local digest. It ignores mutable claim/status/retry fields deliberately:
the existing store must still authorize the exact lease, state and full snapshots.
It provides no acceptance/settlement/retry authority and accepts no server digest.

## Review and next gate

Review these four authored source/document files, the exact copied worksheet, and
the source-generation script. The pure host test class has ten authored methods;
none has compiled or run. Verify the independent fixture parity, scalar escapes,
normalization boundary, decimal grammar/bounds, frozen identity, proof tampering,
parser limits and no-production-caller condition. Builds and exact-filter host
execution require separate approval after source review. Existing Room, recovery,
device and WorkManager programmes must not be rerun or expanded for this slice.

`PRODUCTION_RECOVERY_LIVE_NOT_APPROVED` remains closed.
'@

$resource = 'app/src/test/resources/activity-wire/android-queued-crop-activity-expectation-v1.json'
$targets = @($files.Keys) + @($resource)
foreach ($relative in $targets) {
    $full = [IO.Path]::GetFullPath((Join-Path $root $relative))
    if (-not $full.StartsWith($root + '\', [StringComparison]::OrdinalIgnoreCase)) { throw 'ACTIVITY_TARGET_OUTSIDE_REPOSITORY' }
    if (Test-Path -LiteralPath $full) { throw "ACTIVITY_TARGET_EXISTS_STOP_$relative" }
}
foreach ($relative in @($files.Keys)) {
    $text = $files[$relative].Replace("`r`n", "`n").TrimEnd() + "`n"
    if ($text.Contains("`r") -or $text -match '(?m)[\t ]+$' -or $text -match '[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]') {
        throw 'ACTIVITY_SOURCE_FORMAT_INVALID'
    }
    $files[$relative] = $text
}
Write-Output 'ACTIVITY_SOURCE_GENERATION_STARTED_NO_BUILD_OR_TEST'
foreach ($relative in @($files.Keys)) {
    $full = Join-Path $root $relative
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($full)) | Out-Null
    $stream = [IO.File]::Open($full, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
    try { $bytes = $utf8.GetBytes($files[$relative]); $stream.Write($bytes, 0, $bytes.Length) }
    finally { $stream.Dispose() }
}
$full = Join-Path $root $resource
[IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($full)) | Out-Null
$stream = [IO.File]::Open($full, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
try { $stream.Write($fixtureBytes, 0, $fixtureBytes.Length) } finally { $stream.Dispose() }
foreach ($relative in $targets) {
    $full = Join-Path $root $relative
    Write-Output "$relative sha256=$((Get-FileHash -LiteralPath $full -Algorithm SHA256).Hash)"
}
Write-Output 'ACTIVITY_SOURCE_ONLY_FILES_CREATED=5 builds=0 tests=0 database_opens=0 git_mutations=0'
Write-Output 'Do not rerun this generator on existing targets. Source review precedes execution approval.'
