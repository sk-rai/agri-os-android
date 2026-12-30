package com.agrios.app.data.repository

import androidx.room.withTransaction
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.core.sync.QueueDispatchLease
import com.agrios.app.data.local.entity.QueuedActivityIntentEntity
import com.agrios.app.data.local.entity.SyncQueueEntity
import kotlinx.coroutines.CancellationException

/** Storage does not manufacture a digest or authorize activity submission. */
internal fun interface ActivityProofVerifier {
    /** Independently decode frozen wire, recompute intent and check every context column. */
    fun verifies(queue: SyncQueueEntity, intent: QueuedActivityIntentEntity): Boolean
}

internal class ActivityPair(queue: SyncQueueEntity, intent: QueuedActivityIntentEntity) {
    val queue = queue.copy()
    private val retained = intent.copy(eventWireUtf8 = intent.eventWireUtf8.copyOf())
    val intent get() = retained.copy(eventWireUtf8 = retained.eventWireUtf8.copyOf())
    override fun toString() = "ActivityPair(REDACTED)"
}

internal class ActivityStorageRejected : IllegalStateException("ACTIVITY_STORAGE_REJECTED")

internal fun QueuedActivityIntentEntity.sameSnapshot(other: QueuedActivityIntentEntity): Boolean =
    copy(eventWireUtf8 = other.eventWireUtf8) == other && eventWireUtf8.contentEquals(other.eventWireUtf8)

/** No network, producer UI, retry, deletion, or generic queue fallback is exposed here. */
internal class QueuedActivityStore(private val db: AppDatabase, private val proof: ActivityProofVerifier) {
    private fun requireStorage(value: Boolean) { if (!value) throw ActivityStorageRejected() }

    private fun uuid(value: String): Boolean =
        Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(value)

    private fun verified(pair: ActivityPair): Boolean {
        val q = pair.queue
        val i = pair.intent
        return q.entityType == "crop_activity" && q.operation == "CREATE" && q.version == 1 &&
            q.activityIntentId == i.activityId && q.entityId == i.activityId && q.eventId == i.eventId &&
            q.originTenantId == i.tenantId && q.originUserId == i.userId &&
            i.tenantId.isNotBlank() && i.userId.isNotBlank() &&
            listOf(i.activityId, i.eventId, i.tenantId, i.userId, i.farmerId, i.cropCycleId).all(::uuid) &&
            (i.requestedStageId == null || uuid(i.requestedStageId)) &&
            i.intentVersion == "crop_activity_intent.v1" &&
            Regex("[0-9a-f]{64}").matches(i.intentSha256) && proof.verifies(q, i)
    }

    private suspend fun <T : Any> guarded(origin: QueueDispatchLease, body: suspend () -> T): T {
        requireStorage(origin.coordinator === db.sessionExpiry)
        return db.sessionExpiry.withCurrentLease(origin.selected) {
            db.withTransaction {
                val state = origin.selected.state
                requireStorage(db.queuedActivityIntentDao().activeOwner(state.tenantId ?: "", state.userId ?: "") == 1)
                body()
            }
        } ?: throw ActivityStorageRejected()
    }

    private fun owned(origin: QueueDispatchLease, pair: ActivityPair): Boolean =
        pair.intent.tenantId == origin.selected.state.tenantId && pair.intent.userId == origin.selected.state.userId

    private suspend fun unchanged(pair: ActivityPair, ownerOnly: Boolean = false) {
        val dao = db.queuedActivityIntentDao()
        val i = pair.intent
        val intents = if (ownerOnly) dao.capturedIntents(i.tenantId, i.userId, i.activityId, i.eventId)
            else dao.collisions(i.activityId, i.eventId)
        val queues = if (ownerOnly) dao.capturedQueues(i.tenantId, i.userId, i.activityId, i.eventId)
            else dao.queueCollisions(i.activityId, i.eventId)
        requireStorage(intents.size == 1 && intents.single().sameSnapshot(i) && queues == listOf(pair.queue))
    }

    /** Exact repeats preserve the retained disposition/claim; changed identities are private failures. */
    suspend fun insert(origin: QueueDispatchLease, incoming: ActivityPair): Boolean = guarded(origin) {
        val i = incoming.intent
        val q = incoming.queue
        requireStorage(owned(origin, incoming) && verified(incoming))
        requireStorage(i.disposition == "PENDING" && i.dispatchClaimId == null && i.diagnosticCode == null &&
            i.acceptedOutcome == null && q.syncStatus == "PENDING" && !q.dispatchReserved &&
            q.dispatchClaimId == null && q.retryCount == 0 && q.lastError == null)
        val dao = db.queuedActivityIntentDao()
        val intents = dao.collisions(i.activityId, i.eventId)
        val queues = dao.queueCollisions(i.activityId, i.eventId)
        if (intents.isEmpty() && queues.isEmpty()) {
            requireStorage(dao.insertIntent(i) != -1L && dao.lastChangeCount() == 1)
            // ABORT or an ignored insert both roll back the already-inserted intent.
            requireStorage(dao.insertQueue(q) != -1L && dao.lastChangeCount() == 1)
            unchanged(incoming)
            true
        } else {
            requireStorage(intents.size == 1 && queues.size == 1)
            val oldIntent = intents.single()
            val oldQueue = queues.single()
            requireStorage(oldIntent.copy(disposition = i.disposition, dispatchClaimId = null,
                diagnosticCode = null, acceptedOutcome = null).sameSnapshot(i))
            requireStorage(oldQueue.copy(syncStatus = q.syncStatus, dispatchReserved = false,
                dispatchClaimId = null, lastError = null) == q)
            requireStorage(verified(ActivityPair(oldQueue, oldIntent)))
            false
        }
    }

    suspend fun select(origin: QueueDispatchLease, now: Long, limit: Int): List<ActivityPair> = guarded(origin) {
        requireStorage(limit in 1..20)
        val dao = db.queuedActivityIntentDao()
        val tenant = origin.selected.state.tenantId ?: throw ActivityStorageRejected()
        val user = origin.selected.state.userId ?: throw ActivityStorageRejected()
        val intents = dao.ownerIntents(tenant, user).associateBy { it.eventId }
        dao.ownerQueues(tenant, user).mapNotNull { q ->
            val i = intents[q.eventId] ?: return@mapNotNull null
            val pair = ActivityPair(q, i)
            pair.takeIf { owned(origin, it) && verified(it) && i.disposition == "PENDING" &&
                i.dispatchClaimId == null && i.diagnosticCode == null && i.acceptedOutcome == null &&
                q.syncStatus == "PENDING" && !q.dispatchReserved && q.dispatchClaimId == null &&
                q.retryCount < q.maxRetries && (q.nextRetryAfter == null || q.nextRetryAfter <= now) }
        }.sortedWith(compareBy<ActivityPair> {
            when (it.queue.priority) { "CRITICAL" -> 0; "HIGH" -> 1; "MEDIUM" -> 2; "LOW" -> 3; else -> 4 }
        }.thenBy { it.queue.createdAt }.thenBy { it.queue.eventId }).take(limit)
    }

    /** Caller supplies one immutable whole batch. Nothing is returned as reserved on partial failure. */
    suspend fun reserve(origin: QueueDispatchLease, rows: List<ActivityPair>, claim: String, now: Long,
        beforeCommit: suspend () -> Unit = {}): List<ActivityPair> {
        val batch = rows.map { ActivityPair(it.queue, it.intent) }
        return guarded(origin) {
            requireStorage(uuid(claim) && batch.isNotEmpty() &&
                batch.map { it.queue.eventId }.toSet().size == batch.size)
            val dao = db.queuedActivityIntentDao()
            requireStorage(dao.retainedClaim(claim) == 0)
            for (pair in batch) {
                val i = pair.intent
                val q = pair.queue
                requireStorage(owned(origin, pair) && verified(pair) && i.disposition == "PENDING" &&
                    i.dispatchClaimId == null && i.diagnosticCode == null && i.acceptedOutcome == null &&
                    q.syncStatus == "PENDING" && !q.dispatchReserved && q.dispatchClaimId == null)
                unchanged(pair)
                requireStorage(dao.reserveIntent(i.activityId, i.eventId, i.tenantId, i.userId, claim) == 1)
                requireStorage(dao.reserveQueue(i.activityId, i.eventId, i.tenantId, i.userId, claim, now) == 1)
            }
            val reserved = batch.map { ActivityPair(it.queue.copy(syncStatus = "SYNCING", dispatchReserved = true, dispatchClaimId = claim),
                it.intent.copy(disposition = "IN_FLIGHT", dispatchClaimId = claim)) }
            beforeCommit()
            reserved
        }
    }

    /** Transport correlation remains a separate, unwired gate; no accepted-ID-only API exists. */
    internal data class Acceptance(val eventId: String, val activityId: String, val entityType: String,
        val entityId: String, val intentVersion: String, val digest: String, val outcome: String) {
        override fun toString() = "Acceptance(REDACTED)"
    }
    internal enum class HeldOutcome { REJECTED_HELD, CONFLICT_HELD, UNCERTAIN_HELD }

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
        val claimed = rows.map { ActivityPair(it.queue, it.intent) }
        val accepted = receipts.toList()
        val held = heldOutcomes.toMap()
        try {
            guarded(origin) {
                requireStorage(claimed.isNotEmpty() && claimed.map { it.queue.eventId }.toSet().size == claimed.size)
                requireStorage(claimed.map { it.queue.dispatchClaimId }.toSet().size == 1)
                val byId = claimed.associateBy { it.queue.eventId }
                var responseValid = accepted.map { it.eventId }.toSet().size == accepted.size &&
                    accepted.none { it.eventId in held || it.eventId !in byId } && held.keys.all { it in byId }
                // Validate the COMPLETE response before the first settlement UPDATE.
                for (a in accepted) {
                    val i = byId[a.eventId]?.intent
                    if (i == null || a.activityId != i.activityId || a.entityId != i.activityId || a.entityType != "crop_activity" ||
                        a.intentVersion != i.intentVersion || a.digest != i.intentSha256 || a.outcome !in setOf("COMMITTED", "EXACT_REPLAY")) {
                        responseValid = false
                    }
                }
                for (pair in claimed) {
                    requireStorage(owned(origin, pair) && verified(pair) && pair.intent.disposition == "IN_FLIGHT" &&
                        pair.intent.diagnosticCode == null && pair.intent.acceptedOutcome == null &&
                        pair.queue.syncStatus == "SYNCING" && pair.queue.dispatchReserved &&
                        !pair.queue.dispatchClaimId.isNullOrBlank() && pair.intent.dispatchClaimId == pair.queue.dispatchClaimId)
                    unchanged(pair, ownerOnly = !legacyMaintenance)
                }
                val dao = db.queuedActivityIntentDao()
                for (pair in claimed) {
                    val i = pair.intent
                    val a = if (responseValid) accepted.singleOrNull { it.eventId == i.eventId } else null
                    val next = if (a != null) "SYNCED" else
                        (if (responseValid) held[i.eventId] ?: HeldOutcome.UNCERTAIN_HELD else HeldOutcome.UNCERTAIN_HELD).name
                    val status = when (next) { "SYNCED" -> "SYNCED"; "REJECTED_HELD" -> "FAILED"; "CONFLICT_HELD" -> "CONFLICTED"; else -> "SYNCING" }
                    val code = if (a != null) null else "ACTIVITY_$next"
                    val claim = pair.queue.dispatchClaimId!!
                    requireStorage(dao.settleIntent(i.activityId, i.eventId, i.tenantId, i.userId, claim, next, code, a?.outcome) == 1)
                    requireStorage(dao.settleQueue(i.activityId, i.eventId, i.tenantId, i.userId, claim, status, code) == 1)
                }
                beforeCommit()
                Unit
            }
        } catch (failure: Exception) {
            // The settlement transaction has rolled back before this separate hold transaction.
            // Never perform this maintenance using a replacement account's authorization.
            if (!legacyMaintenance || failure is CancellationException) throw failure
            try {
                if (origin.coordinator === db.sessionExpiry) {
                    db.sessionExpiry.withCurrentLease(origin.selected) {
                        db.withTransaction {
                            QuarantineQueuedActivities.run(db.queuedActivityIntentDao(), proof,
                                claimed.map { it.queue.eventId }.toSet(), claimed.map { it.intent.activityId }.toSet())
                        }
                    }
                }
            } catch (holdFailure: Exception) {
                if (holdFailure is CancellationException) throw holdFailure
                failure.addSuppressed(IllegalStateException("ACTIVITY_POST_ROLLBACK_HOLD_FAILED"))
            }
            throw failure
        }
    }
}
