package com.agrios.app.data.repository

import com.agrios.app.data.local.dao.QueuedActivityIntentDao
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.local.entity.QueuedActivityIntentEntity
import com.agrios.app.data.local.entity.SyncQueueEntity

/** Must run inside the caller's Room transaction, before generic recovery/repair/selection. */
internal object QuarantineQueuedActivities {
    suspend fun run(dao: QueuedActivityIntentDao, proof: ActivityProofVerifier? = null,
        events: Set<String>? = null, activities: Set<String>? = null) =
        quarantine(dao, null, proof, events, activities)

    suspend fun holdDeparting(dao: QueuedActivityIntentDao, state: AuthStateEntity) =
        quarantine(dao, state, null, null, null)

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

    private suspend fun quarantine(dao: QueuedActivityIntentDao, departing: AuthStateEntity?, proof: ActivityProofVerifier?,
        events: Set<String>?, activities: Set<String>?) {
        val intents = dao.scanIntents().filter { events == null || it.eventId in events || activities?.contains(it.activityId) == true }
        val queues = dao.scanActivityQueue().filter { events == null || it.eventId in events ||
            it.activityIntentId?.let { id -> activities?.contains(id) } == true }
        fun departingOwner(tenant: String?, user: String?) = departing == null ||
            (tenant == departing.tenantId && user == departing.userId)
        val byEvent = intents.associateBy { it.eventId }
        val byActivity = intents.associateBy { it.activityId }
        val byQueue = queues.associateBy { it.eventId }
        fun complete(q: SyncQueueEntity, i: QueuedActivityIntentEntity): Boolean =
            q.eventId == i.eventId && q.entityId == i.activityId && q.activityIntentId == i.activityId &&
                q.entityType == "crop_activity" && q.operation == "CREATE" && q.version == 1 &&
                q.originTenantId == i.tenantId && q.originUserId == i.userId &&
                q.dispatchClaimId == i.dispatchClaimId &&
                proof?.verifies(q, i.copy(eventWireUtf8 = i.eventWireUtf8.copyOf())) == true
        fun consistent(q: SyncQueueEntity, i: QueuedActivityIntentEntity): Boolean = when (i.disposition) {
            "PENDING" -> q.syncStatus == "PENDING" && !q.dispatchReserved && q.dispatchClaimId == null &&
                i.diagnosticCode == null && i.acceptedOutcome == null
            "IN_FLIGHT" -> q.syncStatus == "SYNCING" && q.dispatchReserved && !q.dispatchClaimId.isNullOrBlank() &&
                i.diagnosticCode == null && i.acceptedOutcome == null
            "UNCERTAIN_HELD" -> q.syncStatus == "SYNCING" && q.dispatchReserved && !q.dispatchClaimId.isNullOrBlank() &&
                i.diagnosticCode == "ACTIVITY_UNCERTAIN_HELD" && i.acceptedOutcome == null && q.lastError == i.diagnosticCode
            "SYNCED" -> q.syncStatus == "SYNCED" && q.dispatchReserved && !q.dispatchClaimId.isNullOrBlank() &&
                i.acceptedOutcome in setOf("COMMITTED", "EXACT_REPLAY") && i.diagnosticCode == null
            "REJECTED_HELD" -> q.syncStatus == "FAILED" && q.dispatchReserved && !q.dispatchClaimId.isNullOrBlank() &&
                i.diagnosticCode == "ACTIVITY_REJECTED_HELD" && i.acceptedOutcome == null && q.lastError == i.diagnosticCode
            "CONFLICT_HELD" -> q.syncStatus == "CONFLICTED" && q.dispatchReserved && !q.dispatchClaimId.isNullOrBlank() &&
                i.diagnosticCode == "ACTIVITY_CONFLICT_HELD" && i.acceptedOutcome == null && q.lastError == i.diagnosticCode
            else -> false
        }
        // No proof verifier is wired in production in this storage-only slice. Such records
        // fail closed as integrity holds; no opaque canonical text is trusted as authority.
        val valid = intents.associate { i -> i.activityId to (byQueue[i.eventId]?.let { q ->
            complete(q, i) && consistent(q, i) && queues.count { it.activityIntentId == i.activityId } == 1
        } == true) }
        for (i in intents) {
            if (!departingOwner(i.tenantId, i.userId)) continue
            val next = if (valid[i.activityId] == true) {
                if (i.disposition == "IN_FLIGHT") "UNCERTAIN_HELD" else continue
            } else "INTEGRITY_HELD"
            val code = "ACTIVITY_$next"
            if (i.disposition == next && i.diagnosticCode == code) continue
            check(dao.collisions(i.activityId, i.eventId).singleOrNull()?.sameSnapshot(i) == true) { "ACTIVITY_HOLD_MISMATCH" }
            check(dao.holdIntent(i.activityId, i.eventId, i.tenantId, i.userId,
                i.disposition, i.dispatchClaimId, next, code) == 1) { "ACTIVITY_HOLD_MISMATCH" }
        }
        for (q in queues) {
            if (!departingOwner(q.originTenantId, q.originUserId)) continue
            val i = byEvent[q.eventId]
            val good = i != null && valid[i.activityId] == true && q.activityIntentId?.let { byActivity[it] } === i
            if (good && i!!.disposition != "IN_FLIGHT") continue
            val code = if (good) "ACTIVITY_UNCERTAIN_HELD" else "ACTIVITY_INTEGRITY_HELD"
            val reserved = q.dispatchReserved || q.syncStatus != "SYNCED"
            if (q.dispatchReserved == reserved && q.lastError == code) continue
            // Full retained queue equality is checked before the conditional update.
            check(dao.scanActivityQueue().singleOrNull { it.eventId == q.eventId } == q) { "ACTIVITY_HOLD_MISMATCH" }
            check(dao.holdQueue(q.eventId, q.activityIntentId, q.originTenantId, q.originUserId,
                q.syncStatus, q.dispatchClaimId, q.dispatchReserved, reserved, code) == 1) { "ACTIVITY_HOLD_MISMATCH" }
        }
    }
}
