package com.agrios.app.core.sync

import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.core.network.ApiConfig
import com.agrios.app.data.local.dao.AuthDao
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.remote.api.ActivityContextFakeHttp
import com.agrios.app.data.repository.*
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import okhttp3.*
import okio.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActivitySaveProductionBoundaryTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun json() = """{"context_version":"crop_activity_context.v1","tenant_id":"${id(10)}","actor_id":"${id(11)}","role":"FARMER","relationship":"SELF","farmer_id":"${id(12)}","crop_cycle_id":"${id(13)}","cycle_status":"ACTIVE","stage_instance_id":"${id(18)}","stage_code":"NURSERY_STAGE","stage_status":"ACTIVE"}"""
    private class Accounts : AuthDao {
        val row = MutableStateFlow<AuthStateEntity?>(null)
        override fun observeAuthState() = row
        override suspend fun getAuthState() = row.value
        override suspend fun saveAuthState(state: AuthStateEntity) { row.value = state }
        override suspend fun clearAuth() { row.value = null }
    }
    private class Body(private val bytes: ByteArray, private val declared: Long = bytes.size.toLong(),
        private val chunk: Int = 8192, private val gate: CountDownLatch? = null, private val badClose: Boolean = false) : ResponseBody() {
        val reads = AtomicInteger(); val closes = AtomicInteger(); val reading = CountDownLatch(1); val closedSignal = CountDownLatch(1)
        private var p = 0
        private val input = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                reads.incrementAndGet(); reading.countDown()
                gate?.let { check(it.await(5, TimeUnit.SECONDS)) { "SYNTHETIC_READ_GATE_TIMEOUT" } }
                if (p == bytes.size) return -1
                val n = minOf(chunk, byteCount.toInt(), bytes.size - p)
                sink.write(bytes, p, n); p += n; return n.toLong()
            }
            override fun timeout() = Timeout.NONE
            override fun close() {
                closes.incrementAndGet(); gate?.countDown(); closedSignal.countDown()
                if (badClose) throw IOException("synthetic-close-failure")
            }
        }.buffer()
        override fun contentType(): MediaType? = null
        override fun contentLength() = declared
        override fun source() = input
    }
    private inner class Fixture {
        val dao = Accounts().also { it.row.value = AuthStateEntity(jwt = "synthetic-production-boundary", deviceKey = null,
            userId = id(11), tenantId = id(10), role = "FARMER", mobileNumber = null, isAuthenticated = true) }
        val c = SessionExpiryCoordinator(dao)
        lateinit var origin: QueueDispatchLease
        val requests = AtomicInteger()
        var status = 200
        var response: ResponseBody = Body(json().toByteArray())
        var respond: () -> Unit = {}
        val sessions = mutableListOf<ActivityContextReadSession>()
        suspend fun init() { origin = QueueDispatchLease(c, checkNotNull(c.requestLease())) }
        fun session(deadline: Long = 15000, witness: (ActivityReadPhase) -> Unit = {}, duplicate: (() -> ResponseBody)? = null): ActivityContextReadSession {
            val terminal = ActivityContextFakeHttp { request ->
                requests.incrementAndGet(); respond()
                check(request.method == "GET" && request.url.toString() == ApiConfig.BASE_URL + "crop-cycles/${id(13)}/activity-context")
                check(request.header("Authorization") == "Bearer synthetic-production-boundary" && request.header("X-Tenant-ID") == id(10) && request.header("X-Actor-ID") == id(11))
                val tag = checkNotNull(request.tag(QueueDispatchLease::class.java))
                check(tag.coordinator === c && tag.selected.epoch == origin.selected.epoch && tag.selected.state == origin.selected.state)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("synthetic").body(response).build()
            }
            return RestrictedActivitySaveFactory.openSynthetic(dao, c, origin, terminal, deadline, witness, duplicate).also { sessions.add(it) }
        }
        suspend fun replace(user: String = id(11)) { check(c.completeAuthentication(c.beginAuthentication(), dao.row.value!!.copy(userId = user))) }
        fun close() = sessions.forEach { it.close() }
    }
    private fun exercise(block: suspend Fixture.() -> Unit) = runBlocking {
        val f = Fixture(); f.init(); try { withTimeout(15000) { f.block() } } finally { f.close() }
    }
    private suspend fun denied(block: suspend () -> Unit) {
        var rejected = false
        try { block() } catch (e: RestrictedActivityReadRejected) { rejected = true; check(e.cause == null) }
        check(rejected) { "EXPECTED_RESTRICTED_READ_REJECTION" }
    }
    private suspend fun awaitCleanup(session: ActivityContextReadSession) = withTimeout(5000) {
        // Wait on the published state, not an assumed delay after close/caller completion.
        while (!RestrictedActivitySaveFactory.metrics(session).cleanupComplete) delay(1)
    }
    private suspend fun <T> cancellationAwareRead(read: () -> T): T = try { read() }
    catch (failure: RestrictedActivityReadRejected) {
        // Only this expected closure category is classified, and only if this coroutine
        // actually is cancelled. An active caller preserves the original I/O failure.
        currentCoroutineContext().ensureActive()
        throw failure
    }
    private fun readDenied(block: () -> Unit) {
        var denied = false
        try { block() } catch (_: IOException) { denied = true } catch (_: ActivityContextRejected) { denied = true }
        check(denied)
    }
    @Test fun productionOriginRemainsClosedAndSyntheticFlagsArePinned() = exercise {
        check(ApiConfig.BASE_URL.startsWith("http://10.0.2.2:"))
        check(!RestrictedActivitySaveFactory.inspectProductionOrigin())
        val s = session(); check(RestrictedActivitySaveFactory.policyForTest(s))
        check(RestrictedActivitySaveFactory.metrics(s).calls == 0 && requests.get() == 0)
    }
    @Test fun exactRouteAgreementRejectsSchemeHostPortPathAndQueries() {
        val path = "crop-cycles/${id(13)}/activity-context"
        check(RestrictedActivitySaveFactory.inspectRoute(ApiConfig.BASE_URL + path))
        for (url in listOf("https://10.0.2.2:8000/api/v1/$path", "http://127.0.0.1:8000/api/v1/$path",
            "http://10.0.2.2:8001/api/v1/$path", "http://10.0.2.2:8000/api/v10/$path",
            ApiConfig.BASE_URL + path + "?override=1", ApiConfig.BASE_URL + path + "#fragment",
            ApiConfig.BASE_URL + "crop-cycles/${id(13)}/activity-context/extra", ApiConfig.BASE_URL + "farmers/me/profile"))
            check(!RestrictedActivitySaveFactory.inspectRoute(url))
        check(!RestrictedActivitySaveFactory.inspectRoute(ApiConfig.BASE_URL + path, "HEAD"))
    }
    @Test fun oneExchangeGuardRejectsFollowupAndForeignStateBeforeSend() = exercise {
        check(RestrictedActivitySaveFactory.inspectExchanges(origin, listOf(ActivityExchangeProbe.VALID, ActivityExchangeProbe.VALID)) == listOf(true, false))
        for (bad in ActivityExchangeProbe.values().filter { it != ActivityExchangeProbe.VALID })
            check(RestrictedActivitySaveFactory.inspectExchanges(origin, listOf(bad, ActivityExchangeProbe.VALID, ActivityExchangeProbe.VALID)) == listOf(false, true, false))
        check(requests.get() == 0) // Guard-only assertions are not wire-level follow-up evidence.
    }
    @Test fun actualSyntheticRequestHasOneCallExactHeadersAndClosedBody() = exercise {
        val body = response as Body; val s = session()
        val raw = s.api.get(id(13), origin)
        raw.body().use { val facts = ActivityContextResponseBoundary.decode(checkNotNull(it)); check(facts.actor == id(11) && facts.stage == id(18)) }
        s.close(); val m = RestrictedActivitySaveFactory.metrics(s)
        check(m.calls == 1 && m.exchanges == 1 && m.closed && m.ownedBodies == 0 && body.closes.get() == 1 && s.cleanupConfirmed)
    }
    @Test fun aSecondReadCannotCreateAnotherCallOrExchange() = exercise {
        val s = session(); val raw = s.api.get(id(13), origin); raw.body()?.close()
        denied { s.api.get(id(13), origin) }
        val m = RestrictedActivitySaveFactory.metrics(s); check(m.calls == 1 && m.exchanges == 1 && requests.get() == 1)
    }
    @Test fun staleEpochWrongCoordinatorAndMalformedSelectorCreateNoCall() = exercise {
        val s = session(); replace(); denied { s.api.get(id(13), origin) }
        check(RestrictedActivitySaveFactory.metrics(s).calls == 0 && requests.get() == 0)
        val fresh = QueueDispatchLease(c, checkNotNull(c.requestLease()))
        val other = SessionExpiryCoordinator(dao)
        val foreign = QueueDispatchLease(other, checkNotNull(other.requestLease()))
        val second = RestrictedActivitySaveFactory.openSynthetic(dao, c, fresh, ActivityContextFakeHttp { error("NO_FAKE_REQUEST_EXPECTED") })
        sessions.add(second); denied { second.api.get(id(13), foreign) }
        check(RestrictedActivitySaveFactory.metrics(second).calls == 0)
        val third = RestrictedActivitySaveFactory.openSynthetic(dao, c, fresh, ActivityContextFakeHttp { error("NO_FAKE_REQUEST_EXPECTED") })
        sessions.add(third); denied { third.api.get("not-a-uuid", fresh) }; check(RestrictedActivitySaveFactory.metrics(third).calls == 0)
    }
    @Test fun redirectRetryAndAuthenticationStatusesNeverCauseAnotherExchange() = runBlocking {
        for (status in listOf(301, 302, 307, 308, 401, 407, 408, 421, 503)) {
            val f = Fixture(); f.init()
            try {
                f.status = status; val s = f.session(); val response = s.api.get(id(13), f.origin)
                check(response.code() == status); response.body()?.close(); response.errorBody()?.close(); s.close()
                check(f.requests.get() == 1 && RestrictedActivitySaveFactory.metrics(s).exchanges == 1)
            } finally { f.close() }
        }
    }
    @Test fun protected401InvalidatesCurrentButPreservesReplacement() = runBlocking {
        for (replaced in listOf(false, true)) {
            val f = Fixture(); f.init()
            try {
                f.status = 401
                if (replaced) f.respond = { runBlocking { f.replace(id(99)) } }
                val s = f.session(); val raw = s.api.get(id(13), f.origin); raw.errorBody()?.close(); s.close()
                if (replaced) check(f.dao.row.value!!.userId == id(99) && f.dao.row.value!!.isAuthenticated)
                else check(f.dao.row.value!!.reauthRequired && !f.dao.row.value!!.isAuthenticated)
                check(f.requests.get() == 1)
            } finally { f.close() }
        }
    }
    @Test fun oversizedDeclaredAndUnknownErrorBodiesAreNeverRead() = runBlocking {
        for (declared in listOf(-1L, 1048577L)) {
            val f = Fixture(); f.init(); val body = Body(ByteArray(1048577), declared)
            try {
                f.status = 500; f.response = body
                val s = f.session(); val raw = s.api.get(id(13), f.origin); check(raw.code() == 500)
                raw.errorBody()?.close(); s.close()
                check(body.reads.get() == 0 && body.closes.get() == 1 && s.cleanupConfirmed)
            } finally { f.close() }
        }
    }
    @Test fun declaredAndChunkedSuccessAtAndBeyondDecodedByteCap() = runBlocking {
        for (over in listOf(false, true)) for (declared in listOf(false, true)) {
            val f = Fixture(); f.init()
            val base = json(); val bytes = (base + " ".repeat(1048576 - base.length + if (over) 1 else 0)).toByteArray()
            val body = Body(bytes, if (declared) bytes.size.toLong() else -1L, chunk = 17)
            try {
                f.response = body; val s = f.session(); val raw = s.api.get(id(13), f.origin)
                raw.body().use { if (over) readDenied { ActivityContextResponseBoundary.decode(checkNotNull(it)) }
                    else check(ActivityContextResponseBoundary.decode(checkNotNull(it)).cycle == id(13)) }
                s.close(); check(body.closes.get() == 1 && s.cleanupConfirmed)
            } finally { f.close() }
        }
    }
    @Test fun decompressedRepresentationCannotBypassSuccessCap() = runBlocking {
        for (over in listOf(false, true)) {
            val f = Fixture(); f.init()
            val value = json(); val decoded = (value + " ".repeat(1048576 - value.length + if (over) 1 else 0)).toByteArray()
            val compressed = Buffer(); GzipSink(compressed).buffer().use { it.write(decoded) }
            val source = GzipSource(compressed).buffer()
            val body = object : ResponseBody() {
                override fun contentType(): MediaType? = null
                override fun contentLength() = -1L
                override fun source() = source
            }
            try {
                f.response = body; val s = f.session(); val raw = s.api.get(id(13), f.origin)
                raw.body().use { if (over) readDenied { ActivityContextResponseBoundary.decode(checkNotNull(it)) }
                    else check(ActivityContextResponseBoundary.decode(checkNotNull(it)).farmer == id(12)) }
                s.close(); check(s.cleanupConfirmed)
            } finally { f.close() }
            // This is post-decompression representation evidence, not real HTTP gzip negotiation.
        }
    }
    @Test fun cancellationBeforeAcquisitionCreatesNoCall() = exercise { coroutineScope {
        val s = session()
        val job = async(start = CoroutineStart.LAZY) { s.api.get(id(13), origin) }
        job.cancel(); job.join(); s.close()
        check(job.isCancelled && RestrictedActivitySaveFactory.metrics(s).calls == 0 && requests.get() == 0)
    } }
    @Test fun cancellationDuringResponseDeliveryClosesTrackedBody() = exercise { coroutineScope {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val body = response as Body
        val s = session(witness = { p -> if (p == ActivityReadPhase.RESPONSE_TRACKED) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) } })
        val job = async(Dispatchers.IO) { s.api.get(id(13), origin) }
        try {
            check(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) }); job.cancel(); release.countDown(); job.join()
            check(job.isCancelled)
        } finally { release.countDown(); job.cancelAndJoin(); s.close() }
        check(body.closes.get() == 1 && s.cleanupConfirmed && RestrictedActivitySaveFactory.metrics(s).ownedBodies == 0)
    } }
    @Test fun cancellationAfterResumeBeforeCallerDeliveryOwnsCleanup() = exercise {
        val scheduler = TestCoroutineScheduler(); val dispatcher = StandardTestDispatcher(scheduler)
        val resumed = CountDownLatch(1); val body = response as Body
        val s = session(witness = { if (it == ActivityReadPhase.HANDOFF_RESUMED) resumed.countDown() })
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val job = scope.async { s.api.get(id(13), origin) }
        try {
            scheduler.runCurrent(); check(withContext(Dispatchers.IO) { resumed.await(5, TimeUnit.SECONDS) })
            job.cancel(); scheduler.runCurrent(); job.join()
            check(job.isCancelled && body.closes.get() == 1 && s.cleanupConfirmed)
        } finally { scope.cancel(); scheduler.runCurrent(); s.close() }
    }
    @Test fun responseAfterSessionClosureCannotBeDelivered() = exercise { coroutineScope {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val body = response as Body
        respond = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        val s = session(); val job = async(Dispatchers.IO) { try { s.api.get(id(13), origin); false } catch (_: RestrictedActivityReadRejected) { true } }
        try {
            check(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) }); s.close(); release.countDown()
            check(job.await()) // Independent rejection may precede late responder disposal.
            check(withContext(Dispatchers.IO) { body.closedSignal.await(5, TimeUnit.SECONDS) })
            awaitCleanup(s)
            check(body.closes.get() == 1 && s.cleanupConfirmed)
        } finally { release.countDown(); job.cancelAndJoin(); s.close() }
    } }
    @Test fun totalDeadlineClosesBodyBlockedAfterHeaderDelivery() = exercise { coroutineScope {
        val release = CountDownLatch(1); val body = Body(json().toByteArray(), gate = release)
        response = body; val s = session(deadline = 2000)
        val raw = s.api.get(id(13), origin)
        val reader = async(Dispatchers.IO) { readDenied { ActivityContextResponseBoundary.decode(checkNotNull(raw.body())) } }
        try {
            check(withContext(Dispatchers.IO) { body.reading.await(5, TimeUnit.SECONDS) }); reader.await()
            awaitCleanup(s)
            val m = RestrictedActivitySaveFactory.metrics(s)
            check(m.expired && m.closed && body.closes.get() == 1 && s.cleanupConfirmed)
        } finally { release.countDown(); reader.cancelAndJoin(); s.close() }
    } }
    @Test fun parseFailureAndCleanupFailureAreSanitizedAndNotConfirmed() = exercise {
        val failed = Body("{}".toByteArray(), badClose = true); response = failed
        val s = session(); val raw = s.api.get(id(13), origin)
        raw.body().use { var rejected = false
            try { ActivityContextResponseBoundary.decode(checkNotNull(it)) } catch (_: ActivityContextRejected) { rejected = true }; check(rejected) }
        s.close(); val m = RestrictedActivitySaveFactory.metrics(s)
        check(m.closed && m.cleanupUnconfirmed && !s.cleanupConfirmed && m.ownedBodies == 1)
        check(failed.closes.get() == 1)
    }
    @Test fun closeBeforeCallRegistrationPreventsTransport() = exercise {
        val s = session(witness = { if (it == ActivityReadPhase.CALL_REGISTERED) throw IOException("synthetic-registration-failure") })
        denied { s.api.get(id(13), origin) }
        val m = RestrictedActivitySaveFactory.metrics(s)
        check(m.calls == 1 && m.exchanges == 0 && m.closed && m.cancelledCalls == 1 && requests.get() == 0)
    }
    @Test fun deadlineRejectsOutstandingDeliveryBeforeBlockedResponderIsReleased() = exercise { coroutineScope {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val body = response as Body
        respond = { entered.countDown(); check(release.await(10, TimeUnit.SECONDS)) }
        val s = session(deadline = 1000)
        val caller = async(Dispatchers.IO) {
            try { s.api.get(id(13), origin); false } catch (_: RestrictedActivityReadRejected) { true }
        }
        try {
            check(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            check(withTimeout(4000) { caller.await() })
            check(release.count == 1L && body.closes.get() == 0)
            val m = RestrictedActivitySaveFactory.metrics(s)
            check(m.expired && m.closed && m.deliveries == 0 && !s.admissionReady)
        } finally {
            release.countDown(); caller.cancelAndJoin(); s.close()
            check(withContext(Dispatchers.IO) { body.closedSignal.await(5, TimeUnit.SECONDS) })
        }
        check(body.closes.get() == 1)
    } }
    @Test fun concurrentCloseCannotConfirmBeforeCleanupOwnerFinishes() = exercise { coroutineScope {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val s = session(witness = { p -> if (p == ActivityReadPhase.CLEANUP_STARTED) {
            entered.countDown(); check(release.await(5, TimeUnit.SECONDS))
        } })
        val closing = async(Dispatchers.IO) { s.close() }
        try {
            check(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            check(RestrictedActivitySaveFactory.metrics(s).closed && !RestrictedActivitySaveFactory.metrics(s).cleanupComplete)
            check(!s.cleanupConfirmed && !s.admissionReady)
            s.close(); check(!s.cleanupConfirmed) // Concurrent non-owner closure must not publish confirmation.
            release.countDown(); withTimeout(5000) { closing.await() }
            check(s.cleanupConfirmed && RestrictedActivitySaveFactory.metrics(s).cleanupComplete && !s.admissionReady)
        } finally { release.countDown(); closing.cancelAndJoin(); s.close() }
    } }
    @Test fun productionAdmissionProbeIsIndependentlyWitnessedAndSocketFree() = exercise {
        val admission = AtomicInteger(); val clients = AtomicInteger(); val calls = AtomicInteger(); val terminal = AtomicInteger()
        var opened: ActivityContextReadSession? = null
        try {
            denied {
                val s = RestrictedActivitySaveFactory.productionAdmissionProbe(dao, c, origin,
                    ActivityContextFakeHttp { req -> terminal.incrementAndGet()
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("synthetic").body(Body(json().toByteArray())).build()
                    }) { phase -> when (phase) {
                        ActivityReadPhase.PRODUCTION_ADMISSION -> admission.incrementAndGet()
                        ActivityReadPhase.CLIENT_CONSTRUCTED -> clients.incrementAndGet()
                        ActivityReadPhase.CALL_REGISTERED -> calls.incrementAndGet()
                        else -> Unit
                    } }
                opened = s
                val raw = s.api.get(id(13), origin); raw.body()?.close(); raw.errorBody()?.close()
            }
        } finally { opened?.close() }
        check(admission.get() == 1 && clients.get() == 0 && calls.get() == 0 && terminal.get() == 0)
    }
    @Test fun duplicateResponseClosesOnlyDuplicateAndResumesOnce() = exercise {
        val first = response as Body; val duplicate = Body(json().toByteArray())
        val handled = CountDownLatch(1)
        val s = session(duplicate = { duplicate }, witness = { if (it == ActivityReadPhase.DUPLICATE_HANDLED) handled.countDown() })
        val raw = s.api.get(id(13), origin)
        check(withContext(Dispatchers.IO) { handled.await(5, TimeUnit.SECONDS) })
        check(duplicate.closes.get() == 1 && first.closes.get() == 0)
        raw.body().use { check(ActivityContextResponseBoundary.decode(checkNotNull(it)).cycle == id(13)) }
        s.close()
        val metrics = RestrictedActivitySaveFactory.metrics(s)
        check(metrics.deliveries == 1 && metrics.rejectedDeliveries == 1 && requests.get() == 1)
        check(first.closes.get() == 1 && s.cleanupConfirmed)
    }
    @Test fun callerCancellationDuringBlockedBodyReadDoesNotWaitForDeadline() = exercise { coroutineScope {
        val release = CountDownLatch(1); val body = Body(json().toByteArray(), gate = release)
        response = body; val s = session(); val raw = s.api.get(id(13), origin)
        val genuine = IOException("synthetic-unrelated-io"); var preserved = false
        try { cancellationAwareRead<Unit> { throw genuine } } catch (failure: IOException) { preserved = failure === genuine }
        check(preserved) // An unrelated active-context I/O error is never rewritten as cancellation.
        val activeClosure = RestrictedActivityReadRejected(); preserved = false
        try { cancellationAwareRead<Unit> { throw activeClosure } } catch (failure: RestrictedActivityReadRejected) { preserved = failure === activeClosure }
        check(preserved)
        val reader = async(Dispatchers.IO) { coroutineScope {
            val guardian = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { s.close() }
            }
            try { cancellationAwareRead { raw.body().use { ActivityContextResponseBoundary.decode(checkNotNull(it)) } } }
            finally { withContext(NonCancellable) { guardian.cancelAndJoin(); s.close() } }
        } }
        try {
            check(withContext(Dispatchers.IO) { body.reading.await(5, TimeUnit.SECONDS) })
            withTimeout(2000) { reader.cancelAndJoin() }
            var propagated = false
            try { reader.await() } catch (_: CancellationException) { propagated = true }
            awaitCleanup(s)
            check(propagated && reader.isCancelled && body.closes.get() == 1)
            check(!RestrictedActivitySaveFactory.metrics(s).expired && s.cleanupConfirmed && !s.admissionReady)
        } finally { release.countDown(); reader.cancelAndJoin(); s.close() }
    } }
}
