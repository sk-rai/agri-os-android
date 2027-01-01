package com.agrios.app.core.sync

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.local.entity.SyncQueueEntity
import com.agrios.app.data.remote.api.ActivityContextFakeHttp
import com.agrios.app.data.repository.*
import com.google.gson.JsonParser
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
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
class ActivitySaveProductionRoomHostTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun json() = """{"context_version":"crop_activity_context.v1","tenant_id":"${id(10)}","actor_id":"${id(11)}","role":"FARMER","relationship":"SELF","farmer_id":"${id(12)}","crop_cycle_id":"${id(13)}","cycle_status":"ACTIVE","stage_instance_id":"${id(18)}","stage_code":"NURSERY_STAGE","stage_status":"ACTIVE"}"""
    private inner class Fixture(val db: AppDatabase) {
        val c = db.sessionExpiry
        lateinit var origin: QueueDispatchLease
        lateinit var engine: ActivitySaveEngine
        val allocations = AtomicInteger(); val requests = AtomicInteger()
        var status = 200
        var response = json()
        var body: (() -> ResponseBody)? = null
        var phase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> }
        val tickets = mutableListOf<ActivitySaveTicket>()
        suspend fun login(user: String = id(11)) {
            check(c.completeAuthentication(c.beginAuthentication(), AuthStateEntity(jwt = "synthetic-production-room", deviceKey = null,
                userId = user, tenantId = id(10), role = "FARMER", mobileNumber = null, isAuthenticated = true)))
        }
        suspend fun open() {
            login(); origin = QueueDispatchLease(c, checkNotNull(c.requestLease()))
            db.syncQueueDao().enqueue(SyncQueueEntity(id(9000), "PARCEL", id(9001), "UPDATE", "{\"synthetic\":true}",
                syncStatus = "FAILED", retryCount = 2, createdAt = 1L, originTenantId = id(10), originUserId = id(11)))
            engine = RestrictedActivitySaveFactory.synthetic(db, origin, ActivityContextFakeHttp { request ->
                requests.incrementAndGet()
                check(request.method == "GET" && request.header("Authorization") == "Bearer synthetic-production-room")
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("synthetic")
                    .body(body?.invoke() ?: response.toResponseBody()).build()
            }, phase = { p, a -> phase(p, a) }, ids = { id(100 + allocations.incrementAndGet()) })
        }
        fun input() = ActivitySaveDraft(id(13), id(18), id(12), mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17", "notes" to "local note"))
        fun start() = engine.start(input()).also { tickets.add(it) }
        fun follow(a: ActivitySaveAuthority) = engine.follow(a).also { tickets.add(it) }
        suspend fun done(t: ActivitySaveTicket): ActivitySaveResult = withTimeout(30000) { val r = t.await(); engine.awaitWorker(t); r }
        fun frozen() = checkNotNull(engine.frozenForTest())
        suspend fun pair(): ActivityPair {
            val i = frozen().intent; val dao = db.queuedActivityIntentDao()
            return ActivityPair(dao.capturedQueues(i.tenantId, i.userId, i.activityId, i.eventId).single(),
                dao.capturedIntents(i.tenantId, i.userId, i.activityId, i.eventId).single())
        }
        suspend fun close() { engine.close(); withContext(NonCancellable) { withTimeout(30000) { tickets.forEach { engine.awaitWorker(it) } } } }
    }
    private fun exercise(block: suspend (Fixture) -> Unit) = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication(); check(app.javaClass == Application::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build(); val f = Fixture(db)
        try { f.open(); try { block(f) } finally { f.close() } } finally { db.close() }
    }
    private suspend fun snapshot(db: AppDatabase, unaffected: Boolean = false): List<List<String>> = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        val names = sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name").use { c ->
            buildList { while (c.moveToNext()) { val t = c.getString(0); if (!unaffected || t != "queued_activity_intents") add(t) } }
        }
        names.map { table ->
            check(Regex("[A-Za-z_][A-Za-z_0-9]*").matches(table))
            val columns = sql.query("PRAGMA table_info(`$table`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            check(columns.all { Regex("[A-Za-z_][A-Za-z_0-9]*").matches(it) })
            val projection = columns.joinToString(",") { "typeof(`$it`),hex(CAST(`$it` AS BLOB))" }
            val where = if (unaffected && table == "sync_queue") " WHERE event_id='${id(9000)}'" else ""
            sql.query("SELECT $projection FROM `$table`$where").use { c -> buildList { while (c.moveToNext())
                add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "NULL" else c.getString(it) }) }.sorted() }
        }
    }
    private fun exact(p: ActivityPair) {
        val i = p.intent
        check(i.tenantId == id(10) && i.userId == id(11) && i.farmerId == id(12) && i.cropCycleId == id(13) &&
            i.requestedStageId == id(18) && i.requestedStageCode == "NURSERY_STAGE" && p.queue.dependencyIds == null)
        val event = JsonParser.parseString(String(i.eventWireUtf8, Charsets.UTF_8)).asJsonObject
        check(event.getAsJsonArray("dependency_ids").size() == 0)
        val payload = event.getAsJsonObject("payload")
        for ((k, v) in mapOf("farmer_id" to id(12), "crop_cycle_id" to id(13), "requested_stage_id" to id(18), "requested_stage_code" to "NURSERY_STAGE")) check(payload.get(k).asString == v)
        check(JsonParser.parseString(p.queue.payload) == payload && ActivityWirePreparation().verifier().verifies(p.queue, i))
    }
    private fun independentDigest(p: ActivityPair): String = MessageDigest.getInstance("SHA-256")
        .digest(p.intent.canonicalIntentText.toByteArray(Charsets.UTF_8))
        .joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 255) }
    private fun same(a: ActivityPair, b: ActivityPair) { check(a.queue == b.queue && a.intent.sameSnapshot(b.intent)) }
    @Test fun syntheticRestrictedCompositionUsesRealStoreWithoutScheduling() = exercise { f ->
        val before = snapshot(f.db, true); check(f.requests.get() == 0 && f.allocations.get() == 0)
        val t = f.start(); val r = f.done(t)
        check(r.disposition == ActivitySaveDisposition.SAVED_LOCALLY && f.requests.get() == 1 && f.allocations.get() == 2)
        val p = f.pair(); exact(p); same(p, f.frozen()); check(snapshot(f.db, true) == before)
        check(p.intent.disposition == "PENDING" && p.queue.syncStatus == "PENDING" && !p.queue.dispatchReserved)
        check(f.engine.start(f.input()) === t && f.done(t) === r)
    }
    @Test fun productionAdmissionProbeRejectsBeforeIndependentlyObservedConstruction() = exercise { f ->
        val before = snapshot(f.db)
        val admission = AtomicInteger(); val clients = AtomicInteger(); val calls = AtomicInteger(); val fakeRequests = AtomicInteger()
        var opened: ActivityContextReadSession? = null; var denied = false
        try {
            val s = RestrictedActivitySaveFactory.productionAdmissionProbe(f.db.authDao(), f.c, f.origin,
                ActivityContextFakeHttp { req -> fakeRequests.incrementAndGet()
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("synthetic").body(json().toResponseBody()).build()
                }) { phase -> when (phase) {
                    ActivityReadPhase.PRODUCTION_ADMISSION -> admission.incrementAndGet()
                    ActivityReadPhase.CLIENT_CONSTRUCTED -> clients.incrementAndGet()
                    ActivityReadPhase.CALL_REGISTERED -> calls.incrementAndGet()
                    else -> Unit
                } }
            opened = s
            val raw = s.api.get(id(13), f.origin); raw.body()?.close(); raw.errorBody()?.close()
        } catch (_: RestrictedActivityReadRejected) { denied = true } finally { opened?.close() }
        check(denied && admission.get() == 1 && clients.get() == 0 && calls.get() == 0 && fakeRequests.get() == 0)
        check(snapshot(f.db) == before)
        // Never call uninstalled(): even an origin-admission regression cannot reach a socket in this test.
    }
    @Test fun strictContextFailureCreatesNoPairOrGenericFallback() = exercise { f ->
        f.response = "{}"; val before = snapshot(f.db)
        val t = f.start(); val r = f.done(t)
        check(r.disposition == ActivitySaveDisposition.NO_COMMAND && snapshot(f.db) == before)
        check(f.requests.get() == 1 && f.allocations.get() == 0 && f.engine.start(f.input()) === t)
    }
    @Test fun verifierlessExistingRecoveryHoldsButPreservesNewValidPair() = exercise { f ->
        val unaffected = snapshot(f.db, true); val t = f.start(); val result = f.done(t)
        val initial = f.pair(); exact(initial)
        val digestBefore = independentDigest(initial); check(digestBefore == initial.intent.intentSha256)
        check(initial.intent.disposition == "PENDING" && initial.intent.diagnosticCode == null && initial.intent.dispatchClaimId == null)
        check(initial.queue.syncStatus == "PENDING" && !initial.queue.dispatchReserved && initial.queue.dispatchClaimId == null)
        suspend fun recovery() = QueueSingleFlight.applicationQueue.lockedActivity {
            f.db.sessionExpiry.quarantineActivityQueue()
            f.db.syncQueueDao().recoverInterruptedSubmissions()
        }
        recovery(); val held = f.pair(); exact(held)
        val digestAfter = independentDigest(held); check(digestAfter == held.intent.intentSha256 && digestAfter == digestBefore)
        check(held.intent.disposition == "INTEGRITY_HELD" && held.intent.diagnosticCode == "ACTIVITY_INTEGRITY_HELD" && held.intent.acceptedOutcome == null)
        check(held.queue.syncStatus == "PENDING" && held.queue.dispatchReserved && held.queue.lastError == "ACTIVITY_INTEGRITY_HELD")
        check(held.queue.dispatchClaimId == null && held.intent.dispatchClaimId == null)
        check(held.queue.copy(dispatchReserved = false, lastError = null) == initial.queue)
        check(held.intent.copy(disposition = "PENDING", diagnosticCode = null).sameSnapshot(initial.intent))
        check(held.intent.eventWireUtf8.contentEquals(initial.intent.eventWireUtf8) && held.intent.canonicalIntentText == initial.intent.canonicalIntentText && held.intent.intentSha256 == initial.intent.intentSha256)
        val after = snapshot(f.db); recovery(); same(held, f.pair())
        check(independentDigest(f.pair()) == digestBefore)
        check(snapshot(f.db) == after && snapshot(f.db, true) == unaffected)
        check(f.requests.get() == 1 && f.allocations.get() == 2 && f.done(t) === result)
        check(result.disposition == ActivitySaveDisposition.SAVED_LOCALLY) // Receipt is not current dispatchability.
    }
    @Test fun cancellationAfterPreparationRetainsCommandForExplicitResume() = exercise { f ->
        val before = snapshot(f.db)
        f.phase = { p, _ -> if (p == ActivitySavePhase.AFTER_PREPARE) throw CancellationException("synthetic") }
        val t = f.start(); val r = f.done(t); val frozen = f.frozen()
        check(f.engine.workerCancelled(t) && r.disposition == ActivitySaveDisposition.PREPARED_NOT_SAVED && snapshot(f.db) == before)
        f.phase = { _, _ -> }
        val a = f.engine.authorize(r, ActivitySaveAction.RESUME)
        check(f.done(f.follow(a)).disposition == ActivitySaveDisposition.SAVED_LOCALLY)
        same(frozen, f.pair()); check(f.requests.get() == 1 && f.allocations.get() == 2)
    }
    @Test fun cleanupUnconfirmedAfterValidParseCannotPrepareOrSave() = exercise { f ->
        val before = snapshot(f.db)
        f.body = { object : ResponseBody() {
            private val data = okio.Buffer().writeUtf8(json())
            private val input = object : okio.ForwardingSource(data) {
                override fun close() { throw IOException("synthetic-unconfirmed-close") }
            }.buffer()
            override fun contentType(): MediaType? = null
            override fun contentLength() = -1L
            override fun source() = input
        } }
        val r = f.done(f.start())
        check(r.disposition == ActivitySaveDisposition.NO_COMMAND && snapshot(f.db) == before && f.allocations.get() == 0)
    }
    @Test fun sessionReplacementAfterReadCannotPersistOrPublishForeignOwner() = exercise { f ->
        f.phase = { p, _ -> if (p == ActivitySavePhase.AFTER_GRANT) f.login(id(99)) }
        val r = f.done(f.start())
        check(r.disposition == ActivitySaveDisposition.NO_COMMAND && f.allocations.get() == 0)
        check(f.db.queuedActivityIntentDao().scanIntents().isEmpty() && f.db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
        check(f.engine.feedback(f.origin) == null && f.requests.get() == 1)
    }
    @Test fun expiredButEventuallyCleanSessionCannotAdmitPreparation() = exercise { f ->
        f.engine.close()
        val closeEntered = CountDownLatch(1); val releaseClose = CountDownLatch(1); val expired = CountDownLatch(1)
        val closedCount = AtomicInteger(); val afterGrant = AtomicInteger()
        val body = object : ResponseBody() {
            private val input = object : okio.ForwardingSource(okio.Buffer().writeUtf8(json())) {
                override fun close() {
                    closeEntered.countDown(); check(releaseClose.await(10, TimeUnit.SECONDS))
                    closedCount.incrementAndGet(); super.close()
                }
            }.buffer()
            override fun contentType(): MediaType? = null
            override fun contentLength() = -1L
            override fun source() = input
        }
        val observed = java.util.concurrent.atomic.AtomicReference<ActivityContextReadSession>()
        val sessions = ActivityContextSessionFactory {
            RestrictedActivitySaveFactory.openSynthetic(f.db.authDao(), f.c, f.origin, ActivityContextFakeHttp { req ->
                f.requests.incrementAndGet()
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("synthetic").body(body).build()
            }, deadlineMillis = 2000, witness = { p -> if (p == ActivityReadPhase.EXPIRED) expired.countDown() }).also { observed.set(it) }
        }
        f.engine = ActivitySaveEngine(f.db.authDao(), f.c, f.origin, sessions,
            ActivityLocalRoomPersistence(QueuedActivityStore(f.db, ActivityWirePreparation().verifier())), null,
            Dispatchers.Default, { System.nanoTime() / 1000000 }, { id(100 + f.allocations.incrementAndGet()) },
            System::currentTimeMillis, { p, _ -> if (p == ActivitySavePhase.AFTER_GRANT) afterGrant.incrementAndGet() }, {})
        val before = snapshot(f.db); val t = f.start()
        try {
            check(withContext(Dispatchers.IO) { closeEntered.await(5, TimeUnit.SECONDS) })
            check(withContext(Dispatchers.IO) { expired.await(5, TimeUnit.SECONDS) })
            val session = checkNotNull(observed.get())
            withTimeout(5000) { while (!RestrictedActivitySaveFactory.metrics(session).cleanupComplete) delay(1) }
            check(!session.cleanupConfirmed) // Original body-close owner is still blocked.
            releaseClose.countDown()
            val result = f.done(t)
            check(result.disposition == ActivitySaveDisposition.NO_COMMAND && afterGrant.get() == 0 && f.allocations.get() == 0)
            check(closedCount.get() == 1 && snapshot(f.db) == before && f.requests.get() == 1)
            check(session.cleanupConfirmed && !session.admissionReady && RestrictedActivitySaveFactory.metrics(session).expired)
        } finally { releaseClose.countDown() }
    }
}
