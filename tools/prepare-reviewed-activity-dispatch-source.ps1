# Source authoring only. Operator runs this once, then requests independent source review.
& {
    $ErrorActionPreference = 'Stop'
    Set-Location (Split-Path -Parent $PSScriptRoot)
    $utf8 = New-Object System.Text.UTF8Encoding($false, $true)
    $pins = [ordered]@{
        'docs/android-activity-dispatch-settlement-proposal.md' = '1B4C04E8566B462E77151F2AFE149B72BB1D14F96EC867EF300E956598579308'
        'app/src/main/java/com/agrios/app/core/sync/QueueSingleFlight.kt' = 'A229A07C6139F4274D6A826CDF2A356F908844CF4B6867C7D1640B5009CEC177'
        'app/src/main/java/com/agrios/app/data/local/dao/QueuedActivityIntentDao.kt' = '060EDB9C93A413D0321ABB9A912022BB8BB087703A994883E0BA7C23E9580D49'
        'app/src/main/java/com/agrios/app/data/repository/QueuedActivityStore.kt' = 'E487BE401EA8A1A6C4C17137328C927A337CFD3A79199421CEC48706677EB9C6'
        'app/src/main/java/com/agrios/app/data/repository/QuarantineQueuedActivities.kt' = '86EEECC2BCF5AE3F5F5D8BA2FF15D41A081ED3BC0781B02046595F04485E1D5E'
        'app/src/main/java/com/agrios/app/core/sync/ActivityWireJson.kt' = '57C7FA6A635DA9822066E9B6C00D75BCECE9E6463CA032BB8C4FE1E22AC12F84'
    }
    $old = @{}
    foreach ($p in $pins.Keys) {
        if ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -cne $pins[$p]) {
            throw 'DISPATCH_SOURCE_PIN_MISMATCH'
        }
        $old[$p] = [IO.File]::ReadAllText((Join-Path (Get-Location) $p), $utf8).Replace("`r`n", "`n")
    }
    function Replace-One([string]$text, [string]$needle, [string]$value) {
        $needle = $needle.Replace("`r`n", "`n")
        $value = $value.Replace("`r`n", "`n")
        $i = $text.IndexOf($needle, [StringComparison]::Ordinal)
        if ($i -lt 0 -or $text.LastIndexOf($needle, [StringComparison]::Ordinal) -ne $i) {
            throw 'DISPATCH_SOURCE_ANCHOR_MISMATCH'
        }
        return $text.Substring(0, $i) + $value + $text.Substring($i + $needle.Length)
    }
    $out = [ordered]@{}
    $p = 'app/src/main/java/com/agrios/app/core/sync/QueueSingleFlight.kt'
    $out[$p] = Replace-One $old[$p] '    companion object { val applicationQueue = QueueSingleFlight() }' @'
    /** Activity-only lock. Deliberately neither reads nor writes generic recovery bookkeeping. */
    internal suspend fun <T> lockedActivity(block: suspend () -> T): T = mutex.withLock { block() }

    companion object { val applicationQueue = QueueSingleFlight() }
'@
    $p = 'app/src/main/java/com/agrios/app/data/local/dao/QueuedActivityIntentDao.kt'
    $out[$p] = Replace-One $old[$p] '    @Query("SELECT changes()")' @'
    // Original-owner admission happens in SQL, before a retained record is materialized.
    @Query("""SELECT * FROM queued_activity_intents WHERE tenant_id=:tenant AND user_id=:user
        AND (activity_id=:activity OR event_id=:event) ORDER BY event_id""")
    suspend fun capturedIntents(tenant: String, user: String, activity: String, event: String): List<QueuedActivityIntentEntity>

    @Query("""SELECT * FROM sync_queue WHERE origin_tenant_id=:tenant AND origin_user_id=:user
        AND (event_id=:event OR activity_intent_id=:activity) ORDER BY event_id""")
    suspend fun capturedQueues(tenant: String, user: String, activity: String, event: String): List<SyncQueueEntity>

    @Query("SELECT * FROM queued_activity_intents WHERE tenant_id=:tenant AND user_id=:user ORDER BY event_id")
    suspend fun ownerIntents(tenant: String, user: String): List<QueuedActivityIntentEntity>

    @Query("""SELECT * FROM sync_queue WHERE origin_tenant_id=:tenant AND origin_user_id=:user AND
        (activity_intent_id IS NOT NULL OR lower(trim(entity_type)) IN ('crop_activity','cropactivity')
        OR EXISTS (SELECT 1 FROM queued_activity_intents i WHERE i.event_id=sync_queue.event_id)) ORDER BY event_id""")
    suspend fun ownerQueues(tenant: String, user: String): List<SyncQueueEntity>

    @Query("SELECT changes()")
'@
    $p = 'app/src/main/java/com/agrios/app/data/repository/QueuedActivityStore.kt'
    $s = Replace-One $old[$p] '    private suspend fun unchanged(pair: ActivityPair) {' '    private suspend fun unchanged(pair: ActivityPair, ownerOnly: Boolean = false) {'
    $s = Replace-One $s @'
        val intents = dao.collisions(i.activityId, i.eventId)
        val queues = dao.queueCollisions(i.activityId, i.eventId)
        requireStorage(intents.size == 1 && intents.single().sameSnapshot(i) && queues == listOf(pair.queue))
'@ @'
        val intents = if (ownerOnly) dao.capturedIntents(i.tenantId, i.userId, i.activityId, i.eventId)
            else dao.collisions(i.activityId, i.eventId)
        val queues = if (ownerOnly) dao.capturedQueues(i.tenantId, i.userId, i.activityId, i.eventId)
            else dao.queueCollisions(i.activityId, i.eventId)
        requireStorage(intents.size == 1 && intents.single().sameSnapshot(i) && queues == listOf(pair.queue))
'@
    $s = Replace-One $s '        val intents = dao.scanIntents().associateBy { it.eventId }' @'
        val tenant = origin.selected.state.tenantId ?: throw ActivityStorageRejected()
        val user = origin.selected.state.userId ?: throw ActivityStorageRejected()
        val intents = dao.ownerIntents(tenant, user).associateBy { it.eventId }
'@
    $s = Replace-One $s '        dao.scanActivityQueue().mapNotNull { q ->' '        dao.ownerQueues(tenant, user).mapNotNull { q ->'
    $s = Replace-One $s '    suspend fun reserve(origin: QueueDispatchLease, rows: List<ActivityPair>, claim: String, now: Long): List<ActivityPair> {' @'
    suspend fun reserve(origin: QueueDispatchLease, rows: List<ActivityPair>, claim: String, now: Long,
        beforeCommit: suspend () -> Unit = {}): List<ActivityPair> {
'@
    $s = Replace-One $s @'
            batch.map { ActivityPair(it.queue.copy(syncStatus = "SYNCING", dispatchReserved = true, dispatchClaimId = claim),
                it.intent.copy(disposition = "IN_FLIGHT", dispatchClaimId = claim)) }
'@ @'
            val reserved = batch.map { ActivityPair(it.queue.copy(syncStatus = "SYNCING", dispatchReserved = true, dispatchClaimId = claim),
                it.intent.copy(disposition = "IN_FLIGHT", dispatchClaimId = claim)) }
            beforeCommit()
            reserved
'@
    $s = Replace-One $s @'
    suspend fun settle(origin: QueueDispatchLease, rows: List<ActivityPair>, receipts: List<Acceptance>,
        heldOutcomes: Map<String, HeldOutcome>) {
'@ @'
    suspend fun settle(origin: QueueDispatchLease, rows: List<ActivityPair>, receipts: List<Acceptance>,
        heldOutcomes: Map<String, HeldOutcome>) = settleInternal(origin, rows, receipts, heldOutcomes, true)

    /** Dispatcher owns all failure maintenance; this seam NEVER calls legacy broad quarantine. */
    internal suspend fun settleDispatch(origin: QueueDispatchLease, rows: List<ActivityPair>, receipts: List<Acceptance>,
        heldOutcomes: Map<String, HeldOutcome>, beforeCommit: suspend () -> Unit = {}) =
        settleInternal(origin, rows, receipts, heldOutcomes, false, beforeCommit)

    internal suspend fun admitsDispatch(origin: QueueDispatchLease): Boolean =
        origin.coordinator === db.sessionExpiry && db.sessionExpiry.isCurrentLease(origin.selected)

    /** Authorization is the original captured attempt, never the replacement login. */
    internal suspend fun protectDispatch(rows: List<ActivityPair>) = db.withTransaction {
        QuarantineQueuedActivities.captured(db.queuedActivityIntentDao(), proof, rows)
    }

    private suspend fun settleInternal(origin: QueueDispatchLease, rows: List<ActivityPair>, receipts: List<Acceptance>,
        heldOutcomes: Map<String, HeldOutcome>, legacyMaintenance: Boolean, beforeCommit: suspend () -> Unit = {}) {
'@
    $s = Replace-One $s @'
                    unchanged(pair)
                }
                val dao = db.queuedActivityIntentDao()
'@ @'
                    unchanged(pair, ownerOnly = !legacyMaintenance)
                }
                val dao = db.queuedActivityIntentDao()
'@
    $s = Replace-One $s @'
                Unit
            }
        } catch (failure: Exception) {
'@ @'
                beforeCommit()
                Unit
            }
        } catch (failure: Exception) {
'@
    $s = Replace-One $s '            if (failure is CancellationException) throw failure' '            if (!legacyMaintenance || failure is CancellationException) throw failure'
    $out[$p] = $s
    $p = 'app/src/main/java/com/agrios/app/data/repository/QuarantineQueuedActivities.kt'
    $out[$p] = Replace-One $old[$p] '    private suspend fun quarantine(' @'
    /** Original-owner targeted maintenance. Caller owns a Room transaction and queue lock. */
    suspend fun captured(dao: QueuedActivityIntentDao, proof: ActivityProofVerifier, rows: List<ActivityPair>) {
        check(rows.isNotEmpty() && rows.map { it.queue.eventId }.toSet().size == rows.size) { "ACTIVITY_CAPTURE_INVALID" }
        for (attempt in rows) {
            val a = attempt.intent
            val original = attempt.queue
            check(original.dispatchReserved && original.syncStatus == "SYNCING" &&
                a.disposition == "IN_FLIGHT" && !a.dispatchClaimId.isNullOrBlank() &&
                original.dispatchClaimId == a.dispatchClaimId && original.eventId == a.eventId &&
                original.activityIntentId == a.activityId && original.originTenantId == a.tenantId &&
                original.originUserId == a.userId) { "ACTIVITY_CAPTURE_INVALID" }
            // OR lookups discover private collisions; sharing one identifier is NOT write authority.
            // Intent writes require BOTH captured immutable identities. Queue writes require the
            // original primary event plus original entity identity; its linkage itself may be damaged.
            // Partial matches (including independently valid same-owner terminal pairs) stay untouched.
            val intents = dao.capturedIntents(a.tenantId, a.userId, a.activityId, a.eventId)
                .filter { it.activityId == a.activityId && it.eventId == a.eventId }
            val queues = dao.capturedQueues(a.tenantId, a.userId, a.activityId, a.eventId)
                .filter { it.eventId == original.eventId && it.entityId == original.entityId }
            val i = intents.singleOrNull()
            val q = queues.singleOrNull()
            val immutable = i != null && q != null &&
                i.copy(disposition = a.disposition, diagnosticCode = a.diagnosticCode,
                    acceptedOutcome = a.acceptedOutcome).sameSnapshot(a) &&
                q.copy(syncStatus = original.syncStatus, lastError = original.lastError) == original &&
                proof.verifies(q, i)
            val terminal = immutable && i != null && q != null && when (i.disposition) {
                "SYNCED" -> q.syncStatus == "SYNCED" && i.diagnosticCode == null && q.lastError == null &&
                    i.acceptedOutcome in setOf("COMMITTED", "EXACT_REPLAY")
                "UNCERTAIN_HELD", "REJECTED_HELD", "CONFLICT_HELD" -> {
                    val status = when (i.disposition) { "REJECTED_HELD" -> "FAILED"; "CONFLICT_HELD" -> "CONFLICTED"; else -> "SYNCING" }
                    q.syncStatus == status && i.diagnosticCode == "ACTIVITY_${i.disposition}" &&
                        q.lastError == i.diagnosticCode && i.acceptedOutcome == null
                }
                else -> false
            }
            if (terminal) continue // Includes commit-success/caller-cancel races.
            val exact = i?.sameSnapshot(a) == true && q == original && proof.verifies(original, a)
            val next = if (exact) "UNCERTAIN_HELD" else "INTEGRITY_HELD"
            val code = "ACTIVITY_$next"
            for (retained in intents) {
                check(retained.activityId == a.activityId && retained.eventId == a.eventId &&
                    retained.tenantId == a.tenantId && retained.userId == a.userId) { "ACTIVITY_CAPTURE_INELIGIBLE" }
                // An existing protective integrity hold is not downgraded or asserted as proof.
                if (retained.disposition == "INTEGRITY_HELD" && retained.diagnosticCode == "ACTIVITY_INTEGRITY_HELD") continue
                check(dao.capturedIntents(a.tenantId, a.userId, a.activityId, a.eventId)
                    .singleOrNull { it.activityId == retained.activityId }?.sameSnapshot(retained) == true) { "ACTIVITY_CAPTURE_CHANGED" }
                check(dao.holdIntent(retained.activityId, retained.eventId, retained.tenantId, retained.userId,
                    retained.disposition, retained.dispatchClaimId, next, code) == 1) { "ACTIVITY_CAPTURE_CHANGED" }
            }
            for (retained in queues) {
                check(retained.eventId == original.eventId && retained.entityId == original.entityId &&
                    retained.originTenantId == a.tenantId && retained.originUserId == a.userId) { "ACTIVITY_CAPTURE_INELIGIBLE" }
                val queueCode = if (intents.any { it.disposition == "INTEGRITY_HELD" }) "ACTIVITY_INTEGRITY_HELD" else code
                if (retained.dispatchReserved && retained.lastError == queueCode) continue
                check(dao.capturedQueues(a.tenantId, a.userId, a.activityId, a.eventId)
                    .singleOrNull { it.eventId == retained.eventId } == retained) { "ACTIVITY_CAPTURE_CHANGED" }
                check(dao.holdQueue(retained.eventId, retained.activityIntentId, retained.originTenantId,
                    retained.originUserId, retained.syncStatus, retained.dispatchClaimId,
                    retained.dispatchReserved, true, queueCode) == 1) { "ACTIVITY_CAPTURE_CHANGED" }
            }
        }
    }

    private suspend fun quarantine(
'@

    $out['app/src/main/java/com/agrios/app/core/sync/ActivityResponseBoundary.kt'] = @'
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
'@

    $out['app/src/main/java/com/agrios/app/core/sync/ActivityBatchDispatch.kt'] = @'
package com.agrios.app.core.sync

import com.agrios.app.data.repository.ActivityPair
import com.agrios.app.data.repository.QueuedActivityStore
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Injected fake-only boundary. No Retrofit adapter, scheduler or production caller is installed. */
internal fun interface ActivityBatchTransport {
    suspend fun send(frozenBatch: ByteArray, origin: QueueDispatchLease): ActivityBatchReply
}
internal class ActivityBatchReply(val status: Int, body: ByteArray) {
    private val retained = body.copyOf()
    fun bytes() = retained.copyOf()
    override fun toString() = "ActivityBatchReply(REDACTED)"
}
internal enum class ActivityDispatchPhase { BEFORE_RESERVATION, RESERVING, RESERVED, BEFORE_TRANSPORT, RESPONSE, BEFORE_SETTLEMENT, SETTLING, SETTLED }
internal enum class ActivityDispatchCode { STALE, EMPTY, VERIFIED, HELD }
internal enum class ActivityDispatchFailure { ADMISSION, PREPARATION, RESERVATION, TRANSPORT, RESPONSE, SETTLEMENT }
internal class ActivityDispatchResult(val code: ActivityDispatchCode, val accepted: Int = 0, val held: Int = 0) {
    override fun toString() = "ActivityDispatchResult(code=$code, accepted=$accepted, held=$held)"
}
internal class ActivityDispatchRejected(val category: ActivityDispatchFailure) : IllegalStateException("ACTIVITY_DISPATCH_${category.name}")

/** One batch, shared queue mutex, original lease; no retries and no follow-up drain. */
internal class ActivityBatchDispatch(
    private val store: QueuedActivityStore,
    private val transport: ActivityBatchTransport,
    private val lock: QueueSingleFlight = QueueSingleFlight.applicationQueue,
    private val clock: () -> Long = System::currentTimeMillis,
    private val claim: () -> String = { UUID.randomUUID().toString() },
    private val phase: suspend (ActivityDispatchPhase) -> Unit = {},
) {
    suspend fun dispatch(origin: QueueDispatchLease): ActivityDispatchResult = lock.lockedActivity {
        currentCoroutineContext().ensureActive()
        var captured: List<ActivityPair>? = null
        var category = ActivityDispatchFailure.ADMISSION
        try {
            if (!store.admitsDispatch(origin)) return@lockedActivity ActivityDispatchResult(ActivityDispatchCode.STALE)
            category = ActivityDispatchFailure.PREPARATION
            val selected = store.select(origin, clock(), 20)
            if (selected.isEmpty()) return@lockedActivity ActivityDispatchResult(ActivityDispatchCode.EMPTY)
            val body = frozenBatch(selected) // Includes duplicate-ID and aggregate ingress preflight before any reservation.
            phase(ActivityDispatchPhase.BEFORE_RESERVATION)
            currentCoroutineContext().ensureActive()
            category = ActivityDispatchFailure.RESERVATION
            withContext(NonCancellable) {
                // Assignment occurs before leaving this context: cancellation cannot lose a committed attempt.
                captured = store.reserve(origin, selected, claim(), clock()) { phase(ActivityDispatchPhase.RESERVING) }
                phase(ActivityDispatchPhase.RESERVED)
            }
            currentCoroutineContext().ensureActive()
            check(store.admitsDispatch(origin)) { "ACTIVITY_DISPATCH_STALE" }
            phase(ActivityDispatchPhase.BEFORE_TRANSPORT)
            currentCoroutineContext().ensureActive()
            check(store.admitsDispatch(origin)) { "ACTIVITY_DISPATCH_STALE" }
            category = ActivityDispatchFailure.TRANSPORT
            val reply = transport.send(body.copyOf(), origin)
            category = ActivityDispatchFailure.RESPONSE
            phase(ActivityDispatchPhase.RESPONSE)
            currentCoroutineContext().ensureActive()
            check(reply.status == 200) { "ACTIVITY_DISPATCH_HTTP" }
            val attempt = checkNotNull(captured)
            val outcomes = ActivityResponseBoundary.decode(reply.bytes(), attempt)
            phase(ActivityDispatchPhase.BEFORE_SETTLEMENT)
            currentCoroutineContext().ensureActive()
            category = ActivityDispatchFailure.SETTLEMENT
            store.settleDispatch(origin, attempt, outcomes.accepted, outcomes.held) { phase(ActivityDispatchPhase.SETTLING) }
            phase(ActivityDispatchPhase.SETTLED)
            currentCoroutineContext().ensureActive()
            ActivityDispatchResult(if (outcomes.held.isEmpty()) ActivityDispatchCode.VERIFIED else ActivityDispatchCode.HELD,
                outcomes.accepted.size, outcomes.held.size)
        } catch (failure: Exception) {
            val primary = if (failure is CancellationException) failure else ActivityDispatchRejected(category)
            captured?.let { attempt ->
                try { withContext(NonCancellable) { store.protectDispatch(attempt) } }
                catch (_: Exception) { primary.addSuppressed(IllegalStateException("ACTIVITY_CAPTURE_HOLD_FAILED")) }
            }
            throw primary
        }
    }
    internal companion object {
        fun frozenBatch(rows: List<ActivityPair>): ByteArray {
            check(rows.size in 1..20 && rows.map { it.queue.eventId }.toSet().size == rows.size) { "ACTIVITY_BATCH_INVALID" }
            val wires = rows.map { it.intent.eventWireUtf8 }
            val total = wires.sumOf { it.size.toLong() } + rows.size - 1 + 13
            check(total <= ActivityWireJson.BODY_BYTES) { "ACTIVITY_BATCH_LIMIT" }
            val out = ByteArrayOutputStream(total.toInt())
            out.write("{\"events\":[".toByteArray(Charsets.US_ASCII))
            wires.forEachIndexed { index, bytes -> if (index != 0) out.write(','.code); out.write(bytes) }
            out.write("]}".toByteArray(Charsets.US_ASCII))
            val body = out.toByteArray()
            // Structural validation only; never render or replace the retained bytes.
            val parsed = ActivityWireJson.parse(body) as? ActivityJson.Obj ?: error("ACTIVITY_BATCH_INVALID")
            check(parsed.members.keys == setOf("events") &&
                (parsed.members["events"] as? ActivityJson.Seq)?.values?.size == rows.size) { "ACTIVITY_BATCH_INVALID" }
            return body
        }
    }
}
'@

    $out['app/src/test/java/com/agrios/app/core/sync/ActivityResponseBoundaryTest.kt'] = @'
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
'@

    # Room regression source is embedded below. No execution is performed by this generator.
    $out['app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityBatchDispatchRoomHostTest.kt'] = @'
package com.agrios.app.core.sync

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.repository.ActivityPair
import com.agrios.app.data.repository.QueuedActivityStore
import com.agrios.app.data.repository.sameSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class ActivityBatchDispatchRoomHostTest {
    private val queueQueries = AtomicInteger()
    private val sqlObserved = ConcurrentLinkedQueue<String>()
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private val prep = ActivityWirePreparation()
    private var claimSequence = 900
    private lateinit var originalClaim: String
    private fun dispatcher(store: QueuedActivityStore, transport: ActivityBatchTransport,
        lock: QueueSingleFlight = QueueSingleFlight.applicationQueue,
        phase: suspend (ActivityDispatchPhase) -> Unit = {}): ActivityBatchDispatch =
        ActivityBatchDispatch(store, transport, lock, claim = {
            id(++claimSequence).also { originalClaim = it }
        }, phase = phase)

    private suspend fun propagatesCancellation(timeout: Boolean = false, body: suspend () -> Unit) {
        try { body() } catch (failure: CancellationException) {
            if (timeout) check(failure is TimeoutCancellationException) { "EXPECTED_COROUTINE_TIMEOUT" }
            throw failure
        }
        error("EXPECTED_CANCELLATION_PROPAGATION")
    }
    private fun pair(n: Int = 1) = prep.prepare(ActivityPreparationInput(id(10), id(11), id(100 + n), id(200 + n),
        mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17", "farmer_id" to id(12), "crop_cycle_id" to id(13)), emptyList(), n.toLong()))
    private suspend fun login(db: AppDatabase, user: String = id(11), tenant: String = id(10)): QueueDispatchLease {
        val c = db.sessionExpiry
        check(c.completeAuthentication(c.beginAuthentication(), AuthStateEntity(jwt = "synthetic-dispatch-session",
            deviceKey = null, userId = user, tenantId = tenant, role = "FARMER", mobileNumber = null, isAuthenticated = true)))
        return QueueDispatchLease(c, checkNotNull(c.requestLease()))
    }
    private fun exercise(body: suspend (AppDatabase, QueuedActivityStore, QueueDispatchLease) -> Unit) = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication()
        check(app.javaClass == Application::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).setQueryCallback({ sql, _ ->
            val lower = sql.lowercase()
            if ("sync_queue" in lower || "queued_activity_intents" in lower) { queueQueries.incrementAndGet(); sqlObserved.add(lower) }
        }, Executor { it.run() }).build()
        try { body(db, QueuedActivityStore(db, prep.verifier()), login(db)) } finally { db.close() }
    }
    private fun reply(rows: List<ActivityPair>, outcome: String = "COMMITTED", omit: Set<String> = emptySet()): ActivityBatchReply {
        val accepted = rows.filter { it.queue.eventId !in omit }.reversed()
        val ids = accepted.joinToString(",") { "\"${it.queue.eventId}\"" }
        val details = accepted.joinToString(",") { p -> p.intent.let {
            """{"event_id":"${it.eventId}","entity_type":"crop_activity","entity_id":"${it.activityId}","activity_id":"${it.activityId}","outcome":"$outcome","intent_version":"${it.intentVersion}","intent_sha256":"${it.intentSha256}"}"""
        } }
        return ActivityBatchReply(200, """{"accepted":[$ids],"accepted_details":[$details],"failed":[],"conflicts":[],"total_processed":${rows.size}}""".toByteArray())
    }
    private suspend fun state(db: AppDatabase, p: ActivityPair) = db.queuedActivityIntentDao()
        .capturedIntents(p.intent.tenantId, p.intent.userId, p.intent.activityId, p.intent.eventId).single()
    private suspend fun held(db: AppDatabase, p: ActivityPair, disposition: String = "UNCERTAIN_HELD",
        claim: String? = originalClaim, queueClaim: String? = claim,
        status: String = when (disposition) { "REJECTED_HELD" -> "FAILED"; "CONFLICT_HELD" -> "CONFLICTED"; else -> "SYNCING" }) {
        val i = state(db, p)
        check(i.disposition == disposition && i.diagnosticCode == "ACTIVITY_$disposition" &&
            i.acceptedOutcome == null && i.dispatchClaimId == claim)
        check(i.copy(disposition = "PENDING", dispatchClaimId = null, diagnosticCode = null,
            acceptedOutcome = null).sameSnapshot(p.intent))
        val q = db.queuedActivityIntentDao().capturedQueues(p.intent.tenantId, p.intent.userId,
            p.intent.activityId, p.intent.eventId).single { it.eventId == p.queue.eventId }
        check(q.syncStatus == status && q.dispatchReserved && q.dispatchClaimId == queueClaim &&
            q.lastError == "ACTIVITY_$disposition")
        check(q.copy(syncStatus = "PENDING", dispatchReserved = false, dispatchClaimId = null, lastError = null) == p.queue)
    }
    private suspend fun synced(db: AppDatabase, p: ActivityPair, outcome: String = "COMMITTED", claim: String = originalClaim) {
        val i = state(db, p)
        val q = db.queuedActivityIntentDao().capturedQueues(p.intent.tenantId, p.intent.userId,
            p.intent.activityId, p.intent.eventId).single { it.eventId == p.queue.eventId }
        check(i.disposition == "SYNCED" && i.dispatchClaimId == claim && i.diagnosticCode == null && i.acceptedOutcome == outcome)
        check(q.syncStatus == "SYNCED" && q.dispatchReserved && q.dispatchClaimId == claim && q.lastError == null)
        check(i.copy(disposition = "PENDING", dispatchClaimId = null, diagnosticCode = null,
            acceptedOutcome = null).sameSnapshot(p.intent))
        check(q.copy(syncStatus = "PENDING", dispatchReserved = false, dispatchClaimId = null, lastError = null) == p.queue)
    }
    private suspend fun rejected(block: suspend () -> Unit): ActivityDispatchRejected {
        try { block() } catch (e: ActivityDispatchRejected) { return e }
        error("EXPECTED_DISPATCH_FAILURE")
    }
    @Test fun commitsAndReplayUseExactWireOnceAndNeverRetransmit() = exercise { db, store, lease ->
        for ((n, outcome) in listOf(1 to "COMMITTED", 2 to "EXACT_REPLAY")) {
            val p = pair(n); check(store.insert(lease, p)); var calls = 0
            val d = dispatcher(store, ActivityBatchTransport { bytes, captured ->
                check(captured === lease && bytes.contentEquals(ActivityBatchDispatch.frozenBatch(listOf(p))))
                calls++; reply(listOf(p), outcome)
            }, QueueSingleFlight())
            check(d.dispatch(lease).accepted == 1 && calls == 1)
            synced(db, p, outcome)
            check(d.dispatch(lease).code == ActivityDispatchCode.EMPTY && calls == 1)
        }
    }
    @Test fun reorderedAcceptanceAndOmissionSettleAtomicallyWithoutResend() = exercise { db, store, lease ->
        val rows = listOf(pair(), pair(2), pair(3)); rows.forEach { store.insert(lease, it) }; var calls = 0
        val d = dispatcher(store, ActivityBatchTransport { _, _ -> calls++; reply(rows, omit = setOf(rows[1].queue.eventId)) })
        val result = d.dispatch(lease)
        check(result.accepted == 2 && result.held == 1 && result.code == ActivityDispatchCode.HELD)
        synced(db, rows[0]); synced(db, rows[2])
        held(db, rows[1]); check(d.dispatch(lease).code == ActivityDispatchCode.EMPTY && calls == 1)
    }
    @Test fun malformedNon200AndTransportFailureHoldWithoutRetransmission() = exercise { db, store, lease ->
        for (n in 1..3) {
            val p = pair(n); store.insert(lease, p); var calls = 0
            val d = dispatcher(store, ActivityBatchTransport { _, _ ->
                calls++
                when (n) { 1 -> ActivityBatchReply(200, "{}".toByteArray()); 2 -> ActivityBatchReply(503, byteArrayOf()); else -> throw IllegalStateException("synthetic") }
            })
            rejected { d.dispatch(lease) }; held(db, p)
            check(d.dispatch(lease).code == ActivityDispatchCode.EMPTY && calls == 1)
        }
    }
    @Test fun correlatedFailureAndConflictAreHeldAndDistinctControlStillDispatches() = exercise { db, store, lease ->
        for (n in 1..2) {
            val p = pair(n); store.insert(lease, p)
            val outcome = if (n == 1) """"failed":[{"event_id":"${p.queue.eventId}","error_code":"FUTURE_CODE","message":"untrusted","detail_code":null}],"conflicts":[]"""
                else """"failed":[],"conflicts":[{"event_id":"${p.queue.eventId}","conflict_type":"EXAMPLE","resolution_strategy":null}]"""
            val result = dispatcher(store, ActivityBatchTransport { _, _ ->
                ActivityBatchReply(200, """{"accepted":[],"accepted_details":[],$outcome,"total_processed":1}""".toByteArray())
            }).dispatch(lease)
            check(result.accepted == 0 && result.held == 1 && result.code == ActivityDispatchCode.HELD)
            held(db, p, if (n == 1) "REJECTED_HELD" else "CONFLICT_HELD")
        }
        val control = pair(3); store.insert(lease, control); var calls = 0
        val expected = ActivityBatchDispatch.frozenBatch(listOf(control))
        check(dispatcher(store, ActivityBatchTransport { bytes, _ ->
            calls++; check(bytes.contentEquals(expected)); reply(listOf(control))
        }).dispatch(lease).accepted == 1 && calls == 1)
    }
    @Test fun lateReservationFailureRollsBackWholeBatchAndNeverCallsTransport() = exercise { db, store, lease ->
        val a = pair(); val b = pair(2); store.insert(lease, a); store.insert(lease, b); var calls = 0
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reject_second_reserve BEFORE UPDATE OF sync_status ON sync_queue
            WHEN OLD.event_id='${b.queue.eventId}' BEGIN SELECT RAISE(IGNORE); END""")
        rejected { dispatcher(store, ActivityBatchTransport { _, _ -> calls++; reply(listOf(a, b)) }).dispatch(lease) }
        check(calls == 0 && state(db, a).sameSnapshot(a.intent) && state(db, b).sameSnapshot(b.intent))
    }
    @Test fun departureIntegrityAndReplacementAccountArePreserved() = exercise { db, store, lease ->
        val p = pair(); store.insert(lease, p)
        var replacement: QueueDispatchLease? = null
        rejected { dispatcher(store, ActivityBatchTransport { _, _ ->
            replacement = login(db, id(51), id(50)); reply(listOf(p))
        }).dispatch(lease) }
        check(replacement != null); held(db, p, "INTEGRITY_HELD")
        check(state(db, p).disposition == "INTEGRITY_HELD")
        check(db.sessionExpiry.isCurrentLease(replacement!!.selected))
    }
    @Test fun sameOwnerReauthenticationAndLogoutCannotSettle() = exercise { db, store, lease ->
        val p = pair(); store.insert(lease, p)
        rejected { dispatcher(store, ActivityBatchTransport { _, _ -> login(db); reply(listOf(p)) }).dispatch(lease) }
        held(db, p); check(state(db, p).acceptedOutcome == null)
        val fresh = login(db); val other = pair(2); store.insert(fresh, other)
        rejected { dispatcher(store, ActivityBatchTransport { _, _ -> db.sessionExpiry.logout(); reply(listOf(other)) }).dispatch(fresh) }
        held(db, other, "INTEGRITY_HELD"); check(state(db, other).acceptedOutcome == null)
    }
    @Test fun staleAfterWaitingForSharedLockObservesNoQueueOrTransport() = exercise { db, store, lease -> coroutineScope {
        store.insert(lease, pair())
        val lock = QueueSingleFlight(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val blocker = launch { lock.lockedActivity { entered.complete(Unit); release.await() } }
        entered.await(); var calls = 0; var result: ActivityDispatchResult? = null
        val waiter = launch { result = dispatcher(store, ActivityBatchTransport { _, _ -> calls++; reply(listOf(pair())) }, lock).dispatch(lease) }
        login(db, id(51), id(50)); val before = queueQueries.get()
        release.complete(Unit); blocker.join(); waiter.join()
        check(result?.code == ActivityDispatchCode.STALE && calls == 0 && queueQueries.get() == before)
    } }
    @Test fun cancellationBeforeReservationLeavesPendingUnchanged() = exercise { db, store, lease -> coroutineScope {
        val p = pair(); store.insert(lease, p); var calls = 0
        val job = launch { propagatesCancellation {
            dispatcher(store, ActivityBatchTransport { _, _ -> calls++; reply(listOf(p)) },
                phase = { if (it == ActivityDispatchPhase.BEFORE_RESERVATION) throw CancellationException("synthetic") }).dispatch(lease)
        } }
        job.join(); check(job.isCancelled && calls == 0 && state(db, p).sameSnapshot(p.intent))
        check(db.queuedActivityIntentDao().capturedQueues(id(10), id(11), p.intent.activityId, p.intent.eventId).single() == p.queue)
    } }
    @Test fun cancellationRequestedInsideNonCancellableReservationStillProtectsCommit() = exercise { db, store, lease -> coroutineScope {
        val p = pair(); store.insert(lease, p); var calls = 0
        val atCommit = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val job = launch { propagatesCancellation {
            dispatcher(store, ActivityBatchTransport { _, _ -> calls++; reply(listOf(p)) }, phase = {
                if (it == ActivityDispatchPhase.RESERVING) { atCommit.complete(Unit); release.await() }
            }).dispatch(lease)
        } }
        atCommit.await(); job.cancel(); release.complete(Unit); job.join()
        check(job.isCancelled && calls == 0); held(db, p)
    } }
    @Test fun cancellationDuringTransportOrAfterResponseHoldsOriginalAttempt() = exercise { db, store, lease -> coroutineScope {
        for (n in 1..2) {
            val p = pair(n); store.insert(lease, p)
            val job = launch { propagatesCancellation {
                dispatcher(store, ActivityBatchTransport { _, _ ->
                    if (n == 1) throw CancellationException("synthetic") else reply(listOf(p))
                }, phase = { if (n == 2 && it == ActivityDispatchPhase.RESPONSE) throw CancellationException("synthetic") }).dispatch(lease)
            } }
            job.join(); check(job.isCancelled); held(db, p)
        }
    } }
    @Test fun actualCoroutineTimeoutPropagatesAndHoldsIntactAttemptWithoutResend() = exercise { db, store, lease -> coroutineScope {
        val p = pair(); store.insert(lease, p); var calls = 0
        val d = dispatcher(store, ActivityBatchTransport { _, _ -> calls++; withTimeout(10) { awaitCancellation() } })
        val job = launch { propagatesCancellation(timeout = true) { d.dispatch(lease) } }
        job.join(); check(job.isCancelled && calls == 1); held(db, p)
        check(d.dispatch(lease).code == ActivityDispatchCode.EMPTY && calls == 1)
    } }
    @Test fun cancellationAfterReservationCommitBeforeTransportProtectsAttempt() = exercise { db, store, lease -> coroutineScope {
        val p = pair(); store.insert(lease, p); var calls = 0
        val job = launch { propagatesCancellation {
            dispatcher(store, ActivityBatchTransport { _, _ -> calls++; reply(listOf(p)) },
                phase = { if (it == ActivityDispatchPhase.RESERVED) throw CancellationException("synthetic") }).dispatch(lease)
        } }
        job.join(); check(job.isCancelled && calls == 0); held(db, p)
    } }
    @Test fun actualReservationAndSettlementRollbackUnderCancellationAreDistinct() = exercise { db, store, lease -> coroutineScope {
        val a = pair(); store.insert(lease, a); var calls = 0
        val first = launch { propagatesCancellation {
            dispatcher(store, ActivityBatchTransport { _, _ -> calls++; reply(listOf(a)) },
                phase = { if (it == ActivityDispatchPhase.RESERVING) throw CancellationException("synthetic") }).dispatch(lease)
        } }
        first.join(); check(first.isCancelled && calls == 0 && state(db, a).sameSnapshot(a.intent))
        check(db.queuedActivityIntentDao().capturedQueues(id(10), id(11), a.intent.activityId, a.intent.eventId).single() == a.queue)
        val second = launch { propagatesCancellation {
            dispatcher(store, ActivityBatchTransport { _, _ -> reply(listOf(a)) },
                phase = { if (it == ActivityDispatchPhase.SETTLING) throw CancellationException("synthetic") }).dispatch(lease)
        } }
        second.join(); check(second.isCancelled); held(db, a)
    } }
    @Test fun cancellationObservedAfterSettlementCommitDoesNotRegressSynced() = exercise { db, store, lease -> coroutineScope {
        val p = pair(); store.insert(lease, p)
        val job = launch { propagatesCancellation {
            dispatcher(store, ActivityBatchTransport { _, _ -> reply(listOf(p)) },
                phase = { if (it == ActivityDispatchPhase.SETTLED) throw CancellationException("synthetic") }).dispatch(lease)
        } }
        job.join(); check(job.isCancelled); synced(db, p)
    } }
    @Test fun changedClaimProofOrRearmedPairCannotBeAcknowledged() = exercise { db, store, lease ->
        for (n in 1..3) {
            val p = pair(n); store.insert(lease, p)
            rejected { dispatcher(store, ActivityBatchTransport { _, _ ->
                db.withTransaction {
                    when (n) {
                        1 -> db.openHelper.writableDatabase.execSQL("UPDATE sync_queue SET dispatch_claim_id=? WHERE event_id=?", arrayOf(id(999), p.queue.eventId))
                        2 -> db.openHelper.writableDatabase.execSQL("UPDATE queued_activity_intents SET canonical_intent_text=? WHERE event_id=?", arrayOf("changed", p.queue.eventId))
                        else -> {
                            db.openHelper.writableDatabase.execSQL("UPDATE sync_queue SET sync_status='PENDING',dispatch_reserved=0,dispatch_claim_id=NULL WHERE event_id=?", arrayOf(p.queue.eventId))
                            db.openHelper.writableDatabase.execSQL("UPDATE queued_activity_intents SET disposition='PENDING',dispatch_claim_id=NULL WHERE event_id=?", arrayOf(p.queue.eventId))
                        }
                    }
                }
                reply(listOf(p))
            }).dispatch(lease) }
            when (n) {
                1 -> held(db, p, "INTEGRITY_HELD", queueClaim = id(999))
                2 -> held(db, ActivityPair(p.queue, p.intent.copy(canonicalIntentText = "changed")), "INTEGRITY_HELD")
                else -> held(db, p, "INTEGRITY_HELD", claim = null, queueClaim = null, status = "PENDING")
            }
        }
    }
    @Test fun missingPartnerIsNotReconstructedAndForeignOwnerIsNotMutated() = exercise { db, store, lease ->
        val a = pair(); store.insert(lease, a)
        rejected { dispatcher(store, ActivityBatchTransport { _, _ ->
            db.openHelper.writableDatabase.execSQL("DELETE FROM sync_queue WHERE event_id=?", arrayOf(a.queue.eventId)); reply(listOf(a))
        }).dispatch(lease) }
        check(state(db, a).disposition == "INTEGRITY_HELD" && state(db, a).diagnosticCode == "ACTIVITY_INTEGRITY_HELD" &&
            state(db, a).dispatchClaimId == originalClaim && state(db, a).acceptedOutcome == null)
        check(db.queuedActivityIntentDao().capturedQueues(id(10), id(11), a.intent.activityId, a.intent.eventId).isEmpty())
        val b = pair(2); store.insert(lease, b)
        rejected { dispatcher(store, ActivityBatchTransport { _, _ ->
            db.withTransaction {
                db.openHelper.writableDatabase.execSQL("UPDATE queued_activity_intents SET tenant_id=?,user_id=? WHERE event_id=?", arrayOf(id(50), id(51), b.queue.eventId))
                db.openHelper.writableDatabase.execSQL("UPDATE sync_queue SET origin_tenant_id=?,origin_user_id=? WHERE event_id=?", arrayOf(id(50), id(51), b.queue.eventId))
            }
            reply(listOf(b))
        }).dispatch(lease) }
        val foreign = db.queuedActivityIntentDao().capturedIntents(id(50), id(51), b.intent.activityId, b.intent.eventId).single()
        check(foreign.disposition == "IN_FLIGHT" && foreign.diagnosticCode == null)
    }
    @Test fun lateSettlementRollbackAndSecondaryHoldFailurePreservePrimary() = exercise { db, store, lease ->
        val a = pair(); val b = pair(2); store.insert(lease, a); store.insert(lease, b)
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reject_second_settle BEFORE UPDATE OF disposition ON queued_activity_intents
            WHEN OLD.event_id='${b.queue.eventId}' AND NEW.disposition='SYNCED' BEGIN SELECT RAISE(IGNORE); END""")
        rejected { dispatcher(store, ActivityBatchTransport { _, _ -> reply(listOf(a, b)) }).dispatch(lease) }
        held(db, a); held(db, b); check(state(db, a).acceptedOutcome == null)
        check(sqlObserved.none { it.trim() == "select * from queued_activity_intents order by event_id" })
        val c = pair(3); store.insert(lease, c)
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reject_hold BEFORE UPDATE OF disposition ON queued_activity_intents
            WHEN OLD.event_id='${c.queue.eventId}' AND NEW.disposition='UNCERTAIN_HELD' BEGIN SELECT RAISE(IGNORE); END""")
        val failure = rejected { dispatcher(store, ActivityBatchTransport { _, _ -> throw IllegalStateException("not exposed") }).dispatch(lease) }
        check(failure.message == "ACTIVITY_DISPATCH_TRANSPORT" && failure.cause == null &&
            failure.suppressed.single().message == "ACTIVITY_CAPTURE_HOLD_FAILED")
        check(state(db, c).disposition == "IN_FLIGHT")
    }
    @Test fun partialIdentityCollisionPreservesIndependentSameOwnerTerminalPair() = exercise { db, store, lease ->
        val original = pair(); store.insert(lease, original)
        // A different activity with a reused event identity is private corruption evidence, not
        // authority for this attempt to rewrite that independently valid terminal pair.
        val other = prep.prepare(ActivityPreparationInput(id(10), id(11), id(102), original.queue.eventId,
            mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17", "farmer_id" to id(12), "crop_cycle_id" to id(13)), emptyList(), 2))
        val terminalQueue = other.queue.copy(syncStatus = "SYNCED", dispatchReserved = true, dispatchClaimId = id(777))
        val terminalIntent = other.intent.copy(disposition = "SYNCED", dispatchClaimId = id(777), acceptedOutcome = "COMMITTED")
        check(prep.verifier().verifies(terminalQueue, terminalIntent))
        rejected { dispatcher(store, ActivityBatchTransport { _, _ ->
            db.withTransaction {
                db.openHelper.writableDatabase.execSQL("UPDATE queued_activity_intents SET event_id=? WHERE activity_id=?",
                    arrayOf(id(888), original.intent.activityId))
                db.openHelper.writableDatabase.execSQL("DELETE FROM sync_queue WHERE event_id=?", arrayOf(original.queue.eventId))
                check(db.queuedActivityIntentDao().insertIntent(terminalIntent) != -1L)
                check(db.queuedActivityIntentDao().insertQueue(terminalQueue) != -1L)
            }
            reply(listOf(original))
        }).dispatch(lease) }
        val dao = db.queuedActivityIntentDao()
        check(dao.capturedIntents(id(10), id(11), other.intent.activityId, other.intent.eventId)
            .single { it.activityId == other.intent.activityId }.sameSnapshot(terminalIntent))
        check(dao.capturedQueues(id(10), id(11), other.intent.activityId, other.intent.eventId)
            .single { it.eventId == other.queue.eventId } == terminalQueue)
        val orphan = dao.capturedIntents(id(10), id(11), original.intent.activityId, id(888)).single()
        check(orphan.sameSnapshot(original.intent.copy(eventId = id(888), disposition = "IN_FLIGHT", dispatchClaimId = originalClaim)))
    }
    @Test fun lockOnlyAdmissionDoesNotConsumeGenericRecoverySlot() = runBlocking {
        val lock = QueueSingleFlight(); val queue = Any(); var recovered = 0
        lock.lockedActivity { Unit }
        lock.run(queue, { recovered++ }) { Unit }
        lock.lockedActivity { Unit }
        lock.run(queue, { recovered++ }) { Unit }
        check(recovered == 1)
    }
}
'@
    $newPaths = @($out.Keys | Where-Object { -not $pins.Contains($_) })
    foreach ($p in $newPaths) { if (Test-Path -LiteralPath $p) { throw 'DISPATCH_TARGET_ALREADY_EXISTS' } }
    if ($out.Count -ne 8 -or $newPaths.Count -ne 4) { throw 'DISPATCH_GENERATOR_SCOPE_MISMATCH' }
    foreach ($p in $pins.Keys) {
        if ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -cne $pins[$p]) { throw 'DISPATCH_INPUT_CHANGED_BEFORE_WRITE' }
    }
    # Four modifications + four Kotlin additions; proposal and this script make the ten-file review scope.
    $backup = Join-Path (Get-Location) ('app/build/dispatch-source-backup-' + [guid]::NewGuid())
    [IO.Directory]::CreateDirectory($backup) | Out-Null
    foreach ($p in $out.Keys) {
        if (Test-Path -LiteralPath $p) {
            [IO.File]::Copy((Join-Path (Get-Location) $p), (Join-Path $backup ([IO.Path]::GetFileName($p))), $false)
        }
    }
    foreach ($p in $out.Keys) {
        $content = $out[$p].Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n"
        [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName((Join-Path (Get-Location) $p))) | Out-Null
        if ($p -in $newPaths) {
            $stream = [IO.File]::Open((Join-Path (Get-Location) $p), [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
            try { $bytes = $utf8.GetBytes($content); $stream.Write($bytes, 0, $bytes.Length) } finally { $stream.Dispose() }
        } else { [IO.File]::WriteAllText((Join-Path (Get-Location) $p), $content, $utf8) }
        "$p sha256=$((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash)"
    }
    'DISPATCH_SOURCE_WRITTEN_REQUIRES_INDEPENDENT_REVIEW'
    "backup_directory=$backup"
    'source_targets=8 review_scope=10 builds=0 tests=0 database_opens=0 git_mutations=0'
    'Do not rerun this generator. Preserve a partial result on failure for review.'
}
