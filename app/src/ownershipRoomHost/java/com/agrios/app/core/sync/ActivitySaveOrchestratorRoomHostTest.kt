package com.agrios.app.core.sync

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.local.entity.SyncQueueEntity
import com.agrios.app.data.remote.api.ActivityContextFakeHttp
import com.agrios.app.data.repository.*
import java.util.concurrent.atomic.AtomicInteger
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
class ActivitySaveOrchestratorRoomHostTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun json() = """{"context_version":"crop_activity_context.v1","tenant_id":"${id(10)}","actor_id":"${id(11)}","role":"FARMER","relationship":"SELF","farmer_id":"${id(12)}","crop_cycle_id":"${id(13)}","cycle_status":"ACTIVE","stage_instance_id":"${id(18)}","stage_code":"NURSERY_STAGE","stage_status":"ACTIVE"}"""
    private inner class Fixture(val db: AppDatabase) {
        val c = db.sessionExpiry
        val store = QueuedActivityStore(db, ActivityWirePreparation().verifier())
        val real = ActivityLocalRoomPersistence(store)
        lateinit var origin: QueueDispatchLease
        lateinit var controller: ActivitySaveOrchestrator
        val requests = AtomicInteger(); val ids = AtomicInteger(); val calls = AtomicInteger(); val notices = AtomicInteger()
        val tickets = mutableListOf<ActivitySaveTicket>()
        var status = 200
        val unrelated = SyncQueueEntity(eventId = id(9000), entityType = "PARCEL", entityId = id(9001),
            operation = "UPDATE", payload = "{\"marker\":\"synthetic-unrelated\"}", createdAt = 12L,
            originTenantId = id(10), originUserId = id(11), syncStatus = "FAILED", retryCount = 2,
            nextRetryAfter = 12345L, lastError = "SYNTHETIC_UNRELATED")
        lateinit var unrelatedBefore: List<String>
        var phase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> }
        var insert: suspend (QueueDispatchLease, ActivityPair) -> ActivityLocalInsert = { o, p -> real.insert(o, p) }
        suspend fun login(user: String = id(11)) {
            check(c.completeAuthentication(c.beginAuthentication(), AuthStateEntity(jwt = "synthetic-orchestrator-room", deviceKey = null,
                userId = user, tenantId = id(10), role = "FARMER", mobileNumber = null, isAuthenticated = true)))
        }
        suspend fun open() {
            login(); origin = QueueDispatchLease(c, checkNotNull(c.requestLease()))
            db.syncQueueDao().enqueue(unrelated)
            check(db.syncQueueDao().getLatestByEntity("PARCEL", id(9001)) == unrelated)
            unrelatedBefore = unrelatedRow(db)
            controller = ActivitySaveOrchestrator.fake(db.authDao(), c, origin, ActivityContextFakeHttp { req ->
                requests.incrementAndGet(); check(req.method == "GET")
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("synthetic").body(json().toResponseBody()).build()
            }, ActivityLocalPersistence { o, p -> calls.incrementAndGet(); insert(o, p) }, ActivityLocalNotification { _, _ -> notices.incrementAndGet() },
                ids = { id(100 + ids.incrementAndGet()) }, wallClock = { 1234L }, phase = { p, a -> phase(p, a) })
        }
        fun start() = controller.start(ActivitySaveDraft(id(13), id(18), id(12), mapOf("activity_type" to "OTHER",
            "activity_date" to "2026-11-17", "notes" to "local note"))).also { tickets.add(it) }
        fun follow(a: ActivitySaveAuthority) = controller.follow(a).also { tickets.add(it) }
        suspend fun done(t: ActivitySaveTicket): ActivitySaveResult = withTimeout(30000) { val r = t.await(); controller.awaitWorker(t); r }
        fun frozen() = checkNotNull(controller.frozenForTest())
        suspend fun pair(): ActivityPair {
            val i = frozen().intent; val dao = db.queuedActivityIntentDao()
            return ActivityPair(dao.capturedQueues(i.tenantId, i.userId, i.activityId, i.eventId).single(),
                dao.capturedIntents(i.tenantId, i.userId, i.activityId, i.eventId).single())
        }
        suspend fun dispose() {
            controller.close()
            withContext(NonCancellable) { withTimeout(30000) { tickets.forEach { controller.awaitWorker(it) } } }
        }
    }
    private suspend fun fixture(block: suspend (Fixture) -> Unit) {
        val app: Application = RuntimeEnvironment.getApplication(); check(app.javaClass == Application::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val f = Fixture(db)
        try { f.open(); try { block(f) } finally {
            try { f.dispose() } finally { check(unrelatedRow(db) == f.unrelatedBefore) }
        } } finally { db.close() }
    }
    private fun exercise(block: suspend (Fixture) -> Unit) = runBlocking { fixture(block) }
    private suspend fun snapshot(db: AppDatabase, unrelated: Boolean = false): List<List<String>> = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        val tables = sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name").use { c ->
            buildList { while (c.moveToNext()) { val name = c.getString(0)
                if (!unrelated || name !in setOf("sync_queue", "queued_activity_intents")) add(name) } }
        }
        tables.map { table ->
            check(Regex("[A-Za-z_][A-Za-z_0-9]*").matches(table))
            val cols = sql.query("PRAGMA table_info(`$table`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            check(cols.all { Regex("[A-Za-z_][A-Za-z_0-9]*").matches(it) })
            val projection = cols.joinToString(",") { "typeof(`$it`),hex(CAST(`$it` AS BLOB))" }
            sql.query("SELECT $projection FROM `$table`").use { c -> buildList { while (c.moveToNext())
                add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "NULL" else c.getString(it) }) }.sorted() }
        }
    }
    private suspend fun unrelatedRow(db: AppDatabase): List<String> = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        val cols = sql.query("PRAGMA table_info(`sync_queue`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
        check(cols.all { Regex("[A-Za-z_][A-Za-z_0-9]*").matches(it) })
        val projection = cols.joinToString(",") { "typeof(`$it`),hex(CAST(`$it` AS BLOB))" }
        sql.query("SELECT $projection FROM `sync_queue` WHERE event_id=?", arrayOf(id(9000))).use { c ->
            check(c.count == 1 && c.moveToFirst())
            (0 until c.columnCount).map { if (c.isNull(it)) "NULL" else c.getString(it) }
        }
    }
    private fun exact(p: ActivityPair) {
        val i = p.intent
        check(i.tenantId == id(10) && i.userId == id(11) && i.farmerId == id(12) && i.cropCycleId == id(13) &&
            i.requestedStageId == id(18) && i.requestedStageCode == "NURSERY_STAGE" && p.queue.dependencyIds == null)
        val event = JsonParser.parseString(String(i.eventWireUtf8, Charsets.UTF_8)).asJsonObject
        check(event.getAsJsonArray("dependency_ids").size() == 0)
        val payload = event.getAsJsonObject("payload")
        for ((key, value) in mapOf("farmer_id" to id(12), "crop_cycle_id" to id(13), "requested_stage_id" to id(18), "requested_stage_code" to "NURSERY_STAGE"))
            check(payload.get(key).asString == value)
        check(JsonParser.parseString(p.queue.payload) == payload && ActivityWirePreparation().verifier().verifies(p.queue, i))
    }
    private fun same(a: ActivityPair, b: ActivityPair) { check(a.queue == b.queue && a.intent.sameSnapshot(b.intent)) }
    private suspend fun denied(block: suspend () -> Unit) {
        var yes = false; try { block() } catch (_: ActivitySaveRejected) { yes = true }; check(yes)
    }
    @Test fun fullPipelinePersistsExactPairAndLeavesUnrelatedTablesUnchanged() = exercise { f ->
        val before = snapshot(f.db, true); val t = f.start(); val r = f.done(t); val p = f.pair()
        check(r.disposition == ActivitySaveDisposition.SAVED_LOCALLY && p.intent.disposition == "PENDING" && p.queue.syncStatus == "PENDING")
        check(!p.queue.dispatchReserved && p.queue.dispatchClaimId == null && p.intent.dispatchClaimId == null)
        exact(p); same(p, f.frozen()); check(snapshot(f.db, true) == before)
        check(f.requests.get() == 1 && f.ids.get() == 2 && f.calls.get() == 1 && f.notices.get() == 1)
        check(f.controller.feedback(f.origin) == ActivitySaveFeedback.SAVED_PENDING_NOT_CONFIRMED)
    }
    @Test fun issuanceAndPreparationDoNotCreateBusinessRows() = exercise { f ->
        val before = snapshot(f.db)
        f.phase = { p, _ -> if (p == ActivitySavePhase.AFTER_GRANT || p == ActivitySavePhase.AFTER_PREPARE) check(snapshot(f.db) == before) }
        check(f.done(f.start()).disposition == ActivitySaveDisposition.SAVED_LOCALLY)
    }
    @Test fun contextDenialCannotInsertOrStartAnotherRead() = exercise { f ->
        val before = snapshot(f.db); f.status = 404; val t = f.start()
        check(f.done(t).disposition == ActivitySaveDisposition.NO_COMMAND && snapshot(f.db) == before)
        check(f.calls.get() == 0 && f.ids.get() == 0 && f.notices.get() == 0 && f.start() === t)
    }
    @Test fun preparedCancellationResumesWithoutNewReadOrIds() = exercise { f ->
        val before = snapshot(f.db)
        f.phase = { p, _ -> if (p == ActivitySavePhase.AFTER_PREPARE) throw CancellationException("synthetic") }
        val t = f.start(); val r = f.done(t); val frozen = f.frozen()
        check(f.controller.workerCancelled(t) && r.disposition == ActivitySaveDisposition.PREPARED_NOT_SAVED && snapshot(f.db) == before)
        f.phase = { _, _ -> }; val a = f.controller.authorize(r, ActivitySaveAction.RESUME)
        check(f.done(f.follow(a)).disposition == ActivitySaveDisposition.SAVED_LOCALLY)
        same(frozen, f.pair()); check(f.requests.get() == 1 && f.ids.get() == 2 && f.notices.get() == 1)
    }
    private class RolledBack : Exception()
    @Test fun actualRollbackRequiresExplicitRetryAndPreservesIdentity() = exercise { f ->
        val before = snapshot(f.db)
        f.insert = { _, p ->
            try { f.db.withTransaction { f.db.queuedActivityIntentDao().insertIntent(p.intent); throw RolledBack() } }
            catch (_: RolledBack) { ActivityLocalInsert.DEFINITELY_ROLLED_BACK }
        }
        val t = f.start(); val r = f.done(t); val frozen = f.frozen()
        check(r.disposition == ActivitySaveDisposition.ROLLED_BACK && snapshot(f.db) == before && f.calls.get() == 1)
        check(f.start() === t)
        f.insert = { o, p -> f.real.insert(o, p) }
        val a = f.controller.authorize(r, ActivitySaveAction.RETRY)
        check(f.done(f.follow(a)).disposition == ActivitySaveDisposition.SAVED_LOCALLY)
        same(frozen, f.pair()); check(f.requests.get() == 1 && f.ids.get() == 2 && f.calls.get() == 2)
    }
    @Test fun committedButUnconfirmedSurvivesCancelledAndRolledBackReconciliation() = exercise { f ->
        f.insert = { o, p -> check(f.real.insert(o, p) == ActivityLocalInsert.INSERTED); ActivityLocalInsert.UNCONFIRMED }
        val initial = f.done(f.start()); val original = f.pair(); val before = snapshot(f.db)
        exact(original); check(initial.disposition == ActivitySaveDisposition.OUTCOME_UNCONFIRMED && f.notices.get() == 0)
        f.phase = { p, a -> if (a == ActivitySaveAction.RECONCILE && p == ActivitySavePhase.REGISTERED) throw CancellationException("synthetic") }
        val first = f.follow(f.controller.authorize(initial, ActivitySaveAction.RECONCILE)); val cancelled = f.done(first)
        check(f.controller.workerCancelled(first) && cancelled.latestCoreState == ActivityLocalState.ROLLED_BACK && cancelled.disposition == ActivitySaveDisposition.OUTCOME_UNCONFIRMED)
        same(original, f.pair()); check(snapshot(f.db) == before && f.calls.get() == 1)
        f.phase = { _, _ -> }
        f.insert = { _, _ ->
            try { f.db.withTransaction { throw RolledBack() } } catch (_: RolledBack) { ActivityLocalInsert.DEFINITELY_ROLLED_BACK }
        }
        val rollback = f.done(f.follow(f.controller.authorize(cancelled, ActivitySaveAction.RECONCILE)))
        check(rollback.latestCoreState == ActivityLocalState.ROLLED_BACK && rollback.disposition == ActivitySaveDisposition.OUTCOME_UNCONFIRMED)
        check(f.controller.feedback(f.origin) == ActivitySaveFeedback.UNCONFIRMED_DO_NOT_REPLACE && snapshot(f.db) == before)
        f.insert = { o, p -> f.real.insert(o, p) }
        val retained = f.done(f.follow(f.controller.authorize(rollback, ActivitySaveAction.RECONCILE)))
        check(retained.disposition == ActivitySaveDisposition.ALREADY_RETAINED && f.controller.feedback(f.origin) == ActivitySaveFeedback.ALREADY_LOCAL_STATUS_UNKNOWN)
        same(original, f.pair()); check(snapshot(f.db) == before)
        check(f.calls.get() == 3 && f.notices.get() == 0 && f.ids.get() == 2 && f.requests.get() == 1)
    }
    @Test fun uncertaintyWithoutOriginalCommitCanResolveByInsertion() = exercise { f ->
        val before = snapshot(f.db); f.insert = { _, _ -> ActivityLocalInsert.UNCONFIRMED }
        val initial = f.done(f.start()); check(snapshot(f.db) == before)
        f.insert = { o, p -> f.real.insert(o, p) }
        val r = f.done(f.follow(f.controller.authorize(initial, ActivitySaveAction.RECONCILE)))
        check(r.disposition == ActivitySaveDisposition.SAVED_LOCALLY && f.notices.get() == 1)
        exact(f.pair()); same(f.frozen(), f.pair()); check(f.ids.get() == 2 && f.requests.get() == 1)
    }
    @Test fun cancelledSessionMutexWaitCanStillCommitWithoutStaleFeedback() = exercise { f -> coroutineScope {
        val protected = CompletableDeferred<Unit>(); val continueSave = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val persistence = CompletableDeferred<Unit>()
        f.phase = { p, _ -> if (p == ActivitySavePhase.PROTECTED) { protected.complete(Unit); withTimeout(10000) { continueSave.await() } } }
        f.insert = { o, p -> persistence.complete(Unit); f.real.insert(o, p) }
        val t = f.start(); var holder: Deferred<Boolean?>? = null
        try {
            withTimeout(10000) { protected.await() }
            holder = async { f.c.withCurrentLease(f.origin.selected) { held.complete(Unit); withTimeout(10000) { release.await() }; true } }
            withTimeout(10000) { held.await() }; continueSave.complete(Unit)
            withTimeout(10000) { persistence.await() }
            check(f.db.queuedActivityIntentDao().scanIntents().isEmpty() && f.calls.get() == 1)
            f.controller.cancel(t); release.complete(Unit); withTimeout(10000) { checkNotNull(holder).await() }
            val r = f.done(t); check(r.disposition == ActivitySaveDisposition.SAVED_LOCALLY && f.controller.workerCancelled(t))
            exact(f.pair()); check(f.notices.get() == 1 && f.controller.feedback(f.origin) == null)
        } finally { continueSave.complete(Unit); release.complete(Unit); withContext(NonCancellable) { withTimeout(30000) { holder?.join() } } }
    } }
    @Test fun accountChangeBeforePrepareAndBeforeSaveDoesNotAdoptNewOwner() = runBlocking {
        for (boundary in listOf(ActivitySavePhase.AFTER_GRANT, ActivitySavePhase.AFTER_PREPARE)) fixture { f ->
            f.phase = { p, _ -> if (p == boundary) f.login(id(99)) }
            val r = f.done(f.start()); check(r.disposition in setOf(ActivitySaveDisposition.NO_COMMAND, ActivitySaveDisposition.PREPARED_NOT_SAVED))
            check(f.db.queuedActivityIntentDao().scanIntents().isEmpty() && f.db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
            check(f.calls.get() == 0 && f.notices.get() == 0 && f.controller.feedback(f.origin) == null)
            denied { f.controller.authorize(r, if (boundary == ActivitySavePhase.AFTER_PREPARE) ActivitySaveAction.RESUME else ActivitySaveAction.RESTART) }
        }
    }
    @Test fun exactRetainedPendingHeldIntegrityAndSyncedRemainUnchanged() = runBlocking {
        for (variant in 1..4) fixture { f ->
            var before: List<List<String>>? = null
            f.phase = { phase, _ -> if (phase == ActivitySavePhase.AFTER_PREPARE) {
                val p = f.frozen(); check(f.store.insert(f.origin, p))
                if (variant == 2 || variant == 4) {
                    val claimed = f.store.reserve(f.origin, listOf(p), id(900 + variant), 2000)
                    val i = p.intent
                    val accepted = if (variant == 4) listOf(QueuedActivityStore.Acceptance(i.eventId, i.activityId,
                        "crop_activity", i.activityId, i.intentVersion, i.intentSha256, "COMMITTED")) else emptyList()
                    f.store.settle(f.origin, claimed, accepted, emptyMap())
                } else if (variant == 3) f.db.withTransaction { QuarantineQueuedActivities.run(f.db.queuedActivityIntentDao()) }
                val retained = f.pair(); exact(retained)
                val expected = listOf("PENDING", "UNCERTAIN_HELD", "INTEGRITY_HELD", "SYNCED")[variant - 1]
                val status = listOf("PENDING", "SYNCING", "PENDING", "SYNCED")[variant - 1]
                check(retained.intent.disposition == expected && retained.queue.syncStatus == status && retained.queue.dispatchReserved == (variant != 1))
                if (variant == 2 || variant == 4) check(retained.queue.dispatchClaimId == id(900 + variant) && retained.intent.dispatchClaimId == id(900 + variant))
                if (variant == 4) check(retained.intent.acceptedOutcome == "COMMITTED")
                before = snapshot(f.db)
            } }
            val r = f.done(f.start()); check(r.disposition == ActivitySaveDisposition.ALREADY_RETAINED)
            check(snapshot(f.db) == before && f.notices.get() == 0 && f.requests.get() == 1 && f.calls.get() == 1)
            check(f.controller.feedback(f.origin) == ActivitySaveFeedback.ALREADY_LOCAL_STATUS_UNKNOWN)
        }
    }
    @Test fun lateFeedbackCancellationPreservesAlreadyCommittedPair() = exercise { f ->
        f.phase = { p, _ -> if (p == ActivitySavePhase.BEFORE_FEEDBACK) throw CancellationException("synthetic") }
        val t = f.start(); val r = f.done(t); val before = snapshot(f.db)
        check(r.disposition == ActivitySaveDisposition.SAVED_LOCALLY && f.controller.workerCancelled(t))
        exact(f.pair()); check(f.controller.feedback(f.origin) == null && f.notices.get() == 1)
        check(f.done(t) === r && f.start() === t && snapshot(f.db) == before && f.calls.get() == 1)
    }
}
