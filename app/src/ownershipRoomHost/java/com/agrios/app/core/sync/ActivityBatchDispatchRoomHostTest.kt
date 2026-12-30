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
