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
