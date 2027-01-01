package com.agrios.app.core.sync

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.local.entity.SyncQueueEntity
import com.agrios.app.data.remote.api.ActivityContextFakeHttp
import com.agrios.app.data.repository.*
import com.agrios.app.ui.activity.*
import com.google.gson.JsonParser
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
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
class ActivityDraftFormRoomHostTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun json() = """{"context_version":"crop_activity_context.v1","tenant_id":"${id(10)}","actor_id":"${id(11)}","role":"FARMER","relationship":"SELF","farmer_id":"${id(12)}","crop_cycle_id":"${id(13)}","cycle_status":"ACTIVE","stage_instance_id":"${id(18)}","stage_code":"NURSERY_STAGE","stage_status":"ACTIVE"}"""
    private inner class Fixture(val db: AppDatabase) {
        lateinit var origin: QueueDispatchLease
        lateinit var h: ActivityDraftHolder
        val requests = AtomicInteger(); val allocations = AtomicInteger()
        var response = json()
        var status = 200
        var phase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> }
        var holderPhase: suspend (DraftHolderPhase) -> Unit = {}
        suspend fun login(user: String = id(11)) {
            check(db.sessionExpiry.completeAuthentication(db.sessionExpiry.beginAuthentication(), AuthStateEntity(jwt = "synthetic-draft-room",
                deviceKey = null, userId = user, tenantId = id(10), role = "FARMER", mobileNumber = null, isAuthenticated = true)))
        }
        suspend fun open() {
            login(); origin = QueueDispatchLease(db.sessionExpiry, checkNotNull(db.sessionExpiry.requestLease()))
            db.syncQueueDao().enqueue(SyncQueueEntity(id(9000), "PARCEL", id(9001), "UPDATE", "{\"unrelated\":true}",
                syncStatus = "FAILED", retryCount = 2, createdAt = 1, originTenantId = id(10), originUserId = id(11)))
            val batch = DraftStageBatch.synthetic(db.authDao(), db.sessionExpiry, origin, id(13), id(12),
                listOf(DraftStageOption(id(18), id(13), "ACTIVE", "ACTIVE", "NURSERY_STAGE")))
            h = ActivityDraftHolder.syntheticRoom(db, origin, batch, ActivityContextFakeHttp { request ->
                requests.incrementAndGet()
                check(request.method == "GET" && request.url.encodedPath == "/api/v1/crop-cycles/${id(13)}/activity-context")
                check(request.header("Authorization") == "Bearer synthetic-draft-room" && request.header("X-Actor-ID") == id(11) && request.header("X-Tenant-ID") == id(10))
                val tag = checkNotNull(request.tag(QueueDispatchLease::class.java))
                check(tag.coordinator === db.sessionExpiry && tag.selected.state == origin.selected.state && tag.selected.epoch == origin.selected.epoch)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("synthetic").body(response.toResponseBody()).build()
            }, ids = { id(100 + allocations.incrementAndGet()) }, enginePhase = { p, a -> phase(p, a) }, phase = { holderPhase(it) })
            withTimeout(30000) { h.changes.first { h.view().model != null } }
        }
        fun fill() {
            check(h.edit(DraftField.TYPE, DraftCell.Text("OTHER")) && h.edit(DraftField.DATE, DraftCell.Text("2026-11-17")))
            check(h.select(id(18)))
        }
        suspend fun done(t: DraftSubmission?) { withTimeout(30000) { checkNotNull(t).await() } }
        suspend fun pair(): ActivityPair {
            val dao = db.queuedActivityIntentDao()
            return ActivityPair(dao.capturedQueues(id(10), id(11), id(101), id(102)).single(), dao.capturedIntents(id(10), id(11), id(101), id(102)).single())
        }
        suspend fun close() { h.close(); withContext(NonCancellable) { withTimeout(30000) { h.awaitOwnedWork() } } }
    }
    private fun exercise(block: suspend (Fixture) -> Unit) = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication(); check(app.javaClass == Application::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val f = Fixture(db)
        try { f.open(); try { block(f) } finally { f.close() } } finally { db.close() }
    }
    private suspend fun snapshot(db: AppDatabase, unaffected: Boolean = false): Map<String, List<String>> = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        val names = sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name").use { c ->
            buildList { while (c.moveToNext()) { val name = c.getString(0); if (!unaffected || name != "queued_activity_intents") add(name) } }
        }
        names.associateWith { table ->
            check(Regex("[A-Za-z_][A-Za-z_0-9]*").matches(table))
            val columns = sql.query("PRAGMA table_info(`$table`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            check(columns.all { Regex("[A-Za-z_][A-Za-z_0-9]*").matches(it) })
            val projection = columns.joinToString(",") { "typeof(`$it`),hex(CAST(`$it` AS BLOB))" }
            val where = if (unaffected && table == "sync_queue") " WHERE event_id='${id(9000)}'" else ""
            sql.query("SELECT $projection FROM `$table`$where").use { c -> buildList { while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "NULL" else c.getString(it) }) }.sorted() }
        }
    }
    private fun proof(pair: ActivityPair) {
        val i = pair.intent
        check(i.tenantId == id(10) && i.userId == id(11) && i.activityId == id(101) && i.eventId == id(102))
        check(i.farmerId == id(12) && i.cropCycleId == id(13) && i.requestedStageId == id(18) && i.requestedStageCode == "NURSERY_STAGE")
        val event = JsonParser.parseString(String(i.eventWireUtf8, Charsets.UTF_8)).asJsonObject
        check(event.getAsJsonArray("dependency_ids").size() == 0 && pair.queue.dependencyIds == null)
        val payload = event.getAsJsonObject("payload")
        for ((key, value) in mapOf("farmer_id" to id(12), "crop_cycle_id" to id(13), "requested_stage_id" to id(18), "requested_stage_code" to "NURSERY_STAGE", "cost_currency" to "INR")) check(payload.get(key).asString == value)
        check(JsonParser.parseString(pair.queue.payload) == payload && ActivityWirePreparation().verifier().verifies(pair.queue, i))
        val digest = MessageDigest.getInstance("SHA-256").digest(i.canonicalIntentText.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
        check(digest == i.intentSha256)
    }
    @Test fun noMountEditOrSelectionWritesAndUnrelatedQueueIsSeeded() = exercise { f ->
        val before = snapshot(f.db); check(before.getValue("sync_queue").size == 1)
        f.fill(); repeat(10) { f.h.view() }
        check(snapshot(f.db) == before && f.requests.get() == 0 && f.allocations.get() == 0)
    }
    @Test fun localSavePersistsExactPairAndNeverClaimsServerConfirmation() = exercise { f ->
        val unaffected = snapshot(f.db, true); f.fill(); f.done(f.h.save())
        val pair = f.pair(); proof(pair)
        check(pair.intent.disposition == "PENDING" && pair.queue.syncStatus == "PENDING" && !pair.queue.dispatchReserved)
        check(f.h.view().message == DraftMessage.SAVED && f.h.view().message.text.contains("Not confirmed by server"))
        check(snapshot(f.db, true) == unaffected && f.requests.get() == 1 && f.allocations.get() == 2)
    }
    @Test fun rawDecimalsAndNullEmptyWhitespaceSurviveUntilClosedNormalization() = exercise { f ->
        f.fill(); check(f.h.edit(DraftField.QUANTITY, DraftCell.Text("1.00")) && f.h.edit(DraftField.LAT, DraftCell.Text("-12.50")))
        check(f.h.edit(DraftField.NOTES, DraftCell.Text("  \n")) && f.h.edit(DraftField.INPUT_NAME, DraftCell.Text("")))
        f.done(f.h.save()); val pair = f.pair(); proof(pair)
        val payload = JsonParser.parseString(pair.queue.payload).asJsonObject
        check(payload.get("quantity").asString == "1" && payload.get("gps_lat").asString == "-12.5")
        check(payload.get("notes").asString == "  \n" && payload.get("input_name").asString == "" && payload.get("product_id").isJsonNull)
        check(f.h.view().model!!.fields()["quantity"] == "1.00")
    }
    @Test fun invalidLexicalSelectorsAndUnicodeProduceNoReadOrPair() = exercise { f ->
        val before = snapshot(f.db); f.fill(); f.h.edit(DraftField.QUANTITY, DraftCell.Text("1e2")); check(f.h.save() == null)
        check(f.h.view().model!!.fields()["quantity"] == "1e2")
        f.h.edit(DraftField.QUANTITY, DraftCell.Null); f.h.edit(DraftField.NOTES, DraftCell.Text("e\u0301")); check(f.h.save() == null)
        check(!f.h.select(id(19)) && snapshot(f.db) == before && f.requests.get() == 0 && f.allocations.get() == 0)
    }
    @Test fun contextMismatchCannotBecomeLocalSaveOrGenericFallback() = exercise { f ->
        val before = snapshot(f.db); f.fill(); f.response = json().replace(id(18), id(19)); f.done(f.h.save())
        check(snapshot(f.db) == before && f.requests.get() == 1 && f.allocations.get() == 0)
        check(f.h.view().message != DraftMessage.SAVED && f.h.view().message != DraftMessage.NOT_SAVED)
    }
    @Test fun duplicateTapsAndReattachmentNeverInsertAgain() = exercise { f ->
        f.fill(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.phase = { p, _ -> if (p == ActivitySavePhase.PROTECTED) { entered.complete(Unit); release.await() } }
        val t = checkNotNull(f.h.save())
        try {
            withTimeout(30000) { entered.await() }; repeat(10) { check(f.h.save() === t) }
            release.complete(Unit); f.done(t); val before = snapshot(f.db)
            repeat(10) { f.h.view(); f.done(t); check(f.h.save() === t) }
            check(snapshot(f.db) == before && f.requests.get() == 1 && f.allocations.get() == 2); proof(f.pair())
        } finally { release.complete(Unit) }
    }
    @Test fun accountReplacementBeforePreparationCreatesNoPairAndHidesDraft() = exercise { f ->
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); f.fill()
        f.phase = { p, _ -> if (p == ActivitySavePhase.BEFORE_ISSUE) { entered.complete(Unit); release.await() } }
        val t = f.h.save()
        try {
            withTimeout(30000) { entered.await() }; f.login(id(99)); release.complete(Unit); f.done(t)
            check(f.h.view().model == null && f.h.view().message == DraftMessage.DETACHED && f.allocations.get() == 0)
            check(f.db.queuedActivityIntentDao().scanIntents().isEmpty() && f.requests.get() == 0)
        } finally { release.complete(Unit) }
    }
    @Test fun completedTicketWaitsForGuardedPublicationEvenWithRealRoomReceipt() = exercise { f ->
        f.fill(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val completed = CompletableDeferred<Unit>()
        f.phase = { p, _ -> if (p == ActivitySavePhase.BEFORE_FEEDBACK) { entered.complete(Unit); release.await() } }
        f.holderPhase = { if (it == DraftHolderPhase.TICKET_COMPLETE) completed.complete(Unit) }
        val t = f.h.save()
        try {
            withTimeout(30000) { entered.await(); completed.await() }; proof(f.pair()); check(f.h.view().message == DraftMessage.WORKING)
            release.complete(Unit); f.done(t); check(f.h.view().message == DraftMessage.SAVED)
        } finally { release.complete(Unit) }
    }
    @Test fun verifierlessRecoveryPreservesProofAndDoesNotMakeFeedbackPending() = exercise { f ->
        val unaffected = snapshot(f.db, true); f.fill(); f.done(f.h.save()); val initial = f.pair(); proof(initial)
        QueueSingleFlight.applicationQueue.lockedActivity {
            f.db.sessionExpiry.quarantineActivityQueue(); f.db.syncQueueDao().recoverInterruptedSubmissions()
        }
        val held = f.pair(); proof(held)
        check(held.intent.disposition == "INTEGRITY_HELD" && held.intent.diagnosticCode == "ACTIVITY_INTEGRITY_HELD")
        check(held.queue.syncStatus == "PENDING" && held.queue.dispatchReserved && held.queue.lastError == "ACTIVITY_INTEGRITY_HELD")
        check(held.intent.dispatchClaimId == null && held.queue.dispatchClaimId == null)
        check(held.intent.canonicalIntentText == initial.intent.canonicalIntentText && held.intent.intentSha256 == initial.intent.intentSha256 && held.intent.eventWireUtf8.contentEquals(initial.intent.eventWireUtf8))
        check(f.h.view().message == DraftMessage.SAVED && !f.h.view().message.text.contains("pending", true))
        check(snapshot(f.db, true) == unaffected && f.requests.get() == 1 && f.allocations.get() == 2)
        val after = snapshot(f.db); f.done(f.h.save()); check(snapshot(f.db) == after)
    }
    @Test fun disposalAfterCommittedSaveKeepsPairAndNoReplacementAuthority() = exercise { f ->
        f.fill(); f.done(f.h.save()); val before = snapshot(f.db); proof(f.pair())
        f.h.close(); f.h.close(); withTimeout(30000) { f.h.awaitOwnedWork() }
        check(f.h.view().model == null && f.h.save() == null && f.h.follow(DraftFollow.RETRY) == null)
        check(snapshot(f.db) == before && f.allocations.get() == 2 && f.requests.get() == 1)
    }
    @Test fun retainedHeldAndSyncedDispositionsAreNotRearmedByDuplicateUiActions() = exercise { f ->
        f.fill(); val t = f.h.save(); f.done(t)
        for ((disposition, status) in listOf("UNCERTAIN_HELD" to "SYNCING", "INTEGRITY_HELD" to "PENDING", "SYNCED" to "SYNCED")) {
            val claim = if (disposition == "INTEGRITY_HELD") null else id(400)
            val diagnostic = if (disposition == "SYNCED") null else if (disposition == "INTEGRITY_HELD") "ACTIVITY_INTEGRITY_HELD" else "ACTIVITY_OUTCOME_UNCONFIRMED"
            f.db.withTransaction {
                f.db.openHelper.writableDatabase.execSQL("UPDATE queued_activity_intents SET disposition=?,dispatch_claim_id=?,diagnostic_code=?,accepted_outcome=? WHERE activity_id=? AND event_id=?",
                    arrayOf(disposition, claim, diagnostic, if (disposition == "SYNCED") "COMMITTED" else null, id(101), id(102)))
                f.db.openHelper.writableDatabase.execSQL("UPDATE sync_queue SET sync_status=?,dispatch_reserved=1,dispatch_claim_id=?,last_error=? WHERE event_id=? AND activity_intent_id=?",
                    arrayOf(status, claim, diagnostic, id(102), id(101)))
            }
            val established = f.pair(); proof(established)
            check(established.intent.disposition == disposition && established.queue.syncStatus == status && established.queue.dispatchReserved)
            check(established.intent.dispatchClaimId == claim && established.queue.dispatchClaimId == claim)
            check(established.intent.diagnosticCode == diagnostic && established.queue.lastError == diagnostic)
            val before = snapshot(f.db)
            check(f.h.save() === t); f.done(t)
            check(snapshot(f.db) == before && f.requests.get() == 1 && f.allocations.get() == 2)
        }
        // This is duplicate UI observation, not a recreated holder or proof of process-death reconciliation.
    }
}
