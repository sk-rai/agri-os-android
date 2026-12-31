package com.agrios.app.core.sync

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.google.gson.JsonParser
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.remote.api.ActivityContextReadApi
import com.agrios.app.data.repository.*
import kotlinx.coroutines.*
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class ActivityContextAdmissionRoomHostTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun json(stage: String = id(18), actor: String = id(11)) = """{"context_version":"crop_activity_context.v1","tenant_id":"${id(10)}","actor_id":"$actor","role":"FARMER","relationship":"SELF","farmer_id":"${id(12)}","crop_cycle_id":"${id(13)}","cycle_status":"ACTIVE","stage_instance_id":"$stage","stage_code":"NURSERY_STAGE","stage_status":"ACTIVE"}"""
    private inner class Fixture(val db: AppDatabase) {
        val c = db.sessionExpiry
        var now = 100L
        var requests = 0
        var allocated = 0
        var notices = 0
        var answer: suspend () -> Response<ResponseBody> = { Response.success(json().toResponseBody()) }
        val api = object : ActivityContextReadApi {
            override suspend fun get(cycle: String, origin: QueueDispatchLease): Response<ResponseBody> { requests++; return answer() }
        }
        val issuer = ActivityContextIssuer(db.authDao(), c, api) { now }
        val store = QueuedActivityStore(db, ActivityWirePreparation().verifier())
        suspend fun login(user: String = id(11)) {
            check(c.completeAuthentication(c.beginAuthentication(), AuthStateEntity(jwt = "synthetic-context-room",
                deviceKey = null, userId = user, tenantId = id(10), role = "FARMER", mobileNumber = null, isAuthenticated = true)))
        }
        suspend fun grant() = checkNotNull(issuer.issue(id(13), id(18), id(12)).grant)
        suspend fun prepare(g: ActivityContextGrant, context: ActivityLocalContext = g.context) = ActivityLocalSave.prepare(
            c, g.origin, context, mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17", "quantity" to "1"),
            g.admission, ActivityLocalRoomPersistence(store), ActivityLocalNotification { _, _ -> notices++ },
            newId = { id(100 + ++allocated) }, clock = { 1234L })
        suspend fun retained(command: ActivityLocalSave): ActivityPair {
            val i = command.snapshot().intent; val dao = db.queuedActivityIntentDao()
            return ActivityPair(dao.capturedQueues(i.tenantId, i.userId, i.activityId, i.eventId).single(),
                dao.capturedIntents(i.tenantId, i.userId, i.activityId, i.eventId).single())
        }
    }
    private fun exercise(block: suspend (Fixture) -> Unit) = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication(); check(app.javaClass == Application::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try { val f = Fixture(db); f.login(); block(f) } finally { db.close() }
    }
    private suspend fun snapshot(db: AppDatabase): List<List<String>> = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        val tables = sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        tables.map { table ->
            check(Regex("[A-Za-z_][A-Za-z_0-9]*").matches(table))
            val cols = sql.query("PRAGMA table_info(`$table`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            check(cols.all { Regex("[A-Za-z_][A-Za-z_0-9]*").matches(it) })
            val projection = cols.joinToString(",") { "typeof(`$it`),hex(CAST(`$it` AS BLOB))" }
            sql.query("SELECT $projection FROM `$table`").use { c -> buildList {
                while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "NULL" else c.getString(it) })
            }.sorted() }
        }
    }
    private fun exactTuple(p: ActivityPair) {
        val i = p.intent
        check(i.farmerId == id(12) && i.cropCycleId == id(13) && i.requestedStageId == id(18) &&
            i.requestedStageCode == "NURSERY_STAGE" && p.queue.dependencyIds == null)
        // Independent test decoder, not the production proof verifier or substring matching.
        val payload = JsonParser.parseString(p.queue.payload).asJsonObject
        for ((key, expected) in mapOf("farmer_id" to id(12), "crop_cycle_id" to id(13),
            "requested_stage_id" to id(18), "requested_stage_code" to "NURSERY_STAGE")) {
            val actual = payload.get(key)
            check(actual.isJsonPrimitive && actual.asJsonPrimitive.isString && actual.asString == expected)
        }
        val event = JsonParser.parseString(String(i.eventWireUtf8, Charsets.UTF_8)).asJsonObject
        check(event.getAsJsonArray("dependency_ids").size() == 0)
        check(event.getAsJsonObject("payload") == payload)
        val canonical = JsonParser.parseString(i.canonicalIntentText).asJsonObject
        check(canonical.getAsJsonArray("dependency_ids").size() == 0)
    }
    private fun samePair(actual: ActivityPair, expected: ActivityPair) {
        check(actual.queue == expected.queue && actual.intent.sameSnapshot(expected.intent))
    }
    private suspend fun rejects(block: suspend () -> Unit) {
        var denied = false
        try { block() } catch (e: ActivityLocalRejected) { denied = e.category == ActivityLocalRejection.CONTEXT || e.category == ActivityLocalRejection.ORIGIN }
        check(denied) { "EXPECTED_CONTEXT_ADMISSION_DENIAL" }
    }
    @Test fun admittedTuplePersistsOnlyThroughClosedLocalSave() = exercise { f ->
        val before = snapshot(f.db); val g = f.grant(); check(snapshot(f.db) == before && f.notices == 0)
        val command = f.prepare(g); check(snapshot(f.db) == before)
        val p = command.snapshot()
        check(p.intent.tenantId == id(10) && p.intent.userId == id(11))
        exactTuple(p)
        check(g.context.dependencies.isEmpty() && ActivityWirePreparation().verifier().verifies(p.queue, p.intent))
        check(command.save().state == ActivityLocalState.SAVED_LOCALLY)
        val retained = f.retained(command); exactTuple(retained)
        samePair(retained, command.snapshot()); check(f.notices == 1 && f.requests == 1 && f.allocated == 2)
    }
    @Test fun failedIssueCannotWriteBusinessRowsOrNotify() = exercise { f ->
        val before = snapshot(f.db)
        for (status in listOf(401, 403, 404, 422, 500)) {
            // Fake service does not run AuthInterceptor; protected-401 behavior is tested separately.
            f.answer = { Response.error(status, "{}".toResponseBody()) }
            check(f.issuer.issue(id(13), id(18)).grant == null)
        }
        f.answer = { Response.success(json(stage = id(77)).toResponseBody()) }
        check(f.issuer.issue(id(13), id(18)).grant == null)
        check(snapshot(f.db) == before && f.allocated == 0 && f.notices == 0)
    }
    @Test fun expiredOrDismissedCapabilityAllocatesNoIds() = exercise { f ->
        for (expired in listOf(false, true)) {
            val g = f.grant(); val before = snapshot(f.db)
            if (expired) f.now += 60001 else f.issuer.invalidate()
            rejects { f.prepare(g) }
            check(snapshot(f.db) == before && f.allocated == 0 && f.notices == 0)
        }
    }
    @Test fun epochOrAccountReplacementCannotPrepareOrPersist() = exercise { f ->
        for (user in listOf(id(11), id(99))) {
            val g = f.grant(); f.login(user); val before = snapshot(f.db)
            rejects { f.prepare(g) }; check(snapshot(f.db) == before && f.allocated == 0 && f.notices == 0)
            f.login()
        }
    }
    @Test fun concurrentPrepareConsumesOneCapabilityOnce() = exercise { f -> coroutineScope {
        val g = f.grant()
        val commands = withTimeout(30000) { (1..8).map { async {
            try { f.prepare(g) } catch (e: ActivityLocalRejected) { check(e.category == ActivityLocalRejection.CONTEXT); null }
        } }.awaitAll().filterNotNull() }
        check(commands.size == 1 && f.allocated == 2)
        check(commands.single().save().state == ActivityLocalState.SAVED_LOCALLY)
        samePair(f.retained(commands.single()), commands.single().snapshot()); check(f.notices == 1)
    } }
    @Test fun copiedTupleWorksButTamperedStageAndDependenciesDoNot() = exercise { f ->
        val g = f.grant(); val before = snapshot(f.db)
        for (c in listOf(ActivityLocalContext(g.origin, id(12), id(13), id(77), "NURSERY_STAGE", emptyList()),
            ActivityLocalContext(g.origin, id(12), id(13), id(18), "NURSERY_STAGE", listOf(id(16))))) rejects { f.prepare(g, c) }
        check(snapshot(f.db) == before && f.allocated == 0)
        val command = f.prepare(g, g.context.snapshot()); check(command.save().state == ActivityLocalState.SAVED_LOCALLY)
        samePair(f.retained(command), command.snapshot())
    }
    @Test fun freshnessLimitsConsumptionNotLaterPersistence() = exercise { f ->
        val command = f.prepare(f.grant()); f.now += 120000; f.issuer.invalidate()
        check(command.save().state == ActivityLocalState.SAVED_LOCALLY && f.requests == 1 && f.allocated == 2)
        samePair(f.retained(command), command.snapshot())
    }
    @Test fun repeatedCommandSaveDoesNotReadAgainOrReplaceIdentity() = exercise { f ->
        val command = f.prepare(f.grant()); val frozen = command.snapshot()
        val first = command.save(); check(first.state == ActivityLocalState.SAVED_LOCALLY)
        val before = snapshot(f.db); val second = command.save()
        check(first.receipt === second.receipt && f.requests == 1 && f.allocated == 2 && f.notices == 1)
        check(snapshot(f.db) == before); samePair(f.retained(command), frozen)
    }
    @Test fun readRevocationDoesNotPretendToBeOfflineCommitAuthority() = exercise { f ->
        val command = f.prepare(f.grant())
        f.answer = { Response.error(404, "{}".toResponseBody()) }
        check(f.issuer.issue(id(13), id(18)).grant == null)
        // Already-prepared command remains the same immutable operation, not a server permission.
        check(command.save().state == ActivityLocalState.SAVED_LOCALLY && f.allocated == 2)
        samePair(f.retained(command), command.snapshot())
    }
    @Test fun accountFirstAndResultFirstBothDenyStaleConsumption() = exercise { f -> coroutineScope {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.answer = { entered.complete(Unit); release.await(); Response.success(json().toResponseBody()) }
        val waiting = async { f.issuer.issue(id(13), id(18)) }
        try {
            withTimeout(30000) { entered.await() }; f.login(id(99)); val before = snapshot(f.db)
            release.complete(Unit); check(withTimeout(30000) { waiting.await() }.grant == null)
            check(snapshot(f.db) == before && f.allocated == 0)
        } finally { release.complete(Unit); waiting.cancelAndJoin() }
        f.login(); f.answer = { Response.success(json().toResponseBody()) }
        val g = f.grant(); f.login(id(99)); val before = snapshot(f.db)
        rejects { f.prepare(g) }; check(snapshot(f.db) == before && f.allocated == 0)
    } }
}
