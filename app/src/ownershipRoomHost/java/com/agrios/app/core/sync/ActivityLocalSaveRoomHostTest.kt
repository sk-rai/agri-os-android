package com.agrios.app.core.sync

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.repository.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class ActivityLocalSaveRoomHostTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun principal(user: String = id(11), tenant: String = id(10)) = AuthStateEntity(jwt = "synthetic-local-save-session",
        deviceKey = null, userId = user, tenantId = tenant, role = "FARMER", mobileNumber = null, isAuthenticated = true)
    private suspend fun login(db: AppDatabase, fresh: AuthStateEntity = principal()): QueueDispatchLease {
        val c = db.sessionExpiry; check(c.completeAuthentication(c.beginAuthentication(), fresh))
        return QueueDispatchLease(c, checkNotNull(c.requestLease()))
    }
    private fun exercise(body: suspend (AppDatabase, QueuedActivityStore, QueueDispatchLease) -> Unit) = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication(); check(app.javaClass == Application::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try { body(db, QueuedActivityStore(db, ActivityWirePreparation().verifier()), login(db)) } finally { db.close() }
    }
    private suspend fun command(db: AppDatabase, store: QueuedActivityStore, lease: QueueDispatchLease, n: Int = 1,
        persistence: ActivityLocalPersistence = ActivityLocalRoomPersistence(store), notification: ActivityLocalNotification? = null,
        fields: Map<String, String?> = mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17", "notes" to "local note", "quantity" to "1.00"),
        phase: suspend (ActivityLocalPhase) -> Unit = {}): ActivityLocalSave {
        var allocated = 0
        val context = ActivityLocalContext(lease, id(12), id(13), id(18), "NURSERY_STAGE", listOf(id(16), id(16), id(17)))
        val authority = ActivityLocalContextAdmission { o, c -> o.coordinator === db.sessionExpiry &&
            o.selected.state.tenantId == id(10) && o.selected.state.userId == id(11) && c.boundTo(o) &&
            c.farmerId == id(12) && c.cycleId == id(13) && c.stageId == id(18) && c.stageCode == "NURSERY_STAGE" &&
            c.dependencies == listOf(id(16), id(16), id(17)) }
        return ActivityLocalSave.prepare(db.sessionExpiry, lease, context, fields, authority, persistence, notification,
            newId = { id(if (++allocated == 1) 100 + n else 200 + n) }, clock = { 1234L }, phase = phase)
    }
    private suspend fun pair(db: AppDatabase, command: ActivityLocalSave): ActivityPair {
        val p = command.snapshot(); val i = p.intent; val dao = db.queuedActivityIntentDao()
        return ActivityPair(dao.capturedQueues(i.tenantId, i.userId, i.activityId, i.eventId).single(),
            dao.capturedIntents(i.tenantId, i.userId, i.activityId, i.eventId).single())
    }
    private suspend fun unrelated(db: AppDatabase): List<List<String>> = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        val tables = sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT IN ('room_master_table','android_metadata','sync_queue','queued_activity_intents') ORDER BY name").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        tables.map { table ->
            check(Regex("[a-z_]+").matches(table))
            val columns = sql.query("PRAGMA table_info(`$table`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            val projection = columns.joinToString(",") { "typeof(`$it`),hex(CAST(`$it` AS BLOB))" }
            sql.query("SELECT $projection FROM `$table`").use { c -> buildList {
                while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "NULL" else c.getString(it) })
            }.sorted() }
        }
    }
    private suspend fun queueSnapshot(db: AppDatabase, excluding: String? = null): List<List<String>> = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        listOf("sync_queue", "queued_activity_intents").map { table ->
            val columns = sql.query("PRAGMA table_info(`$table`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            val projection = columns.joinToString(",") { "typeof(`$it`),hex(CAST(`$it` AS BLOB))" }
            sql.query("SELECT $projection FROM `$table` WHERE event_id IS NOT ?", arrayOf(excluding)).use { c -> buildList {
                while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "NULL" else c.getString(it) })
            }.sorted() }
        }
    }
    private suspend fun cancelled(body: suspend () -> Unit) {
        try { body() } catch (e: CancellationException) { throw e }
        error("EXPECTED_LOCAL_CANCELLATION")
    }
    private suspend fun <T> boundedResult(result: Deferred<T>): T = withTimeout(30000) { result.await() }
    private suspend fun boundedJoin(job: Job) = withTimeout(30000) { job.join() }
    private suspend fun cleanupInterleaving(primary: Throwable?, gates: List<CompletableDeferred<Unit>>, vararg jobs: Job?) =
        withContext(NonCancellable) {
            // Always release our test gates, even when the parent was cancelled or an assertion failed.
            gates.forEach { it.complete(Unit) }
            val started = jobs.filterNotNull()
            started.forEach { it.cancel() }
            try { withTimeout(30000) { started.forEach { it.join() } } }
            catch (_: Throwable) {
                val secondary = IllegalStateException("ACTIVITY_LOCAL_TEST_CLEANUP_FAILED")
                if (primary != null) primary.addSuppressed(secondary) else throw secondary
            }
        }
    private fun requireRepeatFixture(n: Int, original: ActivityPair, actual: ActivityPair) {
        val disposition = when (n) { 1 -> "PENDING"; 2 -> "UNCERTAIN_HELD"; 3 -> "INTEGRITY_HELD"; 4 -> "SYNCED"; else -> error("BAD_FIXTURE_CASE") }
        val status = when (n) { 1, 3 -> "PENDING"; 2 -> "SYNCING"; else -> "SYNCED" }
        val claim = if (n == 2 || n == 4) id(900 + n) else null
        val diagnostic = when (n) { 2 -> "ACTIVITY_UNCERTAIN_HELD"; 3 -> "ACTIVITY_INTEGRITY_HELD"; else -> null }
        val outcome = if (n == 4) "COMMITTED" else null
        val i = actual.intent; val q = actual.queue
        check(i.disposition == disposition && i.dispatchClaimId == claim && i.diagnosticCode == diagnostic && i.acceptedOutcome == outcome) {
            "ACTIVITY_LOCAL_REPEAT_INTENT_PRECONDITION"
        }
        check(q.syncStatus == status && q.dispatchReserved == (n != 1) && q.dispatchClaimId == claim && q.lastError == diagnostic) {
            "ACTIVITY_LOCAL_REPEAT_QUEUE_PRECONDITION"
        }
        check(i.copy(disposition = "PENDING", dispatchClaimId = null, diagnosticCode = null, acceptedOutcome = null).sameSnapshot(original.intent))
        check(q.copy(syncStatus = "PENDING", dispatchReserved = false, dispatchClaimId = null, lastError = null) == original.queue)
        check(ActivityWirePreparation().verifier().verifies(q, i))
    }
    @Test fun atomicLocalSavePreservesUnrelatedDataAndFrozenProofWithoutDispatch() = exercise { db, store, lease ->
        db.queuedActivityIntentDao().insertQueue(com.agrios.app.data.local.entity.SyncQueueEntity(id(998), "PARCEL", id(997), "CREATE", "{}",
            createdAt = 42L, originTenantId = id(50), originUserId = id(51)))
        db.queuedActivityIntentDao().insertQueue(com.agrios.app.data.local.entity.SyncQueueEntity(id(996), "FARMER", id(995), "CREATE", "{}", createdAt = 43L))
        val before = unrelated(db); val queueBefore = queueSnapshot(db); var notices = 0
        val save = command(db, store, lease, notification = ActivityLocalNotification { origin, receipt ->
            check(origin === lease && receipt.kind == ActivityLocalState.SAVED_LOCALLY && !db.inTransaction())
            db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM queued_activity_intents").use { c -> check(c.moveToFirst() && c.getInt(0) == 1) }
            db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM sync_queue").use { c -> check(c.moveToFirst() && c.getInt(0) == 3) }
            notices++
        })
        val result = save.save(); val p = pair(db, save)
        check(result.state == ActivityLocalState.SAVED_LOCALLY && result.notice == ActivityLocalNotice.NOTIFIED && notices == 1)
        check(p.queue == save.snapshot().queue && p.intent.sameSnapshot(save.snapshot().intent))
        check(p.intent.tenantId == id(10) && p.intent.userId == id(11) && p.intent.farmerId == id(12) && p.intent.cropCycleId == id(13))
        check(p.intent.activityId == id(101) && p.intent.eventId == id(201) && p.intent.requestedStageId == id(18) && p.intent.requestedStageCode == "NURSERY_STAGE")
        check(p.queue.createdAt == 1234L && p.queue.dependencyIds == listOf(id(16), id(16), id(17)).joinToString(","))
        // Standalone ASCII contract-reference expectations, not calculated by app preparation or a backend response.
        check(p.intent.eventWireUtf8.size == 1124 && ActivityWirePreparation.sha256(p.intent.eventWireUtf8) ==
            "34dcaaed1b642668ceb5fa98246fa8e311ca2a1ef8ada9eca8a5ae2578c41465")
        check(p.intent.canonicalIntentText.toByteArray(Charsets.UTF_8).size == 2996 && p.intent.intentSha256 ==
            "186fd9ffce666bc7ef070406eb8f3ca82c46c439d353c21f4fb4266822855afe")
        check(ActivityWirePreparation.sha256(p.intent.canonicalIntentText.toByteArray(Charsets.UTF_8)) == p.intent.intentSha256)
        check(p.queue.syncStatus == "PENDING" && !p.queue.dispatchReserved && p.queue.dispatchClaimId == null && p.intent.disposition == "PENDING")
        check(ActivityWirePreparation().verifier().verifies(p.queue, p.intent) && unrelated(db) == before)
        check(queueSnapshot(db, p.queue.eventId) == queueBefore)
        check(save.save() === result && notices == 1)
    }
    @Test fun lateInsertFailureLeavesNeitherPartnerAndExplicitReconciliationReusesIdentity() = exercise { db, store, lease ->
        val before = unrelated(db); var writes = 0
        val real = ActivityLocalRoomPersistence(store)
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p -> writes++; real.insert(o, p) })
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reject_local_queue BEFORE INSERT ON sync_queue
            BEGIN SELECT RAISE(ABORT, 'SYNTHETIC_LOCAL_REJECTION'); END""")
        val unknown = save.save()
        check(unknown.state == ActivityLocalState.OUTCOME_UNCONFIRMED && unknown.receipt == null && writes == 1)
        check(db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
        check(save.save() === unknown && writes == 1 && unrelated(db) == before)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_local_queue")
        val result = save.reconcile(checkNotNull(unknown.retryToken))
        check(result.state == ActivityLocalState.SAVED_LOCALLY && writes == 2 && pair(db, save).intent.sameSnapshot(save.snapshot().intent))
    }
    @Test fun lostLocalReturnReconcilesExactRetainedPairWithoutNotification() = exercise { db, store, lease ->
        val real = ActivityLocalRoomPersistence(store); var writes = 0; var notices = 0
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p ->
            val result = real.insert(o, p); if (++writes == 1) error("synthetic-lost-return"); result
        }, notification = ActivityLocalNotification { _, _ -> notices++ })
        val unknown = save.save(); val retained = pair(db, save)
        check(unknown.state == ActivityLocalState.OUTCOME_UNCONFIRMED && writes == 1 && notices == 0)
        check(save.save() === unknown && writes == 1)
        val result = save.reconcile(checkNotNull(unknown.retryToken))
        val after = pair(db, save)
        check(result.state == ActivityLocalState.ALREADY_RETAINED && writes == 2 && notices == 0 && after.queue == retained.queue && after.intent.sameSnapshot(retained.intent))
    }
    @Test fun concurrentLocalSaveHasOneAtomicPairAndNotificationAfterCommit() = exercise { db, store, lease -> coroutineScope {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val joined = CompletableDeferred<Unit>(); var calls = 0; var notices = 0
        val real = ActivityLocalRoomPersistence(store)
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p ->
            calls++; entered.complete(Unit); release.await(); real.insert(o, p)
        }, notification = ActivityLocalNotification { _, _ -> check(!db.inTransaction()); notices++ },
            phase = { if (it == ActivityLocalPhase.JOINED) joined.complete(Unit) })
        val first = async { save.save() }; entered.await(); val second = async { save.save() }
        try { withTimeout(30000) { joined.await() } } finally { release.complete(Unit) }
        val result = first.await(); check(second.await() === result)
        check(calls == 1 && notices == 1 && result.notice == ActivityLocalNotice.NOTIFIED)
        check(db.queuedActivityIntentDao().scanIntents().size == 1 && db.queuedActivityIntentDao().scanActivityQueue().size == 1)
    } }
    @Test fun staleAccountOrEpochBeforeSaveCannotWriteOrPublish() = exercise { db, store, lease ->
        val save = command(db, store, lease); login(db)
        var rejected = false
        try { save.save() } catch (e: ActivityLocalRejected) { rejected = e.category == ActivityLocalRejection.ORIGIN }
        check(rejected && db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
        val fresh = login(db); val other = command(db, store, fresh); login(db, principal(id(51), id(50)))
        rejected = false
        try { other.save() } catch (e: ActivityLocalRejected) { rejected = e.category == ActivityLocalRejection.ORIGIN }
        check(rejected && db.queuedActivityIntentDao().scanIntents().isEmpty())
    }
    @Test fun accountReplacementAfterCommitSuppressesFeedbackWithoutLosingReceipt() = exercise { db, store, lease ->
        val save = command(db, store, lease); val result = save.save(); var shown = 0
        login(db, principal(id(51), id(50)))
        check(!save.publish(result) { shown++ } && shown == 0 && result.state == ActivityLocalState.SAVED_LOCALLY)
        val retained = pair(db, save)
        check(retained.intent.tenantId == id(10) && retained.intent.userId == id(11) && retained.intent.disposition == "INTEGRITY_HELD")
        check(retained.queue.dispatchReserved && retained.queue.dispatchClaimId == null && retained.intent.dispatchClaimId == null)
    }
    @Test fun exactRepeatsPreservePendingHeldIntegrityAndSyncedPairsWithoutNotification() = exercise { db, store, lease ->
        for (n in 1..4) {
            var notices = 0
            val save = command(db, store, lease, n, notification = ActivityLocalNotification { _, _ -> notices++ })
            val initial = save.snapshot(); check(store.insert(lease, initial))
            if (n in listOf(2, 4)) {
                val claimed = store.reserve(lease, listOf(initial), id(900 + n), 2000)
                val i = initial.intent
                val receipts = if (n == 4) listOf(QueuedActivityStore.Acceptance(i.eventId, i.activityId, "crop_activity", i.activityId, i.intentVersion, i.intentSha256, "COMMITTED")) else emptyList()
                store.settle(lease, claimed, receipts, emptyMap())
            } else if (n == 3) db.withTransaction { QuarantineQueuedActivities.run(db.queuedActivityIntentDao()) }
            val before = pair(db, save)
            requireRepeatFixture(n, initial, before) // Prove the intended starting case, not merely preservation of an arbitrary state.
            val allBefore = queueSnapshot(db); val result = save.save(); val after = pair(db, save)
            requireRepeatFixture(n, initial, after)
            check(result.state == ActivityLocalState.ALREADY_RETAINED && result.notice == ActivityLocalNotice.NOT_APPLICABLE && notices == 0)
            check(before.queue == after.queue && before.intent.sameSnapshot(after.intent) && queueSnapshot(db) == allBefore)
        }
    }
    @Test fun changedCollisionIsPrivateUnconfirmedAndCannotReplaceExistingContent() = exercise { db, store, lease ->
        val first = command(db, store, lease); first.save(); val before = pair(db, first)
        val changed = command(db, store, lease, fields = mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17", "notes" to "changed"))
        val failed = changed.save(); val after = pair(db, first)
        check(failed.state == ActivityLocalState.OUTCOME_UNCONFIRMED && failed.receipt == null && failed.reason == ActivityLocalReason.LOCAL_SAVE_OUTCOME_UNCONFIRMED)
        check(before.queue == after.queue && before.intent.sameSnapshot(after.intent))
        check(changed.save() === failed)
    }
    @Test fun cancellationBeforeProtectedAdmissionWritesNothingAndDoesNotStrandWaiters() = exercise { db, store, lease -> coroutineScope {
        val registered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val joined = CompletableDeferred<Unit>()
        val save = command(db, store, lease, phase = {
            if (it == ActivityLocalPhase.REGISTERED) { registered.complete(Unit); release.await() }
            if (it == ActivityLocalPhase.JOINED) joined.complete(Unit)
        })
        val leader = launch { cancelled { save.save() } }; registered.await()
        val waiter = async { save.save() }
        try { withTimeout(30000) { joined.await() } } finally { leader.cancel() }
        leader.join()
        val outcome = waiter.await()
        check(leader.isCancelled && outcome.state == ActivityLocalState.ROLLED_BACK && outcome.reason == ActivityLocalReason.NO_WRITE_ADMITTED)
        check(db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
    } }
    @Test fun cancellationAfterAdmissionWhileWaitingForSessionMutexMayCommit() = exercise { db, store, lease -> coroutineScope {
        val admitted = CompletableDeferred<Unit>(); val startInsert = CompletableDeferred<Unit>()
        val sessionHeld = CompletableDeferred<Unit>(); val releaseSession = CompletableDeferred<Unit>()
        val persistenceEntered = CompletableDeferred<Pair<QueueDispatchLease, ActivityPair>>()
        val calls = AtomicInteger(); val real = ActivityLocalRoomPersistence(store)
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p ->
            calls.incrementAndGet()
            persistenceEntered.complete(o to ActivityPair(p.queue, p.intent))
            real.insert(o, p) // No intervening test gate: immediately attempts the store's held session mutex.
        }, phase = { if (it == ActivityLocalPhase.PROTECTED) { admitted.complete(Unit); withTimeout(30000) { startInsert.await() } } })
        var leader: Job? = null; var blocker: Job? = null; var primary: Throwable? = null
        try {
            val running = launch { cancelled { save.save() } }; leader = running
            boundedResult(admitted)
            val holding = launch {
                check(db.sessionExpiry.withCurrentLease(lease.selected) {
                    sessionHeld.complete(Unit); withTimeout(30000) { releaseSession.await() }; true
                } == true)
            }
            blocker = holding; boundedResult(sessionHeld)
            startInsert.complete(Unit)
            val entered = boundedResult(persistenceEntered) // Must precede caller cancellation and releasing the session lock.
            val frozen = save.snapshot()
            check(entered.first === lease && entered.second.queue == frozen.queue && entered.second.intent.sameSnapshot(frozen.intent))
            check(calls.get() == 1 && !running.isCompleted && save.state == ActivityLocalState.SAVING)
            check(db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
            running.cancel()
            releaseSession.complete(Unit)
            boundedJoin(holding); boundedJoin(running)
            val result = withTimeout(30000) { save.save() }
            check(running.isCancelled && result.state == ActivityLocalState.SAVED_LOCALLY && result.receipt === save.retainedReceipt())
            check(result.reason == ActivityLocalReason.NONE && result.notice == ActivityLocalNotice.NOT_INSTALLED && result.retryToken == null && calls.get() == 1)
            val retained = pair(db, save)
            check(retained.queue == frozen.queue && retained.intent.sameSnapshot(frozen.intent))
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally { cleanupInterleaving(primary, listOf(startInsert, releaseSession), leader, blocker) }
    } }
    @Test fun replacementQueuedBeforeStoreSessionAdmissionRejectsOriginalOwnerWrite() = exercise { db, store, lease -> coroutineScope {
        val admitted = CompletableDeferred<Unit>(); val insert = CompletableDeferred<Unit>()
        val sessionHeld = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val replacementRequested = CompletableDeferred<Unit>()
        val persistenceEntered = CompletableDeferred<Pair<QueueDispatchLease, ActivityPair>>()
        val calls = AtomicInteger(); val real = ActivityLocalRoomPersistence(store)
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p ->
            calls.incrementAndGet()
            persistenceEntered.complete(o to ActivityPair(p.queue, p.intent))
            real.insert(o, p)
        }, phase = { if (it == ActivityLocalPhase.PROTECTED) { admitted.complete(Unit); withTimeout(30000) { insert.await() } } })
        val pendingAuth = db.sessionExpiry.beginAuthentication()
        var leader: Job? = null; var blocker: Job? = null; var replacing: Job? = null; var primary: Throwable? = null
        try {
            val running = async { save.save() }; leader = running
            boundedResult(admitted)
            val holding = launch {
                check(db.sessionExpiry.withCurrentLease(lease.selected) {
                    sessionHeld.complete(Unit); withTimeout(30000) { release.await() }; true
                } == true)
            }
            blocker = holding; boundedResult(sessionHeld)
            // In the unchanged coordinator this UNDISPATCHED call reaches its one mutex acquisition
            // before returning; the replacement is queued before persistence is allowed to enter.
            val replacement = async(start = CoroutineStart.UNDISPATCHED) {
                replacementRequested.complete(Unit)
                db.sessionExpiry.completeAuthentication(pendingAuth, principal(id(51), id(50)))
            }
            replacing = replacement; boundedResult(replacementRequested)
            check(!replacement.isCompleted)
            insert.complete(Unit)
            val entered = boundedResult(persistenceEntered) // Witness before release: no test-only pause stands in for store entry.
            val frozen = save.snapshot()
            check(entered.first === lease && entered.second.queue == frozen.queue && entered.second.intent.sameSnapshot(frozen.intent))
            check(calls.get() == 1 && !running.isCompleted && !replacement.isCompleted && save.state == ActivityLocalState.SAVING)
            check(db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
            release.complete(Unit)
            boundedJoin(holding); check(boundedResult(replacement))
            val result = boundedResult(running)
            check(result.state == ActivityLocalState.OUTCOME_UNCONFIRMED && result.receipt == null && result.retryToken != null)
            check(result.reason == ActivityLocalReason.LOCAL_SAVE_OUTCOME_UNCONFIRMED && result.notice == ActivityLocalNotice.NOT_APPLICABLE && calls.get() == 1)
            check(db.authDao().getAuthState() == principal(id(51), id(50)))
            check(!db.sessionExpiry.isCurrentLease(lease.selected))
            check(db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
            var shown = 0; check(!save.publish(result) { shown++ } && shown == 0 && calls.get() == 1)
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally { cleanupInterleaving(primary, listOf(insert, release), leader, blocker, replacing) }
    } }
    @Test fun cancellingNotificationAfterCommitPreservesSavedPairAndPropagates() = exercise { db, store, lease -> coroutineScope {
        var notices = 0; var calls = 0; val real = ActivityLocalRoomPersistence(store)
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p -> calls++; real.insert(o, p) },
            notification = ActivityLocalNotification { _, _ -> notices++; throw CancellationException("synthetic") })
        val job = launch { cancelled { save.save() } }; job.join()
        val retained = save.save(); check(job.isCancelled && retained.state == ActivityLocalState.SAVED_LOCALLY && retained.notice == ActivityLocalNotice.CANCELLED)
        check(calls == 1 && notices == 1 && pair(db, save).intent.sameSnapshot(save.snapshot().intent))
    } }
}
