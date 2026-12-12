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
