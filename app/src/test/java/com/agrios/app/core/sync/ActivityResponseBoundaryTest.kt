package com.agrios.app.core.sync

import com.agrios.app.data.repository.ActivityPair
import com.agrios.app.data.repository.QueuedActivityStore
import com.google.gson.JsonParser
import java.util.Base64
import org.junit.Test

class ActivityResponseBoundaryTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun pair(n: Int = 1) = ActivityWirePreparation().prepare(ActivityPreparationInput(
        id(10), id(11), id(100 + n), id(200 + n), mapOf("activity_type" to "OTHER",
            "activity_date" to "2026-11-17", "farmer_id" to id(12), "crop_cycle_id" to id(13)), emptyList(), 1))
    private fun detail(p: ActivityPair, outcome: String = "COMMITTED") = p.intent.let {
        """{"event_id":"${it.eventId}","entity_type":"crop_activity","entity_id":"${it.activityId}","activity_id":"${it.activityId}","outcome":"$outcome","intent_version":"crop_activity_intent.v1","intent_sha256":"${it.intentSha256}"}"""
    }
    private fun response(p: ActivityPair = pair(), outcome: String = "COMMITTED") =
        """{"accepted":["${p.queue.eventId}"],"accepted_details":[${detail(p, outcome)}],"failed":[],"conflicts":[],"total_processed":1}"""
    private fun decode(s: String, rows: List<ActivityPair> = listOf(pair())) = ActivityResponseBoundary.decode(s.toByteArray(), rows)
    private fun rejects(bytes: ByteArray, rows: List<ActivityPair> = listOf(pair())) {
        var rejected = false
        try { ActivityResponseBoundary.decode(bytes, rows) } catch (_: ActivityResponseRejected) { rejected = true }
        check(rejected) { "EXPECTED_RESPONSE_REJECTION" }
    }
    private fun reject(s: String, rows: List<ActivityPair> = listOf(pair())) = rejects(s.toByteArray(), rows)

    @Test fun committedAndReplayRequireAllSevenExactFields() {
        for (outcome in listOf("COMMITTED", "EXACT_REPLAY")) check(decode(response(outcome = outcome)).accepted.single().outcome == outcome)
        val d = detail(pair())
        val fields = (ActivityWireJson.parse(d.toByteArray()) as ActivityJson.Obj).members
        for (key in fields.keys) {
            val removed = ActivityWireJson.render(ActivityJson.Obj(fields - key))
            val nil = ActivityWireJson.render(ActivityJson.Obj(fields + (key to ActivityJson.Nil)))
            val wrongType = ActivityWireJson.render(ActivityJson.Obj(fields + (key to ActivityJson.One)))
            for (changed in listOf(removed, nil, wrongType)) reject(response().replace(d, changed))
        }
        for ((key, wrong) in mapOf("event_id" to id(999), "entity_type" to "CropActivity", "entity_id" to id(999),
            "activity_id" to id(999), "outcome" to "OK", "intent_version" to "crop_activity_intent.v2", "intent_sha256" to "0".repeat(64))) {
            reject(response().replace("\"$key\":\"${(fields.getValue(key) as ActivityJson.Str).value}\"", "\"$key\":\"$wrong\""))
        }
    }
    @Test fun pinnedWorksheetDigestAndWireRemainIndependentResponseExpectations() {
        val root = javaClass.getResourceAsStream("/activity-wire/android-queued-crop-activity-expectation-v1.json")!!.use {
            JsonParser.parseString(it.readBytes().toString(Charsets.UTF_8)).asJsonObject
        }
        val artifacts = root.getAsJsonObject("artifacts")
        val wire = Base64.getDecoder().decode(artifacts.getAsJsonObject("wire").get("base64").asString)
        val canonical = Base64.getDecoder().decode(artifacts.getAsJsonObject("canonical_intent").get("base64").asString)
        val event = ActivityWireJson.parse(wire) as ActivityJson.Obj
        val payload = event.members.getValue("payload")
        val base = pair()
        val p = ActivityPair(base.queue.copy(eventId = id(15), entityId = id(14), activityIntentId = id(14),
            payload = ActivityWireJson.render(payload), dependencyIds = listOf(id(16), id(16), id(17)).joinToString(",")),
            base.intent.copy(activityId = id(14), eventId = id(15), requestedStageId = id(18), requestedStageCode = "NURSERY_STAGE",
                eventWireUtf8 = wire, canonicalIntentText = canonical.toString(Charsets.UTF_8),
                intentSha256 = "6510c213d62606cf90002a347d51edbe99c7423d1fe82304b4064f3d0bf34e80"))
        check(wire.size == 1251 && ActivityWirePreparation.sha256(wire) == "3e23b0fd8cf419661207a652ecf3379c7b74aa72a2bbd658f3fa1b943313cdd7")
        check(canonical.size == 3379 && ActivityWirePreparation.sha256(canonical) == p.intent.intentSha256)
        val response = """{"accepted":["00000000-0000-0000-0000-000000000015"],"conflicts":[],"failed":[],"accepted_details":[{"event_id":"00000000-0000-0000-0000-000000000015","entity_type":"crop_activity","entity_id":"00000000-0000-0000-0000-000000000014","activity_id":"00000000-0000-0000-0000-000000000014","outcome":"COMMITTED","intent_version":"crop_activity_intent.v1","intent_sha256":"6510c213d62606cf90002a347d51edbe99c7423d1fe82304b4064f3d0bf34e80"}],"total_processed":1}"""
        check(decode(response, listOf(p)).accepted.single().digest == p.intent.intentSha256)
        check(ActivityBatchDispatch.frozenBatch(listOf(p)).contentEquals("{\"events\":[".toByteArray() + wire + "]}".toByteArray()))
    }
    @Test fun topLevelPresenceTypesCountAndLegacyAcceptanceFailClosed() {
        val valid = response()
        val root = (ActivityWireJson.parse(valid.toByteArray()) as ActivityJson.Obj).members
        for (key in root.keys) {
            reject(ActivityWireJson.render(ActivityJson.Obj(root - key)))
            reject(ActivityWireJson.render(ActivityJson.Obj(root + (key to ActivityJson.Nil))))
        }
        for (count in listOf("0", "2", "-1", "1.0", "1e0", "01", "true", "\"1\"", "2147483648"))
            reject(valid.replace("\"total_processed\":1", "\"total_processed\":$count"))
        reject(valid.dropLast(1) + ",\"extra\":null}")
        reject(valid.replace("\"accepted_details\":[${detail(pair())}]", "\"accepted_details\":[]"))
    }
    @Test fun failureAndConflictDefaultsAreAcceptedWithoutTrustingMessages() {
        val id = pair().queue.eventId
        for (optional in listOf("", ",\"detail_code\":null", ",\"detail_code\":\"PERSONA_SCOPE_DENIED\"")) {
            val r = """{"accepted":[],"accepted_details":[],"failed":[{"event_id":"$id","error_code":"FUTURE_CODE","message":"untrusted"$optional}],"conflicts":[],"total_processed":1}"""
            check(decode(r).held[id] == QueuedActivityStore.HeldOutcome.REJECTED_HELD)
        }
        for (optional in listOf("", ",\"resolution_strategy\":null", ",\"resolution_strategy\":\"X\",\"detail\":\"\"")) {
            val r = """{"accepted":[],"accepted_details":[],"failed":[],"conflicts":[{"event_id":"$id","conflict_type":"EXAMPLE"$optional}],"total_processed":1}"""
            check(decode(r).held[id] == QueuedActivityStore.HeldOutcome.CONFLICT_HELD)
            reject(r.replace("\"conflict_type\":\"EXAMPLE\"", "\"conflict_type\":\"EXAMPLE\",\"detail\":null"))
        }
    }
    @Test fun duplicatesForeignAndContradictoryOutcomesInvalidateWholeBatch() {
        val p = pair(); val d = detail(p); val valid = response(p)
        reject(valid.replace("[$d]", "[$d,$d]"))
        reject(valid.replace("\"accepted\":[\"${p.queue.eventId}\"]", "\"accepted\":[\"${p.queue.eventId}\",\"${p.queue.eventId}\"]"))
        reject(valid.replace("\"failed\":[]", """"failed":[{"event_id":"${p.queue.eventId}","error_code":"X","message":""}]"""))
        reject(valid.replace(p.queue.eventId, id(999)))
        reject(valid.replace("\"total_processed\":1", "\"total_processed\":1,\"total_\\u0070rocessed\":1"))
        reject(valid.replace("\"outcome\":\"COMMITTED\"", "\"outcome\":\"COMMITTED\",\"extra\":null"))
        reject(valid, listOf(p, p))
    }
    @Test fun nestedFailureAndConflictShapesRejectMissingWrongAndDuplicateMembers() {
        val event = pair().queue.eventId
        val failure = """{"event_id":"$event","error_code":"X","message":""}"""
        val conflict = """{"event_id":"$event","conflict_type":"X"}"""
        fun wrap(f: String, c: String) = """{"accepted":[],"accepted_details":[],"failed":[$f],"conflicts":[$c],"total_processed":1}"""
        for ((raw, isFailure) in listOf(failure to true, conflict to false)) {
            val fields = (ActivityWireJson.parse(raw.toByteArray()) as ActivityJson.Obj).members
            for (key in fields.keys) {
                for (changed in listOf(fields - key, fields + (key to ActivityJson.Nil), fields + (key to ActivityJson.One))) {
                    val d = ActivityWireJson.render(ActivityJson.Obj(changed))
                    reject(if (isFailure) wrap(d, "") else wrap("", d))
                }
            }
            reject(if (isFailure) wrap("$raw,$raw", "") else wrap("", "$raw,$raw"))
            val foreign = raw.replace(event, id(999))
            reject(if (isFailure) wrap(foreign, "") else wrap("", foreign))
            val extra = raw.dropLast(1) + ",\"extra\":null}"
            reject(if (isFailure) wrap(extra, "") else wrap("", extra))
        }
        reject(wrap(failure, conflict))
        reject(wrap(failure.dropLast(1) + ",\"detail_code\":1}", ""))
        reject(wrap("", conflict.dropLast(1) + ",\"resolution_strategy\":1}"))
    }
    @Test fun reorderingAndOmissionsAreDistinctFromInvalidResponse() {
        val a = pair(); val b = pair(2); val c = pair(3)
        val r = """{"accepted":["${b.queue.eventId}","${a.queue.eventId}"],"accepted_details":[${detail(a)},${detail(b)}],"failed":[],"conflicts":[],"total_processed":3}"""
        val result = decode(r, listOf(a, b, c))
        check(result.accepted.map { it.eventId }.toSet() == setOf(a.queue.eventId, b.queue.eventId))
        check(result.held == mapOf(c.queue.eventId to QueuedActivityStore.HeldOutcome.UNCERTAIN_HELD))
        reject(r.replace("\"total_processed\":3", "\"total_processed\":2"), listOf(a, b, c))
    }
    private fun resourceFailure(expected: ActivityResponseFailure, body: () -> Unit) {
        var actual: ActivityResponseFailure? = null
        try { body() } catch (failure: ActivityResponseRejected) { actual = failure.category }
        check(actual == expected) { "EXPECTED_EXACT_RESPONSE_LIMIT" }
    }
    @Test fun strictEncodingRejectsMalformedUtf8BomSurrogatesAndTrailingInput() {
        rejects(byteArrayOf(0xc3.toByte(), 0x28))
        reject("\ufeff" + response()); reject(response() + "{}")
        reject(response().replace("COMMITTED", "\\ud800"))
    }
    @Test fun validResponseBodyAndDecodedFailureMessagesExerciseExactByteLimits() {
        fun failed(message: String): String {
            val escaped = ActivityWireJson.render(ActivityJson.Str(message))
            return """{"accepted":[],"accepted_details":[],"failed":[{"event_id":"${pair().queue.eventId}","error_code":"X","message":$escaped}],"conflicts":[],"total_processed":1}"""
        }
        val valid = failed("")
        val padded = valid + " ".repeat(2 * 1024 * 1024 - valid.toByteArray().size)
        check(padded.toByteArray().size == 2 * 1024 * 1024)
        check(decode(padded).held.values.single() == QueuedActivityStore.HeldOutcome.REJECTED_HELD)
        resourceFailure(ActivityResponseFailure.BODY_LIMIT) { decode(padded + " ") }
        for (atLimit in listOf("a".repeat(262144), "\uD83D\uDE00".repeat(65536), "\u00e9".repeat(131072))) {
            check(atLimit.toByteArray(Charsets.UTF_8).size == 262144)
            val accepted = failed(atLimit)
            check(accepted.toByteArray().size < 2 * 1024 * 1024)
            check(decode(accepted).held.values.single() == QueuedActivityStore.HeldOutcome.REJECTED_HELD)
            resourceFailure(ActivityResponseFailure.STRING_LIMIT) { decode(failed(atLimit + "a")) }
        }
    }
    @Test fun readerStructuralLimitsAreObservableIndependentlyOfResponseShape() {
        // 31 enclosing arrays + null leaf = depth 32. These use the same reader, not the schema gate.
        ActivityResponseBoundary.inspectJson(("[".repeat(31) + "null" + "]".repeat(31)).toByteArray())
        resourceFailure(ActivityResponseFailure.DEPTH_LIMIT) {
            ActivityResponseBoundary.inspectJson(("[".repeat(32) + "null" + "]".repeat(32)).toByteArray())
        }
        // Outer array + object + 49,999 names + 49,999 null values = exactly 100,000 nodes.
        val members = (0 until 49999).joinToString(",") { "\"k$it\":null" }
        val atLimit = "[{$members}]"
        check(atLimit.toByteArray().size < 2 * 1024 * 1024)
        ActivityResponseBoundary.inspectJson(atLimit.toByteArray())
        resourceFailure(ActivityResponseFailure.NODE_LIMIT) {
            ActivityResponseBoundary.inspectJson("[{$members},null]".toByteArray())
        }
    }
    @Test fun exactFrozenBatchBytesAndDuplicatePreflight() {
        val a = pair(); val b = pair(2)
        val expected = "{\"events\":[".toByteArray() + a.intent.eventWireUtf8 + byteArrayOf(','.code.toByte()) + b.intent.eventWireUtf8 + "]}".toByteArray()
        check(ActivityBatchDispatch.frozenBatch(listOf(a, b)).contentEquals(expected))
        var rejected = false
        try { ActivityBatchDispatch.frozenBatch(listOf(a, a)) } catch (_: IllegalStateException) { rejected = true }
        check(rejected)
        val large = ByteArray(1024 * 1024 + 1)
        rejected = false
        try { ActivityBatchDispatch.frozenBatch(listOf(ActivityPair(a.queue, a.intent.copy(eventWireUtf8 = large)),
            ActivityPair(b.queue, b.intent.copy(eventWireUtf8 = large)))) } catch (_: IllegalStateException) { rejected = true }
        check(rejected)
    }
}
