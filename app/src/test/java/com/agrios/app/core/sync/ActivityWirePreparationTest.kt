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
