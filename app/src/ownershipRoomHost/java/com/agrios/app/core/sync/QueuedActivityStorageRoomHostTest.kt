package com.agrios.app.core.sync

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.data.local.dao.SyncQueueDao
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.local.entity.QueuedActivityIntentEntity
import com.agrios.app.data.local.entity.SyncQueueEntity
import com.agrios.app.data.remote.api.AgriOsApi
import com.agrios.app.data.repository.ActivityPair
import com.agrios.app.data.repository.ActivityProofVerifier
import com.agrios.app.data.repository.ActivityStorageRejected
import com.agrios.app.data.repository.QuarantineQueuedActivities
import com.agrios.app.data.repository.QueuedActivityStore
import com.agrios.app.data.repository.sameSnapshot
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode

/** Tests the storage protocol with a closed synthetic verifier, NOT backend digest parity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class QueuedActivityStorageRoomHostTest {
    private val tenant = id(1)
    private val user = id(2)
    private fun id(n: Int) = "00000000-0000-4000-8000-${n.toString().padStart(12, '0')}"

    private fun pair(n: Int = 1): ActivityPair {
        val activity = id(100 + n)
        val event = id(200 + n)
        return ActivityPair(SyncQueueEntity(event, "crop_activity", activity, "CREATE", "{}", createdAt = n.toLong(),
            originTenantId = tenant, originUserId = user, activityIntentId = activity),
            QueuedActivityIntentEntity(activity, event, tenant, user, id(3), id(4), null, null,
                "crop_activity_intent.v1", "synthetic-proof-$n", "0".repeat(64), byteArrayOf(n.toByte()),
                "PENDING", null, null, null))
    }

    private val proof = ActivityProofVerifier { queue, intent ->
        (1..3).any { n ->
            val expected = pair(n)
            queue.copy(syncStatus = "PENDING", dispatchReserved = false, dispatchClaimId = null, lastError = null) == expected.queue &&
                intent.copy(disposition = "PENDING", dispatchClaimId = null, diagnosticCode = null,
                    acceptedOutcome = null).sameSnapshot(expected.intent)
        }
    }

    private fun exercise(block: suspend (AppDatabase, QueuedActivityStore, QueueDispatchLease) -> Unit) = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication()
        check(app.javaClass == Application::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try { block(db, QueuedActivityStore(db, proof), login(db)) } finally { db.close() }
    }

    private suspend fun login(db: AppDatabase, account: String = user, accountTenant: String = tenant): QueueDispatchLease {
        val owner = db.sessionExpiry
        check(owner.completeAuthentication(owner.beginAuthentication(), AuthStateEntity(
            jwt = "synthetic-activity-session", deviceKey = null, userId = account, tenantId = accountTenant,
            role = "FARMER", mobileNumber = null, isAuthenticated = true)))
        return QueueDispatchLease(owner, checkNotNull(owner.requestLease()))
    }

    private suspend fun denied(block: suspend () -> Unit) {
        var rejected = false
        try { block() } catch (_: ActivityStorageRejected) { rejected = true }
        check(rejected) { "ACTIVITY_EXPECTED_STORAGE_REJECTION" }
    }

    private suspend fun snapshot(db: AppDatabase, excluding: String? = null): List<List<List<String?>>> = db.withTransaction {
        listOf("sync_queue", "queued_activity_intents").map { table ->
            val columns = db.openHelper.writableDatabase.query("PRAGMA table_info($table)").use { c ->
                buildList { while (c.moveToNext()) add(c.getString(1)) }
            }
            val projection = columns.joinToString { c ->
                "typeof(`$c`),CASE WHEN typeof(`$c`) IN ('text','blob') THEN hex(CAST(`$c` AS BLOB)) ELSE `$c` END"
            }
            db.openHelper.writableDatabase.query("SELECT $projection FROM $table WHERE event_id IS NOT ? ORDER BY 1,2",
                arrayOf(excluding)).use { c ->
                buildList {
                    while (c.moveToNext()) add(buildList {
                        for (j in 0 until c.columnCount) {
                            add(c.getType(j).toString())
                            add(when (c.getType(j)) {
                                0 -> null
                                4 -> c.getBlob(j).joinToString("") { "%02x".format(it.toInt() and 255) }
                                else -> c.getString(j)
                            })
                        }
                    })
                }
            }
        }
    }

    private fun receipt(p: ActivityPair) = p.intent.let {
        QueuedActivityStore.Acceptance(it.eventId, it.activityId, "crop_activity", it.activityId,
            it.intentVersion, it.intentSha256, "COMMITTED")
    }

    @Test fun exactRepeatRetainsSettledPairAndCollisionCannotReplaceIt() = exercise { db, store, lease ->
        val p = pair()
        check(store.insert(lease, p))
        check(!store.insert(lease, p))
        val claimed = store.reserve(lease, listOf(p), id(900), 10)
        store.settle(lease, claimed, listOf(receipt(p)), emptyMap())
        val before = snapshot(db)
        check(!store.insert(lease, p))
        denied { store.insert(lease, ActivityPair(p.queue.copy(payload = "changed"), p.intent)) }
        check(snapshot(db) == before)
    }

    @Test fun lateQueueInsertFailureRollsBackIntentAndDefensiveWireCopiesRemainStable() = exercise { db, store, lease ->
        val p = pair()
        val before = snapshot(db)
        val exposed = p.intent.eventWireUtf8
        exposed[0] = 127
        check(p.intent.eventWireUtf8.contentEquals(byteArrayOf(1)))
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reject_activity_insert BEFORE INSERT ON sync_queue
            BEGIN SELECT RAISE(ABORT, 'SYNTHETIC_INSERT_REJECTED'); END""")
        var rejected = false
        try { store.insert(lease, p) } catch (_: android.database.sqlite.SQLiteException) { rejected = true }
        check(rejected && snapshot(db) == before)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_activity_insert")
        check(store.insert(lease, p))
        check(store.select(lease, 10, 20).map { it.queue } == listOf(p.queue))
    }

    @Test fun foreignGlobalIdentityCollisionAndReplacementLeaseCannotAdoptProof() = exercise { db, store, lease ->
        val p = pair()
        db.queuedActivityIntentDao().insertIntent(p.intent.copy(userId = id(99)))
        val before = snapshot(db)
        denied { store.insert(lease, p) }
        check(snapshot(db) == before)
        val b = login(db, id(98))
        val afterLogin = snapshot(db)
        denied { store.insert(lease, p) }
        denied { store.insert(b, p) }
        check(store.select(b, 10, 20).isEmpty())
        check(snapshot(db) == afterLogin)
    }

    @Test fun ignoredSecondReservationRollsBackWholeBatchAndFreshClaimCanProceed() = exercise { db, store, lease ->
        val pairs = listOf(pair(1), pair(2))
        pairs.forEach { check(store.insert(lease, it)) }
        val before = snapshot(db)
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reject_activity_claim BEFORE UPDATE OF dispatch_claim_id
            ON sync_queue WHEN OLD.event_id='${pairs.last().queue.eventId}' BEGIN SELECT RAISE(IGNORE); END""")
        denied { store.reserve(lease, pairs, id(900), 10) }
        check(snapshot(db) == before)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_activity_claim")
        check(store.reserve(lease, pairs, id(901), 10).size == 2)
    }

    @Test fun ignoredSecondSettlementRollsBackEarlierAcknowledgement() = exercise { db, store, lease ->
        val pairs = listOf(pair(1), pair(2))
        pairs.forEach { store.insert(lease, it) }
        val claimed = store.reserve(lease, pairs, id(900), 10)
        val before = snapshot(db)
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reject_activity_settle BEFORE UPDATE OF sync_status
            ON sync_queue WHEN OLD.event_id='${pairs.last().queue.eventId}' AND NEW.sync_status='SYNCED'
            BEGIN SELECT RAISE(IGNORE); END""")
        denied { store.settle(lease, claimed, pairs.map(::receipt), emptyMap()) }
        check(snapshot(db) != before)
        check(db.queuedActivityIntentDao().scanActivityQueue() == claimed.map {
            it.queue.copy(lastError = "ACTIVITY_UNCERTAIN_HELD")
        })
        for (i in db.queuedActivityIntentDao().scanIntents()) {
            val original = claimed.single { it.intent.eventId == i.eventId }.intent
            check(i.copy(disposition = "IN_FLIGHT", diagnosticCode = null).sameSnapshot(original))
        }
    }

    @Test fun reorderedPartialSettlementKeepsOmittedMemberUncertainAndReserved() = exercise { db, store, lease ->
        val pairs = listOf(pair(1), pair(2), pair(3))
        pairs.forEach { store.insert(lease, it) }
        val claimed = store.reserve(lease, pairs, id(900), 10)
        store.settle(lease, claimed, listOf(receipt(pairs[2]), receipt(pairs[0])), emptyMap())
        val intents = db.queuedActivityIntentDao().scanIntents().associateBy { it.eventId }
        check(intents.getValue(pairs[1].queue.eventId).disposition == "UNCERTAIN_HELD")
        check(listOf(pairs[0], pairs[2]).all { intents.getValue(it.queue.eventId).disposition == "SYNCED" })
        check(db.queuedActivityIntentDao().scanActivityQueue().all { it.dispatchReserved && it.dispatchClaimId == id(900) })
        check(db.syncQueueDao().getPendingBatch(10).isEmpty())
        val before = snapshot(db)
        denied { store.settle(lease, claimed, pairs.map(::receipt), emptyMap()) }
        check(snapshot(db) == before)
    }

    @Test fun staleEpochAndWrongClaimCannotSettle() = exercise { db, store, lease ->
        val p = pair()
        store.insert(lease, p)
        val claimed = store.reserve(lease, listOf(p), id(900), 10)
        val before = snapshot(db)
        val wrong = claimed.map { ActivityPair(it.queue.copy(dispatchClaimId = id(901)), it.intent.copy(dispatchClaimId = id(901))) }
        denied { store.settle(lease, wrong, listOf(receipt(p)), emptyMap()) }
        val afterHold = snapshot(db)
        check(afterHold != before)
        login(db) // Same account, new credential epoch.
        denied { store.settle(lease, claimed, listOf(receipt(p)), emptyMap()) }
        check(snapshot(db) == afterHold)
    }

    @Test fun malformedCorrelationHoldsWholeBatchAndPreservesClaimsAndProof() = exercise { db, store, lease ->
        val pairs = listOf(pair(1), pair(2))
        pairs.forEach { store.insert(lease, it) }
        val claimed = store.reserve(lease, pairs, id(900), 10)
        store.settle(lease, claimed, listOf(receipt(pairs[0]), receipt(pairs[0])), emptyMap())
        val intents = db.queuedActivityIntentDao().scanIntents()
        check(intents.size == 2 && intents.all { it.disposition == "UNCERTAIN_HELD" && it.dispatchClaimId == id(900) })
        check(db.queuedActivityIntentDao().scanActivityQueue() == claimed.map {
            it.queue.copy(lastError = "ACTIVITY_UNCERTAIN_HELD")
        })
        for (i in intents) {
            val original = pairs.single { it.intent.eventId == i.eventId }.intent
            check(i.copy(disposition = "PENDING", dispatchClaimId = null, diagnosticCode = null).sameSnapshot(original))
        }
    }

    @Test fun retainedIntentBlocksGenericEnqueueAndMalformedPartnerMutationsWithNonActivityControl() = exercise { db, _, lease ->
        val p = pair()
        val queue = db.syncQueueDao()
        db.queuedActivityIntentDao().insertIntent(p.intent) // Synthetic orphan, no inferred proof.
        val genericCollision = p.queue.copy(entityType = "FARMER", activityIntentId = null)
        var rejected = false
        try { queue.enqueue(genericCollision) } catch (_: IllegalStateException) { rejected = true }
        check(rejected && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
        db.queuedActivityIntentDao().insertQueue(genericCollision)
        val before = snapshot(db)
        check(queue.getPendingBatch(10).isEmpty())
        check(queue.deleteByEventId(p.queue.eventId) == 0)
        queue.updatePayload(p.queue.eventId, "changed")
        queue.updateEntityId(p.queue.eventId, id(999))
        queue.markFailed(p.queue.eventId, "changed")
        queue.resetFailedItem(p.queue.eventId)
        queue.recoverInterruptedSubmissions()
        check(snapshot(db) == before)
        check(!p.queue.canDiscardLocally())
        val control = genericCollision.copy(eventId = id(800), entityId = id(801))
        queue.enqueue(control)
        check(queue.getPendingBatch(10) == listOf(control))
        check(queue.deleteByEventId(control.eventId) == 1)
        check(snapshot(db) == before)
        check(lease.selected.state.userId == user)
    }

    @Test fun startupQuarantinesBothOrphanKindsWithoutCreatingProofOrClaims() = exercise { db, _, _ ->
        val p = pair()
        val q = pair(2).queue
        db.queuedActivityIntentDao().insertIntent(p.intent)
        db.queuedActivityIntentDao().insertQueue(q)
        db.quarantineQueuedActivities()
        val held = db.queuedActivityIntentDao().scanIntents().single()
        check(held.copy(disposition = p.intent.disposition, diagnosticCode = null).sameSnapshot(p.intent))
        check(held.disposition == "INTEGRITY_HELD" && held.dispatchClaimId == null)
        check(db.queuedActivityIntentDao().scanActivityQueue() == listOf(q.copy(dispatchReserved = true, lastError = "ACTIVITY_INTEGRITY_HELD")))
        check(db.syncQueueDao().getOwnerSummary(tenant, user).held == 2)
        val before = snapshot(db)
        db.quarantineQueuedActivities()
        check(snapshot(db) == before)
    }

    @Test fun verifiedRestartConvertsInFlightToUncertaintyWithoutRearming() = exercise { db, store, lease ->
        val p = pair()
        store.insert(lease, p)
        val claimed = store.reserve(lease, listOf(p), id(900), 10).single()
        db.withTransaction { QuarantineQueuedActivities.run(db.queuedActivityIntentDao(), proof) }
        check(db.queuedActivityIntentDao().scanActivityQueue() == listOf(claimed.queue.copy(lastError = "ACTIVITY_UNCERTAIN_HELD")))
        val held = db.queuedActivityIntentDao().scanIntents().single()
        check(held.disposition == "UNCERTAIN_HELD" && held.dispatchClaimId == id(900))
        check(held.eventWireUtf8.contentEquals(p.intent.eventWireUtf8))
        check(db.syncQueueDao().getPendingBatch(10).isEmpty())
    }

    @Test fun ignoredInsertCannotReportACompletePair() = exercise { db, store, lease ->
        val before = snapshot(db)
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER ignore_activity_insert BEFORE INSERT ON sync_queue
            BEGIN SELECT RAISE(IGNORE); END""")
        denied { store.insert(lease, pair()) }
        check(snapshot(db) == before)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER ignore_activity_insert")
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER ignore_intent_insert BEFORE INSERT ON queued_activity_intents
            BEGIN SELECT RAISE(IGNORE); END""")
        denied { store.insert(lease, pair()) }
        check(snapshot(db) == before)
    }

    @Test fun globalActivityEventAndQueueOrphanCollisionsNeverInsertAPartner() {
        for (kind in 0..3) exercise { db, store, lease ->
            val p = pair()
            when (kind) {
                0 -> db.queuedActivityIntentDao().insertIntent(p.intent.copy(eventId = id(777)))
                1 -> db.queuedActivityIntentDao().insertIntent(p.intent.copy(activityId = id(777)))
                2 -> db.queuedActivityIntentDao().insertQueue(p.queue.copy(activityIntentId = null))
                else -> db.queuedActivityIntentDao().insertQueue(pair(2).queue.copy(eventId = p.queue.eventId))
            }
            val before = snapshot(db)
            denied { store.insert(lease, p) }
            check(snapshot(db) == before)
        }
    }

    @Test fun everyAcceptanceFieldAndOutcomeCollisionHoldsTheWholeBatch() {
        val corrupt: List<(QueuedActivityStore.Acceptance) -> QueuedActivityStore.Acceptance> = listOf(
            { it.copy(eventId = id(777)) }, { it.copy(activityId = id(777)) }, { it.copy(entityId = id(777)) },
            { it.copy(entityType = "FARMER") }, { it.copy(intentVersion = "unsupported") },
            { it.copy(digest = "1".repeat(64)) }, { it.copy(outcome = "unsupported") }
        )
        for (fault in corrupt) exercise { db, store, lease ->
            val pairs = listOf(pair(1), pair(2))
            pairs.forEach { store.insert(lease, it) }
            val claimed = store.reserve(lease, pairs, id(900), 10)
            store.settle(lease, claimed, listOf(receipt(pairs[0]), fault(receipt(pairs[1]))), emptyMap())
            requireUncertain(db, claimed)
        }
        // Competing acceptance/rejection and a foreign rejected ID are both whole-response failures.
        for (foreign in listOf(false, true)) exercise { db, store, lease ->
            val p = pair()
            store.insert(lease, p)
            val claimed = store.reserve(lease, listOf(p), id(900), 10)
            store.settle(lease, claimed, listOf(receipt(p)), mapOf(
                (if (foreign) id(777) else p.queue.eventId) to QueuedActivityStore.HeldOutcome.REJECTED_HELD))
            requireUncertain(db, claimed)
        }
        // No supplied correlations grants acceptance. Raw response parsing is not exercised here.
        exercise { db, store, lease ->
            val p = pair()
            store.insert(lease, p)
            val claimed = store.reserve(lease, listOf(p), id(900), 10)
            store.settle(lease, claimed, emptyList(), emptyMap())
            requireUncertain(db, claimed)
        }
    }

    private suspend fun requireUncertain(db: AppDatabase, claimed: List<ActivityPair>) {
        check(db.queuedActivityIntentDao().scanActivityQueue() == claimed.map { it.queue.copy(lastError = "ACTIVITY_UNCERTAIN_HELD") })
        val actual = db.queuedActivityIntentDao().scanIntents()
        check(actual.size == claimed.size)
        for (i in actual) {
            val original = claimed.single { it.intent.eventId == i.eventId }.intent
            check(i.disposition == "UNCERTAIN_HELD" && i.copy(disposition = "IN_FLIGHT", diagnosticCode = null).sameSnapshot(original))
        }
    }

    @Test fun heldAndSyncedDispositionsNeverSelectReserveOrResetOnDuplicateInsert() {
        for (next in listOf("UNCERTAIN_HELD", "REJECTED_HELD", "CONFLICT_HELD", "SYNCED")) exercise { db, store, lease ->
            val p = pair()
            store.insert(lease, p)
            val claimed = store.reserve(lease, listOf(p), id(900), 10)
            if (next == "SYNCED") store.settle(lease, claimed, listOf(receipt(p).copy(outcome = "EXACT_REPLAY")), emptyMap())
            else store.settle(lease, claimed, emptyList(), mapOf(p.queue.eventId to QueuedActivityStore.HeldOutcome.valueOf(next)))
            val before = snapshot(db)
            check(!store.insert(lease, p) && store.select(lease, 10, 20).isEmpty())
            denied { store.reserve(lease, listOf(p), id(901), 10) }
            login(db) // Same owner, new epoch, no release of stored claims.
            db.withTransaction { QuarantineQueuedActivities.run(db.queuedActivityIntentDao(), proof) }
            check(snapshot(db) == before)
        }
    }

    @Test fun accountTenantLogoutAndForeignCoordinatorRejectOriginalLeaseWithoutFurtherWrites() {
        for (kind in 0..3) exercise { db, store, lease ->
            val p = pair()
            store.insert(lease, p)
            val claimed = store.reserve(lease, listOf(p), id(900), 10)
            when (kind) {
                0 -> login(db, id(99))
                1 -> login(db, user, id(99))
                2 -> db.sessionExpiry.logout()
                else -> login(db)
            }
            val before = snapshot(db)
            denied { store.select(lease, 10, 20) }
            denied { store.reserve(lease, listOf(p), id(901), 10) }
            denied { store.settle(lease, claimed, listOf(receipt(p)), emptyMap()) }
            val dao = db.queuedActivityIntentDao()
            if (kind != 3) {
                check(dao.reserveIntent(p.intent.activityId, p.intent.eventId, tenant, user, id(901)) == 0)
                check(dao.settleQueue(p.intent.activityId, p.intent.eventId, tenant, user, id(900), "SYNCED", null) == 0)
            }
            check(snapshot(db) == before)
        }
        exercise { db, store, _ ->
            val app: Application = RuntimeEnvironment.getApplication()
            val other = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
            try {
                val foreign = login(other)
                val before = snapshot(db)
                denied { store.insert(foreign, pair()) }
                denied { store.select(foreign, 10, 20) }
                check(snapshot(db) == before)
            } finally { other.close() }
        }
    }

    @Test fun everySelectedQueueAndIntentColumnIsRecheckedBeforeReservation() {
        val queueFaults = mapOf<String, Any?>(
            "event_id" to id(777), "entity_type" to "FARMER", "entity_id" to id(777), "operation" to "UPDATE",
            "payload" to "changed", "sync_status" to "FAILED", "retry_count" to 1, "max_retries" to 9,
            "next_retry_after" to 11L, "priority" to "HIGH", "dependency_ids" to "changed", "last_error" to "changed",
            "version" to 2, "created_at" to 99L, "origin_tenant_id" to id(777), "origin_user_id" to id(777),
            "dispatch_reserved" to 1, "dispatch_claim_id" to id(777), "activity_intent_id" to id(777))
        val intentFaults = mapOf<String, Any?>(
            "activity_id" to id(777), "event_id" to id(777), "tenant_id" to id(777), "user_id" to id(777),
            "farmer_id" to id(777), "crop_cycle_id" to id(777), "requested_stage_id" to id(777),
            "requested_stage_code" to "changed", "intent_version" to "unsupported", "canonical_intent_text" to "changed",
            "intent_sha256" to "1".repeat(64), "event_wire_utf8" to byteArrayOf(127), "disposition" to "INTEGRITY_HELD",
            "dispatch_claim_id" to id(777), "diagnostic_code" to "changed", "accepted_outcome" to "COMMITTED")
        for ((table, faults) in listOf("sync_queue" to queueFaults, "queued_activity_intents" to intentFaults)) {
            for ((column, value) in faults) exercise { db, _, lease ->
                // This verifier deliberately ignores mutable retry history so SNAPSHOT, not
                // the test proof recognizer, must reject those history-only changes.
                val historyProof = ActivityProofVerifier { q, i -> proof.verifies(q.copy(
                    retryCount = 0, maxRetries = 10, nextRetryAfter = null, lastError = null), i) }
                val store = QueuedActivityStore(db, historyProof)
                val p = pair()
                store.insert(lease, p)
                db.openHelper.writableDatabase.execSQL("UPDATE $table SET `$column`=? WHERE event_id=?", arrayOf(value, p.queue.eventId))
                val before = snapshot(db)
                denied { store.reserve(lease, listOf(p), id(900), 10) }
                check(snapshot(db) == before)
            }
        }
    }

    @Test fun settlementHistoryAndProofFaultsRollbackBeforeScopedQuarantine() {
        val faults = listOf(
            Triple("sync_queue", "retry_count", 1), Triple("sync_queue", "payload", "changed"),
            Triple("sync_queue", "dispatch_claim_id", id(777)), Triple("queued_activity_intents", "event_wire_utf8", byteArrayOf(127)),
            Triple("queued_activity_intents", "intent_sha256", "1".repeat(64)),
            Triple("queued_activity_intents", "farmer_id", id(777)))
        for ((table, column, value) in faults) exercise { db, _, lease ->
            val historyProof = ActivityProofVerifier { q, i -> proof.verifies(q.copy(retryCount = 0), i) }
            val store = QueuedActivityStore(db, historyProof)
            val pairs = listOf(pair(1), pair(2))
            pairs.forEach { store.insert(lease, it) }
            val claimed = store.reserve(lease, pairs, id(900), 10)
            db.openHelper.writableDatabase.execSQL("UPDATE $table SET `$column`=? WHERE event_id=?", arrayOf(value, pairs.last().queue.eventId))
            val queues = db.queuedActivityIntentDao().scanActivityQueue()
            val intents = db.queuedActivityIntentDao().scanIntents()
            denied { store.settle(lease, claimed, pairs.map(::receipt), emptyMap()) }
            val actualQueue = db.queuedActivityIntentDao().scanActivityQueue()
            val actualIntent = db.queuedActivityIntentDao().scanIntents()
            check(actualQueue == queues.mapIndexed { j, q -> q.copy(lastError = if (j == 0 || column == "retry_count")
                "ACTIVITY_UNCERTAIN_HELD" else "ACTIVITY_INTEGRITY_HELD") })
            check(actualIntent.size == 2)
            actualIntent.forEachIndexed { j, i ->
                val expected = if (j == 0 || column == "retry_count") "UNCERTAIN_HELD" else "INTEGRITY_HELD"
                check(i.disposition == expected && i.diagnosticCode == "ACTIVITY_$expected")
                check(i.copy(disposition = intents[j].disposition, diagnosticCode = intents[j].diagnosticCode).sameSnapshot(intents[j]))
            }
        }
    }

    private data class GenericMutation(
        val seed: (SyncQueueEntity) -> SyncQueueEntity = { it },
        val expected: (SyncQueueEntity) -> SyncQueueEntity?,
        val global: Boolean = false,
        val apply: suspend (SyncQueueDao, SyncQueueEntity) -> Unit
    )

    @Test fun everyGenericWriteExcludesTypeLinkAndRetainedIdentityWithPositiveControls() {
        val syncing: (SyncQueueEntity) -> SyncQueueEntity = { it.copy(syncStatus = "SYNCING") }
        val claimed: (SyncQueueEntity) -> SyncQueueEntity = { it.copy(syncStatus = "SYNCING", dispatchReserved = true, dispatchClaimId = id(900)) }
        val failed: (SyncQueueEntity) -> SyncQueueEntity = { it.copy(syncStatus = "FAILED", retryCount = 2, nextRetryAfter = 99, lastError = "old") }
        val synced: (SyncQueueEntity) -> SyncQueueEntity = { it.copy(syncStatus = "SYNCED") }
        val mutations = listOf(
            GenericMutation(expected = { it.copy(payload = "changed") }, apply = { dao, q -> dao.updatePayload(q.eventId, "changed") }),
            GenericMutation(expected = { it.copy(entityId = id(777)) }, apply = { dao, q -> dao.updateEntityId(q.eventId, id(777)) }),
            GenericMutation(expected = { it.copy(syncStatus = "FAILED", lastError = "SYNTHETIC_FAILURE") }, apply = { dao, q -> dao.markFailed(q.eventId, "SYNTHETIC_FAILURE") }),
            GenericMutation(seed = failed, expected = { it.copy(syncStatus = "PENDING", retryCount = 0, nextRetryAfter = null, lastError = null) }, apply = { dao, q -> dao.resetFailedItem(q.eventId) }),
            GenericMutation(seed = { it.copy(nextRetryAfter = 99, lastError = "old") }, expected = { it.copy(nextRetryAfter = null, lastError = null) }, apply = { dao, q -> dao.makePendingRetryReadyNow(q.eventId) }),
            GenericMutation(seed = synced, expected = { it.copy(syncStatus = "PENDING", retryCount = 1, lastError = "SYNTHETIC_UNCERTAIN") }, apply = { dao, q -> dao.resetSyncedItemForUncertainRetry(q.eventId, "SYNTHETIC_UNCERTAIN") }),
            GenericMutation(seed = synced, expected = { null }, global = true, apply = { dao, _ -> dao.cleanupSynced(1000) }),
            GenericMutation(expected = { null }, apply = { dao, q -> dao.deleteByEventId(q.eventId) }),
            GenericMutation(seed = failed, expected = { null }, apply = { dao, q -> dao.deleteOwnedUnreserved(q.eventId, tenant, user) }),
            GenericMutation(seed = { it.copy(syncStatus = "CONFLICTED") }, expected = { null }, apply = { dao, q -> dao.deleteOwnedUnreserved(q.eventId, tenant, user) }),
            GenericMutation(expected = { null }, global = true, apply = { dao, _ -> dao.deleteDynamicSyncTestRows() }),
            GenericMutation(seed = syncing, expected = { it.copy(dispatchReserved = true) }, global = true, apply = { dao, _ -> dao.recoverInterruptedSubmissions() }),
            GenericMutation(seed = syncing, expected = { it.copy(dispatchReserved = true, lastError = "SESSION_REAUTH_REQUIRED") }, global = true, apply = { dao, _ -> check(dao.countDepartingInFlight(tenant, user) == 1); check(dao.holdDepartingInFlight(tenant, user) == 1) }),
            GenericMutation(expected = { it.copy(syncStatus = "SYNCING", dispatchReserved = true, dispatchClaimId = id(900)) }, apply = { dao, q -> dao.claimPendingRow(q.eventId, tenant, user, id(900), 10) }),
            GenericMutation(seed = claimed, expected = { it.copy(syncStatus = "SYNCED") }, apply = { dao, q -> dao.settleClaimedRow(q.eventId, tenant, user, id(900), "SYNCED", null) })
        )
        for (form in 0..2) for (mutation in mutations) exercise { db, _, _ ->
            val p = pair()
            val protected = mutation.seed(p.queue.copy(
                entityType = if (form == 0) " CropActivity " else "FARMER",
                activityIntentId = if (form == 1) p.intent.activityId else null,
                payload = "stale_context_test cycle-token stage-token"))
            val control = mutation.seed(protected.copy(eventId = id(800), entityId = id(801), entityType = "FARMER", activityIntentId = null))
            if (form == 2) db.queuedActivityIntentDao().insertIntent(p.intent)
            db.queuedActivityIntentDao().insertQueue(protected)
            db.queuedActivityIntentDao().insertQueue(control)
            val before = snapshot(db, control.eventId)
            check(before[0].size == 1 && before[1].size == if (form == 2) 1 else 0)
            val dao = db.syncQueueDao()
            mutation.apply(dao, protected)
            check(snapshot(db, control.eventId) == before)
            if (!mutation.global) {
                check(db.queuedActivityIntentDao().queueCollisions(id(999), control.eventId).single() == control)
                mutation.apply(dao, control)
            }
            check(db.queuedActivityIntentDao().queueCollisions(id(999), control.eventId).singleOrNull() == mutation.expected(control))
            check(snapshot(db, control.eventId) == before)
        }
    }

    @Test fun genericBatchTransactionsRollbackPrefixWhenAnActivityIdentityIsIncluded() = exercise { db, _, _ ->
        val p = pair()
        val protected = p.queue.copy(entityType = "FARMER", activityIntentId = null)
        val control = protected.copy(eventId = id(800), entityId = id(801))
        db.queuedActivityIntentDao().insertIntent(p.intent)
        db.queuedActivityIntentDao().insertQueue(protected)
        db.syncQueueDao().enqueue(control)
        val before = snapshot(db)
        var rejected = false
        try { db.syncQueueDao().reserveBatch(listOf(control, protected), tenant, user, id(900), 10) }
        catch (_: QueueClaimMismatch) { rejected = true }
        check(rejected && snapshot(db) == before)
        db.openHelper.writableDatabase.execSQL("UPDATE sync_queue SET sync_status='SYNCING',dispatch_reserved=1,dispatch_claim_id=?", arrayOf(id(900)))
        val claimedBefore = snapshot(db)
        rejected = false
        try { db.syncQueueDao().settleBatch(listOf(control, protected), tenant, user, id(900),
            listOf(control, protected).map { QueueClaimSettlement(it.eventId, QueueClaimOutcome.ACCEPTED) }) }
        catch (_: QueueClaimMismatch) { rejected = true }
        check(rejected && snapshot(db) == claimedBefore)
    }

    @Test fun genericSelectorsExcludeProtectedFormsAndOwnerSummariesRemainPrivate() {
        for (form in 0..2) for (status in listOf("PENDING", "FAILED", "CONFLICTED", "SYNCING", "SYNCED")) exercise { db, _, _ ->
            val p = pair()
            val protected = p.queue.copy(entityType = if (form == 0) " CROP_ACTIVITY " else "FARMER",
                activityIntentId = if (form == 1) p.intent.activityId else null, syncStatus = status,
                payload = "protected-needle cycle-token stage-token")
            val control = protected.copy(eventId = id(800), entityId = id(801), entityType = "FARMER", activityIntentId = null,
                payload = "control-needle cycle-token stage-token")
            if (form == 2) db.queuedActivityIntentDao().insertIntent(p.intent)
            db.queuedActivityIntentDao().insertQueue(protected)
            db.syncQueueDao().enqueue(control.copy(syncStatus = "PENDING"))
            db.openHelper.writableDatabase.execSQL("UPDATE sync_queue SET sync_status=? WHERE event_id=?", arrayOf(status, control.eventId))
            val dao = db.syncQueueDao()
            check(dao.getAllForDependencyCheck() == listOf(control))
            check(dao.getPendingBatch(10) == if (status == "PENDING") listOf(control) else emptyList<SyncQueueEntity>())
            check(dao.countByEventId(protected.eventId) == 0 && dao.countByEventId(control.eventId) == 1)
            check(dao.countByPayloadNeedleAndStatus("protected-needle", status) == 0)
            check(dao.countByPayloadNeedleAndStatus("control-needle", status) == 1)
            check(dao.getLatestByPayloadNeedle("protected-needle") == null && dao.getLatestByPayloadNeedle("control-needle") == control)
            check(dao.getLatestByEntity(protected.entityType, protected.entityId) == null && dao.getLatestByEntity("FARMER", control.entityId) == control)
            check(dao.getLatestCropStageEvent("FARMER", "cycle-token", "stage-token") == control)
            check(dao.getFailedItems() == if (status == "FAILED") listOf(control) else emptyList<SyncQueueEntity>())
            check(dao.getConflicts() == if (status == "CONFLICTED") listOf(control) else emptyList<SyncQueueEntity>())
            check(dao.observePendingCount().first() == if (status == "PENDING") 1 else 0)
            check(dao.observeFailedCount().first() == if (status == "FAILED") 1 else 0)
            check(dao.observeConflictCount().first() == if (status == "CONFLICTED") 1 else 0)
            check(dao.getSyncedCount() == if (status == "SYNCED") 1 else 0)
            check(dao.getOwnerSummary(id(999), user) == OwnerQueueSummary(id(999), user, 0, 0, 0, 0, 0))
            check(dao.getOwnerSummary(tenant, user).held == if (status == "SYNCING") 2 else 1)
        }
    }

    @Test fun genericEnqueueCannotReuseAnIntentEventFromADifferentOwnerOrDisposition() = exercise { db, _, _ ->
        val p = pair()
        db.queuedActivityIntentDao().insertIntent(p.intent.copy(disposition = "SYNCED", acceptedOutcome = "COMMITTED"))
        login(db, id(99))
        val before = snapshot(db)
        val incoming = p.queue.copy(entityType = "FARMER", activityIntentId = null, originUserId = id(99))
        var rejected = false
        try { db.syncQueueDao().enqueue(incoming) } catch (_: IllegalStateException) { rejected = true }
        check(rejected && snapshot(db) == before)
        val control = incoming.copy(eventId = id(800), entityId = id(801))
        db.syncQueueDao().enqueue(control)
        check(db.syncQueueDao().getPendingBatch(10) == listOf(control))
        check(snapshot(db, control.eventId) == before)
    }

    @Test fun malformedAndOwnerlessPairsRetainEveryColumnExceptExplicitIntegrityHoldFields() {
        for (kind in 0..7) exercise { db, _, _ ->
            val p = pair()
            val intent = when (kind) {
                0 -> null
                5 -> p.intent.copy(disposition = "unsupported", dispatchClaimId = id(900))
                6 -> p.intent.copy(disposition = "SYNCED", dispatchClaimId = id(900), acceptedOutcome = "unsupported")
                else -> p.intent
            }
            val queue = when (kind) {
                0 -> p.queue.copy(originTenantId = null, originUserId = null)
                1 -> null
                2 -> p.queue.copy(activityIntentId = id(777))
                3 -> p.queue.copy(originUserId = id(99))
                4 -> p.queue.copy(syncStatus = "SYNCING", dispatchReserved = true, dispatchClaimId = id(900))
                6 -> p.queue.copy(syncStatus = "SYNCED", dispatchClaimId = id(900))
                7 -> p.queue.copy(entityType = "FARMER", activityIntentId = null)
                else -> p.queue
            }
            intent?.let { db.queuedActivityIntentDao().insertIntent(it) }
            queue?.let { db.queuedActivityIntentDao().insertQueue(it) }
            db.withTransaction { QuarantineQueuedActivities.run(db.queuedActivityIntentDao(), proof) }
            val intents = db.queuedActivityIntentDao().scanIntents()
            val queues = db.queuedActivityIntentDao().scanActivityQueue()
            check(intents.size == if (intent == null) 0 else 1)
            check(queues.size == if (queue == null) 0 else 1)
            if (intent != null) {
                val held = intents.single()
                check(held.disposition == "INTEGRITY_HELD" && held.diagnosticCode == "ACTIVITY_INTEGRITY_HELD")
                check(held.copy(disposition = intent.disposition, diagnosticCode = intent.diagnosticCode).sameSnapshot(intent))
            }
            if (queue != null) check(queues.single() == queue.copy(
                dispatchReserved = queue.dispatchReserved || queue.syncStatus != "SYNCED", lastError = "ACTIVITY_INTEGRITY_HELD"))
            if (kind == 0) check(db.syncQueueDao().getOwnerSummary(tenant, user).held == 0)
            val heldSnapshot = snapshot(db)
            db.withTransaction { QuarantineQueuedActivities.run(db.queuedActivityIntentDao(), proof) }
            check(snapshot(db) == heldSnapshot && db.syncQueueDao().getPendingBatch(10).isEmpty())
        }
    }

    @Test fun holdFailurePreservesPrimaryRejectionAndLeavesOriginalReservationDurable() = exercise { db, store, lease ->
        val p = pair()
        store.insert(lease, p)
        val claimed = store.reserve(lease, listOf(p), id(900), 10)
        val before = snapshot(db)
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER ignore_settlement BEFORE UPDATE OF sync_status ON sync_queue
            WHEN NEW.sync_status='SYNCED' BEGIN SELECT RAISE(IGNORE); END""")
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER ignore_quarantine BEFORE UPDATE OF diagnostic_code ON queued_activity_intents
            WHEN NEW.disposition='UNCERTAIN_HELD' BEGIN SELECT RAISE(IGNORE); END""")
        val failure = try { store.settle(lease, claimed, listOf(receipt(p)), emptyMap()); null }
            catch (e: ActivityStorageRejected) { e }
        check(failure != null && failure.message == "ACTIVITY_STORAGE_REJECTED" &&
            failure.suppressed.map { it.message } == listOf("ACTIVITY_POST_ROLLBACK_HOLD_FAILED"))
        check(snapshot(db) == before)
        check(db.queuedActivityIntentDao().scanActivityQueue().single().dispatchReserved)
    }

    @Test fun duplicateBatchMembersAndReusedClaimsAreRejectedWithoutPartialReservation() = exercise { db, store, lease ->
        val p = pair()
        val other = pair(2)
        store.insert(lease, p)
        store.insert(lease, other)
        val before = snapshot(db)
        denied { store.reserve(lease, listOf(p, p), id(900), 10) }
        denied { store.reserve(lease, listOf(p), "not-a-claim-uuid", 10) }
        check(snapshot(db) == before)
        store.reserve(lease, listOf(p), id(900), 10)
        val after = snapshot(db)
        denied { store.reserve(lease, listOf(other), id(900), 10) }
        check(snapshot(db) == after)
    }

    @Test fun selectionAndBatchReservationHonorRetryLimitsWithoutStrandingAPrefix() = exercise { db, _, lease ->
        val historyProof = ActivityProofVerifier { q, i -> proof.verifies(q.copy(retryCount = 0, nextRetryAfter = null), i) }
        val store = QueuedActivityStore(db, historyProof)
        val pairs = listOf(pair(1), pair(2), pair(3))
        pairs.forEach { store.insert(lease, it) }
        db.openHelper.writableDatabase.execSQL("UPDATE sync_queue SET next_retry_after=99 WHERE event_id=?", arrayOf(pairs[0].queue.eventId))
        db.openHelper.writableDatabase.execSQL("UPDATE sync_queue SET retry_count=10 WHERE event_id=?", arrayOf(pairs[1].queue.eventId))
        check(store.select(lease, 10, 20).map { it.queue.eventId } == listOf(pairs[2].queue.eventId))
        check(store.select(lease, 100, 20).map { it.queue.eventId } == listOf(pairs[0].queue.eventId, pairs[2].queue.eventId))
        check(store.select(lease, 100, 1).map { it.queue.eventId } == listOf(pairs[0].queue.eventId))
        denied { store.select(lease, 100, 0) }
        denied { store.select(lease, 100, 21) }
        val before = snapshot(db)
        val future = ActivityPair(pairs[0].queue.copy(nextRetryAfter = 99), pairs[0].intent)
        val exhausted = ActivityPair(pairs[1].queue.copy(retryCount = 10), pairs[1].intent)
        denied { store.reserve(lease, listOf(pairs[2], future), id(900), 10) }
        check(snapshot(db) == before)
        denied { store.reserve(lease, listOf(pairs[2], exhausted), id(901), 100) }
        check(snapshot(db) == before)
    }

    @Test fun foregroundScheduledAndManualDrainsQuarantineBeforeSelectionAndNeverTransmitActivities() {
        for (mode in 0..2) exercise { db, store, lease ->
            val p = pair()
            store.insert(lease, p)
            val claimed = store.reserve(lease, listOf(p), id(900), 10).single()
            val actual = db.syncQueueDao()
            var selections = 0
            val observed = Proxy.newProxyInstance(SyncQueueDao::class.java.classLoader, arrayOf(SyncQueueDao::class.java)) { _, method, args ->
                if (method.name == "getPendingBatch") {
                    db.openHelper.writableDatabase.query("SELECT disposition FROM queued_activity_intents").use { c ->
                        check(c.moveToFirst() && c.getString(0) == "INTEGRITY_HELD" && !c.moveToNext())
                    }
                    selections++
                }
                try { method.invoke(actual, *(args ?: emptyArray())) }
                catch (e: InvocationTargetException) { throw e.targetException }
            } as SyncQueueDao
            var transportCalls = 0
            val api = Proxy.newProxyInstance(AgriOsApi::class.java.classLoader, arrayOf(AgriOsApi::class.java)) { _, _, _ ->
                transportCalls++
                error("ACTIVITY_TRANSPORT_FORBIDDEN")
            } as AgriOsApi
            val manager = SyncManager(observed, api, diagnostic = {}, authDao = db.authDao())
            when (mode) {
                0 -> manager.processQueue(false)
                1 -> manager.processScheduledQueue {
                    check(db.queuedActivityIntentDao().scanIntents().single().disposition == "INTEGRITY_HELD")
                }
                else -> check(manager.processManualQueue(lease) != null)
            }
            check(selections == 1 && transportCalls == 0)
            check(db.queuedActivityIntentDao().scanActivityQueue() == listOf(claimed.queue.copy(lastError = "ACTIVITY_INTEGRITY_HELD")))
            val held = db.queuedActivityIntentDao().scanIntents().single()
            check(held.copy(disposition = "IN_FLIGHT", diagnosticCode = null).sameSnapshot(claimed.intent))
        }
    }

    @Test fun missingCredentialCannotAuthorizeOwnerReadsOrWritesDespiteAuthenticatedFlag() = exercise { db, store, lease ->
        val p = pair()
        store.insert(lease, p)
        val control = p.queue.copy(eventId = id(800), entityId = id(801), entityType = "FARMER", activityIntentId = null)
        db.syncQueueDao().enqueue(control)
        db.openHelper.writableDatabase.execSQL("UPDATE auth_state SET jwt=NULL WHERE id=1")
        val before = snapshot(db)
        val dao = db.syncQueueDao()
        check(dao.getOwnerSummary(tenant, user) == OwnerQueueSummary(tenant, user, 0, 0, 0, 0, 0))
        check(dao.getAllForDependencyCheck().isEmpty() && dao.getPendingBatch(10).isEmpty())
        check(dao.countByEventId(control.eventId) == 0 && dao.deleteByEventId(control.eventId) == 0)
        denied { store.select(lease, 10, 20) }
        var rejected = false
        try { dao.enqueue(control.copy(eventId = id(801))) } catch (_: IllegalStateException) { rejected = true }
        check(rejected && snapshot(db) == before)
    }

    @Test fun aWrongLinkCannotHideASecondIntentEventFromOwnerHeldAccounting() = exercise { db, _, _ ->
        val first = pair(1)
        val second = pair(2)
        db.queuedActivityIntentDao().insertIntent(first.intent)
        db.queuedActivityIntentDao().insertIntent(second.intent)
        db.queuedActivityIntentDao().insertQueue(first.queue.copy(activityIntentId = second.intent.activityId))
        db.quarantineQueuedActivities()
        check(db.queuedActivityIntentDao().scanIntents().size == 2)
        check(db.syncQueueDao().getOwnerSummary(tenant, user) == OwnerQueueSummary(tenant, user, 0, 0, 0, 2, 0))
    }
}
