[CmdletBinding()]
param([switch]$Approved)
$ErrorActionPreference = 'Stop'
if (!$Approved) { throw 'PRODUCTION_SEAM_SOURCE_APPROVAL_REQUIRED' }
$root = 'C:\Users\SANTOSH\Documents\FarmInt'
Set-Location -LiteralPath $root
$oldPreference = $ErrorActionPreference
try { $ErrorActionPreference = 'Continue'; $head = @(& git rev-parse HEAD 2>&1); $exit = $LASTEXITCODE }
finally { $ErrorActionPreference = $oldPreference }
if ($exit -ne 0 -or $head.Count -ne 1 -or [string]$head[0] -cne '755ed0de12384648698587c73cabcdc62a74c88c') { throw 'REVIEWED_BASELINE_MISMATCH' }
$doc = 'docs/android-activity-production-integration-design.md'
$facade = 'app/src/main/java/com/agrios/app/data/repository/ActivitySaveOrchestrator.kt'
$pins = [ordered]@{
    $doc = '6412A5A7E7697E4FE3E97BA2E4D975A2B57464F4DBB30B85011E7B01E3F73198'
    $facade = '23FD2E87ADC671DE05CF58DB54E61769B5BA7A2F3D7156D0319A9986FBDA5759'
    'app/src/main/java/com/agrios/app/data/repository/ActivityContextIssuer.kt' = 'F01410FDB2E2695C6E7BE92BDCA1DCD3A8CC11C7FB2A2A8C5EB9A1E9F6302E3C'
    'app/src/main/java/com/agrios/app/data/remote/api/ActivityContextReadApi.kt' = '7AE6DFBEE4E138247C403967F304E4A6482AE9C9CE0BF81A6126DD010E9240B2'
    'app/src/main/java/com/agrios/app/data/repository/ActivityLocalSave.kt' = '0F6ABC2B51E4B2A0110A03BF2E096E0476AC2029257AFDAB5AD613AA6CAAF98D'
    'app/src/test/java/com/agrios/app/core/sync/ActivitySaveOrchestratorTest.kt' = 'B4579E41691C7F8F012D422C487094FACA3C0CAFD39CA90AEE22E2531009AE76'
    'app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivitySaveOrchestratorRoomHostTest.kt' = 'AFB79FF3B89151514349351BBC463DE482D771CFB57B34E73151D58C780AEDA0'
}
$utf8 = New-Object System.Text.UTF8Encoding($false, $true)
foreach ($p in $pins.Keys) {
    if ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -cne $pins[$p]) { throw 'ACCEPTED_INPUT_MISMATCH' }
}
function Replace-One([string]$Text, [string]$Old, [string]$New) {
    $Old = $Old.Replace("`r`n", "`n"); $New = $New.Replace("`r`n", "`n")
    if ([regex]::Matches($Text, [regex]::Escape($Old)).Count -ne 1) { throw 'EXTRACTION_ANCHOR_MISMATCH' }
    return $Text.Replace($Old, $New)
}
$oldFacade = $utf8.GetString([IO.File]::ReadAllBytes((Join-Path $root $facade))).Replace("`r`n", "`n")
$classStart = $oldFacade.IndexOf('/** Fake-only composition, one immutable operation. No production factory, scheduler or UI. */')
$companionStart = $oldFacade.LastIndexOf('    companion object {')
$typesStart = $oldFacade.IndexOf('internal enum class ActivitySaveAction')
if ($classStart -lt 0 -or $companionStart -le $classStart -or $typesStart -lt 0) { throw 'EXTRACTION_BOUNDARY_MISMATCH' }
$sources = [ordered]@{}
$engine = $oldFacade.Substring(0, $typesStart) + @'
/** A session owns delivery, bodies and cancellation cleanup; it cannot change frozen business intent. */
internal interface ActivityContextReadSession : java.io.Closeable {
    val api: ActivityContextReadApi
    val cleanupConfirmed: Boolean
    val admissionReady: Boolean
}
internal fun interface ActivityContextSessionFactory { fun open(): ActivityContextReadSession }

'@.Replace("`r`n","`n") + "`n" + $oldFacade.Substring($classStart, $companionStart - $classStart) + "}`n"
$engine = Replace-One $engine '/** Fake-only composition, one immutable operation. No production factory, scheduler or UI. */' '/** Shared reviewed algorithm; context-session construction is owned by separate restricted facades. */'
$engine = Replace-One $engine 'internal class ActivitySaveOrchestrator private constructor' 'internal class ActivitySaveEngine internal constructor'
$engine = Replace-One $engine 'private val responder: ActivityContextFakeHttp' 'private val sessions: ActivityContextSessionFactory'
$engine = Replace-One $engine '        val fake = ActivityContextFakeClient.create(dao, coordinator, responder)' @'
        val session = sessions.open()
        var guardian: Job? = null
'@
$engine = Replace-One $engine '        val grant = try {' @'
        val grant = try {
            // Child cancellation closes resources even while the issuer's IO reader is blocked.
            // Normal cleanup cancels/joins this guardian before releasing the owned session.
            guardian = CoroutineScope(currentCoroutineContext()).launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { session.close() }
            }
'@
$engine = Replace-One $engine '                    current(); return fake.api.get(cycle, origin)' '                    current(); return session.api.get(cycle, origin)'
$engine = Replace-One $engine '        } finally { fake.close() }' @'
        } finally {
            withContext(NonCancellable) { guardian?.cancelAndJoin(); session.close() }
        }
        if (!session.cleanupConfirmed || !session.admissionReady) returnContextDenied()
'@
$engine = Replace-One $engine '"ActivitySaveOrchestrator(REDACTED)"' '"ActivitySaveEngine(REDACTED)"'
$sources['app/src/main/java/com/agrios/app/data/repository/ActivitySaveEngine.kt'] = $engine
$newFacade = @'
/** Fake-only compatibility facade. No production overload or forwarding HTTP responder. */
internal class ActivitySaveOrchestrator private constructor(private val engine: ActivitySaveEngine) : java.io.Closeable {
    fun start(input: ActivitySaveDraft) = engine.start(input)
    suspend fun workerCancelled(ticket: ActivitySaveTicket) = engine.workerCancelled(ticket)
    suspend fun awaitWorker(ticket: ActivitySaveTicket) = engine.awaitWorker(ticket)
    fun cancel(ticket: ActivitySaveTicket) = engine.cancel(ticket)
    override fun close() = engine.close()
    suspend fun feedback(observed: QueueDispatchLease) = engine.feedback(observed)
    suspend fun authorize(result: ActivitySaveResult, action: ActivitySaveAction) = engine.authorize(result, action)
    fun follow(authority: ActivitySaveAuthority) = engine.follow(authority)
    internal fun frozenForTest() = engine.frozenForTest()
    override fun toString() = "ActivitySaveOrchestrator(REDACTED)"
    companion object {
        fun fake(dao: AuthDao, coordinator: SessionExpiryCoordinator, origin: QueueDispatchLease,
            responder: ActivityContextFakeHttp, persistence: ActivityLocalPersistence,
            notice: ActivityLocalNotification? = null, dispatcher: CoroutineDispatcher = Dispatchers.Default,
            monotonic: () -> Long = { System.nanoTime() / 1000000 }, ids: () -> String = { UUID.randomUUID().toString() },
            wallClock: () -> Long = System::currentTimeMillis,
            phase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> }, beforeAttach: () -> Unit = {}): ActivitySaveOrchestrator {
            val sessions = ActivityContextSessionFactory {
                val fake = ActivityContextFakeClient.create(dao, coordinator, responder)
                object : ActivityContextReadSession {
                    @Volatile private var closed = false
                    override val api = fake.api
                    override val cleanupConfirmed get() = closed
                    override val admissionReady get() = closed
                    override fun close() { fake.close(); closed = true }
                }
            }
            return ActivitySaveOrchestrator(ActivitySaveEngine(dao, coordinator, origin, sessions, persistence,
                notice, dispatcher, monotonic, ids, wallClock, phase, beforeAttach))
        }
    }
}
'@
$sources[$facade] = $oldFacade.Substring(0,$classStart) + $newFacade.Replace("`r`n","`n") + "`n"
$sources['app/src/main/java/com/agrios/app/data/repository/RestrictedActivitySaveFactory.kt'] = @'
package com.agrios.app.data.repository

import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.core.network.ApiConfig
import com.agrios.app.core.network.AuthInterceptor
import com.agrios.app.core.network.SessionRoutePolicy
import com.agrios.app.core.sync.ActivityWirePreparation
import com.agrios.app.core.sync.QueueDispatchLease
import com.agrios.app.data.local.dao.AuthDao
import com.agrios.app.data.remote.api.ActivityContextFakeHttp
import com.agrios.app.data.remote.api.ActivityContextReadApi
import java.io.IOException
import java.net.Proxy
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.*
import retrofit2.Response as ApiResponse

internal class RestrictedActivityReadRejected : IOException("ACTIVITY_CONTEXT_READ_REJECTED")
internal class ActivityReadMetrics(val calls: Int, val exchanges: Int, val ownedBodies: Int,
    val closedBodies: Int, val cancelledCalls: Int, val closed: Boolean, val expired: Boolean, val cleanupUnconfirmed: Boolean, val cleanupComplete: Boolean, val deliveries: Int, val rejectedDeliveries: Int) {
    override fun toString() = "ActivityReadMetrics(REDACTED)"
}
internal enum class ActivityExchangeProbe { VALID, URL, METHOD, LEASE, AUTH, ACTOR, TENANT, FOREIGN_CALL, FOREIGN_OPERATION, MISSING_GUARD }
internal enum class ActivityReadPhase { PRODUCTION_ADMISSION, CLIENT_CONSTRUCTED, CALL_REGISTERED, RESPONSE_TRACKED, BEFORE_HANDOFF, HANDOFF_RESUMED, DUPLICATE_HANDLED, EXPIRED, CLEANUP_STARTED, CLEANUP_FINISHED }

/** Uninstalled. No app registration, caller-controlled URL/client, notification, worker or POST. */
internal object RestrictedActivitySaveFactory {
    // Empty until a separately reviewed HTTPS configuration/deployment tranche authorizes an origin.
    private val approvedProductionOrigins = emptySet<String>()
    private val base get() = ApiConfig.BASE_URL.toHttpUrl()
    private fun need(ok: Boolean) { if (!ok) throw RestrictedActivityReadRejected() }
    private fun origin(synthetic: Boolean) {
        val b = base
        need(b.username.isEmpty() && b.password.isEmpty() && b.query == null && b.fragment == null && b.encodedPath.endsWith('/'))
        need(b.scheme in setOf("http", "https"))
        if (!synthetic) need(b.scheme == "https" && b.toString() in approvedProductionOrigins)
    }
    private fun route(request: Request) {
        val b = base; val u = request.url
        need(request.method == "GET" && request.body == null && u.scheme == b.scheme && u.host == b.host && u.port == b.port)
        need(u.username.isEmpty() && u.password.isEmpty() && u.query == null && u.fragment == null)
        val prefix = b.encodedPath + "crop-cycles/"
        need(u.encodedPath.startsWith(prefix) && u.encodedPath.endsWith("/activity-context"))
        val cycle = u.encodedPath.removePrefix(prefix).removeSuffix("/activity-context")
        need(ActivityContextResponseBoundary.canonicalId(cycle))
        need(SessionRoutePolicy.backendRequest(request) && SessionRoutePolicy.protected(request))
    }
    private fun same(a: QueueDispatchLease?, b: QueueDispatchLease) = a != null && a.coordinator === b.coordinator &&
        a.selected.epoch == b.selected.epoch && a.selected.state == b.selected.state
    private class Exchange(private val origin: QueueDispatchLease, private val url: HttpUrl) {
        val visits = AtomicInteger()
        private val consumed = AtomicBoolean(false)
        fun admit(request: Request, initial: Request) {
            route(request)
            need(initial.tag(Exchange::class.java) === this && request.tag(Exchange::class.java) === this)
            need(initial.url == url && initial.method == "GET" && request.url == url)
            need(same(request.tag(QueueDispatchLease::class.java), origin))
            need(request.header("Authorization") == "Bearer ${origin.selected.state.jwt}" &&
                request.header("X-Tenant-ID") == origin.selected.state.tenantId && request.header("X-Actor-ID") == origin.selected.state.userId)
            need(consumed.compareAndSet(false, true)); visits.incrementAndGet()
        }
    }
    fun uninstalled(db: AppDatabase, origin: QueueDispatchLease): ActivitySaveEngine = engine(db, origin, null)
    fun synthetic(db: AppDatabase, origin: QueueDispatchLease, terminal: ActivityContextFakeHttp,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        phase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> },
        ids: () -> String = { UUID.randomUUID().toString() }): ActivitySaveEngine = engine(db, origin, terminal, dispatcher, phase, ids)
    private fun engine(db: AppDatabase, origin: QueueDispatchLease, terminal: ActivityContextFakeHttp?,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        phase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> }, ids: () -> String = { UUID.randomUUID().toString() }): ActivitySaveEngine {
        need(origin.coordinator === db.sessionExpiry && db.sessionExpiry.owns(db.authDao()))
        val sessions = ActivityContextSessionFactory { Session(db.authDao(), db.sessionExpiry, origin, terminal, 15000, {}, null) }
        return ActivitySaveEngine(db.authDao(), db.sessionExpiry, origin, sessions,
            ActivityLocalRoomPersistence(QueuedActivityStore(db, ActivityWirePreparation().verifier())), null,
            dispatcher, { System.nanoTime() / 1000000 }, ids, System::currentTimeMillis, phase, {})
    }
    // This distinct test construction ALWAYS requires a terminal responder; it cannot open a socket.
    internal fun openSynthetic(dao: AuthDao, coordinator: SessionExpiryCoordinator, origin: QueueDispatchLease,
        terminal: ActivityContextFakeHttp, deadlineMillis: Long = 15000,
        witness: (ActivityReadPhase) -> Unit = {}, duplicateBodyForTest: (() -> ResponseBody)? = null): ActivityContextReadSession {
        need(deadlineMillis in 1L..15000L)
        return Session(dao, coordinator, origin, terminal, deadlineMillis, witness, duplicateBodyForTest)
    }
    // Structurally socket-free even if production origin validation later regresses:
    // the ONLY continuation after shared production admission requires terminal synthetic HTTP.
    internal fun productionAdmissionProbe(dao: AuthDao, coordinator: SessionExpiryCoordinator, origin: QueueDispatchLease,
        terminal: ActivityContextFakeHttp, witness: (ActivityReadPhase) -> Unit): ActivityContextReadSession {
        witness(ActivityReadPhase.PRODUCTION_ADMISSION)
        RestrictedActivitySaveFactory.origin(false)
        return Session(dao, coordinator, origin, terminal, 15000, witness, null)
    }
    internal fun inspectProductionOrigin(): Boolean = try { origin(false); true } catch (_: RestrictedActivityReadRejected) { false }
    internal fun inspectRoute(url: String, method: String = "GET"): Boolean = try {
        route(Request.Builder().url(url).method(method, null).build()); true
    } catch (_: Exception) { false }
    // Pure guard logic seam, not a client, API, permission or network construction capability.
    internal fun inspectExchanges(origin: QueueDispatchLease, probes: List<ActivityExchangeProbe>): List<Boolean> {
        val url = checkNotNull(base.resolve("crop-cycles/00000000-0000-0000-0000-000000000013/activity-context"))
        val guard = Exchange(origin, url)
        val initial = Request.Builder().url(url).tag(QueueDispatchLease::class.java, origin).tag(Exchange::class.java, guard).build()
        return probes.map { probe ->
            val b = initial.newBuilder().header("Authorization", "Bearer ${origin.selected.state.jwt}")
                .header("X-Tenant-ID", checkNotNull(origin.selected.state.tenantId)).header("X-Actor-ID", checkNotNull(origin.selected.state.userId))
            when (probe) {
                ActivityExchangeProbe.URL -> b.url(checkNotNull(base.resolve("crop-cycles/00000000-0000-0000-0000-000000000099/activity-context")))
                ActivityExchangeProbe.METHOD -> b.head()
                ActivityExchangeProbe.LEASE -> b.tag(QueueDispatchLease::class.java, null)
                ActivityExchangeProbe.AUTH -> b.header("Authorization", "Bearer synthetic-changed-credential")
                ActivityExchangeProbe.ACTOR -> b.header("X-Actor-ID", "00000000-0000-0000-0000-000000000099")
                ActivityExchangeProbe.TENANT -> b.header("X-Tenant-ID", "00000000-0000-0000-0000-000000000098")
                ActivityExchangeProbe.FOREIGN_CALL -> b.tag(Exchange::class.java, Exchange(origin, url))
                ActivityExchangeProbe.FOREIGN_OPERATION -> {
                    val foreign = QueueDispatchLease(origin.coordinator,
                        com.agrios.app.core.auth.SessionLease(origin.selected.state, origin.selected.epoch + 1))
                    b.tag(QueueDispatchLease::class.java, foreign).tag(Exchange::class.java, Exchange(foreign, url))
                }
                ActivityExchangeProbe.MISSING_GUARD -> b.tag(Exchange::class.java, null)
                else -> Unit
            }
            val request = b.build()
            // Foreign operation supplies a mutually consistent alien tag AND initial request;
            // it still cannot use this operation's guard.
            val nativeInitial = if (probe == ActivityExchangeProbe.FOREIGN_OPERATION) request else initial
            try { guard.admit(request, nativeInitial); true } catch (_: RestrictedActivityReadRejected) { false }
        }
    }
    internal fun metrics(session: ActivityContextReadSession): ActivityReadMetrics = (session as Session).metrics()
    internal fun policyForTest(session: ActivityContextReadSession): Boolean = (session as Session).policy()

    private class Session(dao: AuthDao, private val coordinator: SessionExpiryCoordinator,
        private val bound: QueueDispatchLease, terminal: ActivityContextFakeHttp?, private val deadlineMillis: Long,
        private val witness: (ActivityReadPhase) -> Unit, private val duplicateBodyForTest: (() -> ResponseBody)?) : ActivityContextReadSession {
        private val lock = Any()
        private var closed = false
        private var expired = false
        private var cleanupComplete = false
        private var responseDelivered = false
        private var consumptionComplete = false
        private var deliveredBody: ResponseBody? = null
        private var pending: CancellableContinuation<ApiResponse<ResponseBody>>? = null
        private val deliveryCount = AtomicInteger()
        private val rejectedCount = AtomicInteger()
        private val duplicated = AtomicBoolean(false)
        private val cleanupFailed = AtomicBoolean(false)
        private val claimed = AtomicBoolean(false)
        private val delivered = AtomicBoolean(false)
        private val calls = IdentityHashMap<Call, Boolean>()
        private val bodies = IdentityHashMap<OwnedBody, Boolean>()
        private val created = AtomicInteger(); private val visits = AtomicInteger(); private val closedBodies = AtomicInteger(); private val cancelled = AtomicInteger()
        @Volatile private var deadline = Long.MAX_VALUE
        private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "activity-context-deadline").apply { isDaemon = true } }
        private val client: OkHttpClient
        init {
            origin(terminal != null)
            need(coordinator.owns(dao) && bound.coordinator === coordinator)
            val builder = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE).proxy(Proxy.NO_PROXY)
                .cookieJar(CookieJar.NO_COOKIES).cache(null).callTimeout(15, TimeUnit.SECONDS)
                .connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    if (response.code == 200) response else {
                        response.body?.close()
                        response.newBuilder().removeHeader("Content-Length").removeHeader("Content-Encoding")
                            .body(ByteArray(0).toResponseBody()).build()
                    }
                }.addInterceptor(AuthInterceptor(dao, coordinator))
            if (terminal != null) builder.addInterceptor { chain ->
                admit(chain.request(), chain.call().request())
                track(terminal.respond(chain.request())) ?: throw RestrictedActivityReadRejected()
            }
            builder.addNetworkInterceptor { chain ->
                admit(chain.request(), chain.call().request())
                track(chain.proceed(chain.request())) ?: throw RestrictedActivityReadRejected()
            }
            client = builder.build()
            witness(ActivityReadPhase.CLIENT_CONSTRUCTED)
        }
        private fun admit(request: Request, initial: Request) {
            ensureOpen()
            need(runBlocking { coordinator.isCurrentLease(bound.selected) })
            val guard = initial.tag(Exchange::class.java) ?: throw RestrictedActivityReadRejected()
            guard.admit(request, initial); visits.incrementAndGet()
        }
        private fun ensureOpen() { synchronized(lock) { need(!closed && System.nanoTime() <= deadline) } }
        private fun track(response: okhttp3.Response): okhttp3.Response? {
            val body = response.body ?: return response
            if (body is OwnedBody) { synchronized(lock) { if (!closed && body in bodies) return response }; body.close(); return null }
            val owned = OwnedBody(body)
            val accepted = synchronized(lock) { if (closed) false else { bodies[owned] = true; true } }
            if (!accepted) { owned.close(); return null }
            return response.newBuilder().body(owned).build()
        }
        private inner class OwnedBody(private val delegate: ResponseBody) : ResponseBody() {
            private val once = AtomicBoolean(false)
            private var count = 0L
            private val input = lazy {
                object : ForwardingSource(delegate.source()) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        ensureOpen()
                        val n = super.read(sink, minOf(byteCount, 8192L))
                        if (n > 0) { count += n; need(count <= ActivityContextResponseBoundary.BODY) }
                        ensureOpen()
                        if (n < 0) synchronized(lock) {
                            if (!closed && deliveredBody === this@OwnedBody) consumptionComplete = true
                        }
                        return n
                    }
                    override fun close() { this@OwnedBody.close() }
                }.buffer()
            }
            override fun contentType() = delegate.contentType()
            override fun contentLength() = delegate.contentLength()
            override fun source(): BufferedSource { need(!once.get()); return input.value }
            override fun close() {
                if (once.compareAndSet(false, true)) {
                    try {
                        if (input.isInitialized()) input.value.close()
                        // ResponseBody.close may suppress IOExceptions; source.close must confirm cleanup.
                        delegate.source().close(); synchronized(lock) { bodies.remove(this) }; closedBodies.incrementAndGet()
                    } catch (_: Exception) { cleanupFailed.set(true) }
                }
            }
        }
        private fun takeDelivery(success: Boolean, body: ResponseBody? = null): CancellableContinuation<ApiResponse<ResponseBody>>? = synchronized(lock) {
            val continuation = pending
            if (continuation == null || (success && closed) || !delivered.compareAndSet(false, true)) null
            else {
                pending = null
                if (success) { responseDelivered = true; deliveredBody = body }
                continuation
            }
        }
        private fun rejectDelivery() { takeDelivery(false)?.resumeWithException(RestrictedActivityReadRejected()) }
        @OptIn(ExperimentalCoroutinesApi::class)
        private fun deliver(result: ApiResponse<ResponseBody>): Boolean {
            val continuation = takeDelivery(true, result.body() ?: result.errorBody())
            if (continuation == null) {
                rejectedCount.incrementAndGet(); result.body()?.close(); result.errorBody()?.close(); return false
            }
            deliveryCount.incrementAndGet()
            continuation.resume(result) { _ -> close() }
            return true
        }
        override val api = object : ActivityContextReadApi {
            override suspend fun get(cycle: String, origin: QueueDispatchLease): ApiResponse<ResponseBody> = try {
                read(cycle, origin)
            } catch (e: CancellationException) { close(); throw e }
            catch (_: Exception) { close(); throw RestrictedActivityReadRejected() }
            @OptIn(ExperimentalCoroutinesApi::class)
            private suspend fun read(cycle: String, origin: QueueDispatchLease): ApiResponse<ResponseBody> {
                currentCoroutineContext().ensureActive()
                need(same(origin, bound) && ActivityContextResponseBoundary.canonicalId(cycle))
                need(coordinator.isCurrentLease(bound.selected)); ensureOpen(); need(claimed.compareAndSet(false, true))
                val url = checkNotNull(base.resolve("crop-cycles/$cycle/activity-context"))
                val permit = Exchange(bound, url)
                val request = Request.Builder().url(url).tag(QueueDispatchLease::class.java, origin).tag(Exchange::class.java, permit).build()
                route(request)
                deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMillis)
                return suspendCancellableCoroutine { continuation ->
                    val registered = synchronized(lock) {
                        if (closed) false else { need(pending == null); pending = continuation; true }
                    }
                    continuation.invokeOnCancellation { close() }
                    if (!registered) { continuation.resumeWithException(RestrictedActivityReadRejected()); return@suspendCancellableCoroutine }
                    val call = client.newCall(request); created.incrementAndGet()
                    val active = synchronized(lock) { if (closed) false else { calls[call] = true; true } }
                    if (!active) { call.cancel(); rejectDelivery(); return@suspendCancellableCoroutine }
                    try {
                        witness(ActivityReadPhase.CALL_REGISTERED); ensureOpen()
                        timer.schedule({
                            val expire = synchronized(lock) { if (closed) false else { expired = true; true } }
                            if (expire) { try { witness(ActivityReadPhase.EXPIRED) } finally { close() } }
                        }, deadlineMillis, TimeUnit.MILLISECONDS)
                        call.enqueue(object : Callback {
                            override fun onFailure(call: Call, e: IOException) {
                                close()
                                rejectDelivery()
                            }
                            override fun onResponse(call: Call, response: okhttp3.Response) {
                                if (delivered.get()) {
                                    rejectedCount.incrementAndGet()
                                    val alreadyOwned = synchronized(lock) { response.body === deliveredBody }
                                    if (!alreadyOwned) track(response)?.close()
                                    witness(ActivityReadPhase.DUPLICATE_HANDLED)
                                    return
                                }
                                var raw: okhttp3.Response? = response
                                try {
                                    raw = track(response)
                                    if (raw == null) throw RestrictedActivityReadRejected()
                                    witness(ActivityReadPhase.RESPONSE_TRACKED); ensureOpen()
                                    val body = raw.body ?: throw RestrictedActivityReadRejected()
                                    // Native OkHttp adapter avoids Retrofit's unsuccessful-body buffering entirely.
                                    val result: ApiResponse<ResponseBody> = if (raw.isSuccessful) ApiResponse.success(body, raw) else ApiResponse.error(body, raw)
                                    witness(ActivityReadPhase.BEFORE_HANDOFF); ensureOpen()
                                    if (!deliver(result)) return
                                    witness(ActivityReadPhase.HANDOFF_RESUMED)
                                    if (duplicateBodyForTest != null && duplicated.compareAndSet(false, true)) {
                                        onResponse(call, response.newBuilder().body(duplicateBodyForTest.invoke()).build())
                                    }
                                } catch (_: Exception) {
                                    raw?.close(); close()
                                    rejectDelivery()
                                }
                            }
                        })
                    } catch (_: Exception) {
                        close(); rejectDelivery()
                    }
                }
            }
        }
        override fun close() {
            val retained = synchronized(lock) {
                if (closed) return
                closed = true
                val continuation = pending; pending = null; delivered.set(true)
                Triple(calls.keys.toList(), bodies.keys.toList(), continuation)
            }
            // Resolve undelivered reads BEFORE cleanup, which may itself be blocked.
            // No dependency on a native callback returning from an interceptor/responder.
            retained.third?.resumeWithException(RestrictedActivityReadRejected())
            try {
                witness(ActivityReadPhase.CLEANUP_STARTED)
                retained.first.forEach { try { it.cancel(); cancelled.incrementAndGet() } catch (_: Exception) { cleanupFailed.set(true) } }
                retained.second.forEach { try { it.close() } catch (_: Exception) { cleanupFailed.set(true) } }
                try { timer.shutdownNow(); client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll() }
                catch (_: Exception) { cleanupFailed.set(true) }
                witness(ActivityReadPhase.CLEANUP_FINISHED)
            } catch (failure: Throwable) {
                cleanupFailed.set(true)
                if (failure !is Exception) throw failure
            } finally {
                synchronized(lock) { calls.clear(); cleanupComplete = true }
            }
        }
        override val cleanupConfirmed get() = synchronized(lock) { closed && cleanupComplete && bodies.isEmpty() && !cleanupFailed.get() }
        override val admissionReady get() = synchronized(lock) {
            closed && cleanupComplete && bodies.isEmpty() && !cleanupFailed.get() && !expired && responseDelivered && consumptionComplete
        }
        fun policy() = !client.followRedirects && !client.followSslRedirects && !client.retryOnConnectionFailure &&
            client.authenticator === Authenticator.NONE && client.proxyAuthenticator === Authenticator.NONE &&
            client.cookieJar === CookieJar.NO_COOKIES && client.cache == null && client.proxy == Proxy.NO_PROXY &&
            client.callTimeoutMillis == 15000 && client.connectTimeoutMillis == 15000 && client.readTimeoutMillis == 15000
        fun metrics(): ActivityReadMetrics = synchronized(lock) {
            ActivityReadMetrics(created.get(), visits.get(), bodies.size, closedBodies.get(), cancelled.get(), closed, expired, cleanupFailed.get(), cleanupComplete, deliveryCount.get(), rejectedCount.get())
        }
    }
}
'@
$sources['app/src/test/java/com/agrios/app/core/sync/ActivitySaveProductionBoundaryTest.kt'] = @'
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
'@
$sources['app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivitySaveProductionRoomHostTest.kt'] = @'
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
'@
$append = @'

## Uninstalled runtime-seam source checkpoint

Accepted design pin: 6412A5A7E7697E4FE3E97BA2E4D975A2B57464F4DBB30B85011E7B01E3F73198.
Android baseline: 755ed0de12384648698587c73cabcdc62a74c88c.
This checkpoint authors source only; no generator/build/test/database/network/Git
execution is claimed by the source definitions below.

ActivitySaveEngine is a statically reproducible extraction from the pinned accepted
orchestrator. The old top-level result/draft/ticket/authority types and fake facade
signatures remain in ActivitySaveOrchestrator.kt. The same controller algorithm is
used by both facades. Extraction changes context-session ownership/cleanup, not the
authority, cancellation, uncertainty, ID or receipt state machines. Existing 31+11
test sources remain byte-identical. Their future compatibility execution requires
separate approval; their earlier pass does not prove this extraction at runtime.
Historical source generators remain untouched and must not be rerun against targets.

The shared session interface owns its API and cleanup confirmation. An operation-owned
child guardian closes that session on cancellation even while the issuer's IO reader
is blocked; normal protected cleanup cancels/joins it and closes idempotently. A valid
context read with unconfirmed resource cleanup is not allowed to reach preparation.
No protected network acquisition region is introduced.

RestrictedActivitySaveFactory is uninstalled, with no UI/worker/app registration and
null insertion notification. Its production HTTPS-origin approval set is intentionally
EMPTY. Current emulator HTTP therefore cannot open a production read session or call.
No alternate URL, arbitrary client, trust override or runtime enablement switch exists.
Shared ApiConfig/SessionRoutePolicy/auth sources are not changed.

The restricted session privately builds one configured OkHttp client and implements
the existing ActivityContextReadApi using native asynchronous OkHttp plus a raw
retrofit2.Response view. It does NOT use Retrofit's response converter/unsuccessful
body-buffering layer. This construction choice keeps ownership across cancellable
delivery explicit; the declared GET/lease/response contract is unchanged. Non-200
content is discarded after protected-401 handling and before the response view is
handed to the issuer. Successful bytes still use the closed strict response reader.

One internal exchange permit is minted per owned Call, checked before request send,
bound to initial call/URL/method/original lease and exact injected headers. Missing,
changed or consumed state rejects. Redirects, connection retry, authenticators,
proxy credentials, ambient cookies/cache and system proxy fallback are disabled.
The production network interceptor and synthetic terminal path use the same admission
logic; the latter cannot call proceed. Per-session API reuse cannot mint another Call.

Calls and bodies are registered under a short non-suspending ownership lock, never a
session lock. Cancellation/closure rejects and closes late responses; delivery is
single-claimed with prompt-cancellation cleanup. A watchdog bounds header plus body
consumption independently of response handoff. Read sizes are bounded, decoded body
bytes are capped and body/source cleanup failures remain fixed nonsecret metrics.
Unconfirmed cleanup fails admission rather than enabling another request.

The synthetic test factory REQUIRES a terminal responder. Pure route/exchange probes
are not networking/permission factories. Configuration, scripted guard and terminal
response tests are not wire-level proof of actual HTTP follow-up, gzip negotiation,
TLS, cancellation behavior over sockets or deployed backend interoperability.
Those separate gates remain open prerequisites, not claims established by source.

New regression inventory is printed by the generator from its literal sources.
Boundary coverage includes origin denial, route/flag/header agreement, one exchange,
resource/deadline and delivery races, error disposal and strict body caps. Room
coverage includes actual paired storage, cleanup-denied admission, original-session
isolation and the exact existing coordinator/AppDatabase verifier-less recovery path.
That recovery test requires INTEGRITY_HELD with immutable proof preserved, no new
claims/transmission and idempotent repeat protection. It does not install a verifier
globally, release holds or silently alter generic recovery.

Seven-file scope: shared engine, preserved fake facade, uninstalled restricted factory,
new boundary and Room tests, this document and the new operator source generator.
No existing 42-method test sources, schema/storage/wire/issuer/recovery/dispatch/auth,
origin configuration, forms/navigation, workers or historical generators are changed.
No compiled mapping, binary linkage or runtime acceptance is claimed yet.

Next gate: independent WSL read-only source review. Then request separate exact-class
offline execution approval for new methods and the explicit 42-method compatibility
inventory. No broad suite, migration, sockets, backend/service/device or production
configuration operation is authorized. Preserve build output/evidence outside commits.

Production origin/deployment, wire-level verification, recovery-policy decision,
operation recreation/process-death/multi-window handling, UI installation and outbound
synchronization remain separately gated. No production readiness is implied.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

### Authoritative source-review ownership corrections

The session now owns its outstanding delivery continuation. Timeout/closure claims
and rejects an undelivered read exactly once BEFORE potentially blocking cleanup,
independently of a responder/interceptor ever returning. Late/duplicate callbacks
cannot resume it again; their distinct bodies are closed without closing the already
delivered body. Cancellation during a blocked body read has its own regression,
separate from deadline expiration and cancellable header handoff.

Closure initiation and final cleanup publication are distinct. Only the cleanup owner
publishes cleanupComplete after required cancellation/disposal/shutdown actions; a
concurrent close cannot confirm unfinished work. cleanupConfirmed also requires no
known unclosed bodies or cleanup failures. It does not claim thread/JVM termination.
Read admission is stronger: complete consumption of the delivered body, successful
delivery, confirmed cleanup AND no expiry are required. An expired but eventually
clean session cannot authorize preparation or allocate identities.

Production admission tests no longer invoke the potentially network-capable uninstalled
factory. A separate probe executes the SAME production-origin admission and requires
terminal synthetic transport even if that admission regresses. Independent witnesses
count origin admission, client construction and call registration. The current origin
must reject before either construction; this is not a counter on an unused fake engine.

Exchange probes independently reject alien per-call/per-operation guard state and
changed credential, actor and tenant headers. Synthetic callback/delivery and guarded
construction evidence remain distinct from future socket-level follow-up verification.
Verifier-less recovery now independently hashes retained canonical UTF-8 with JDK
SHA-256 before/after both recovery passes, in addition to exact paired proof assertions.
All compatibility test sources and historical generators remain unchanged. No actual
network, build, test, database or production enablement is authorized by this correction.
'@
foreach ($p in $sources.Keys) {
    if ($p -cne $facade -and (Test-Path -LiteralPath $p)) { throw 'TARGET_EXISTS_DO_NOT_RERUN' }
    $text = $sources[$p].Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n"
    if ($text.Contains("`r") -or $text -match '(?m)[ \t]+$') { throw 'SOURCE_FORMAT_INVALID' }
    $null = $utf8.GetBytes($text)
}
$originalDoc = $utf8.GetString([IO.File]::ReadAllBytes((Join-Path $root $doc)))
$backup = Join-Path $root ('app\build\production-seam-source-backup-' + [guid]::NewGuid())
[IO.Directory]::CreateDirectory($backup) | Out-Null
foreach ($p in @($doc,$facade)) { [IO.File]::Copy((Join-Path $root $p), (Join-Path $backup ([IO.Path]::GetFileName($p))), $false) }
foreach ($p in $pins.Keys) {
    if ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -cne $pins[$p]) { throw 'INPUT_CHANGED_BEFORE_WRITE' }
}
foreach ($p in $sources.Keys) {
    $path = Join-Path $root $p
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($path)) | Out-Null
    $bytes = $utf8.GetBytes($sources[$p].Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n")
    if ($p -ceq $facade) { [IO.File]::WriteAllBytes($path, $bytes) } else {
        $stream = [IO.File]::Open($path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try { $stream.Write($bytes, 0, $bytes.Length) } finally { $stream.Dispose() }
    }
}
[IO.File]::WriteAllText((Join-Path $root $doc), $originalDoc.Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n" + $append.Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n", $utf8)
foreach ($p in $pins.Keys) {
    if ($p -cne $doc -and $p -cne $facade -and (Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -cne $pins[$p]) { throw 'CLOSED_INPUT_CHANGED' }
}
foreach ($p in @($sources.Keys) + @($doc, 'tools/prepare-reviewed-activity-production-seam-source.ps1')) {
    "$p sha256=$((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash)"
}
foreach ($p in $sources.Keys) {
    if ($p -match 'Test.kt$') { "authored_methods=$(([regex]::Matches($sources[$p], '@Test fun ')).Count) source=$p" }
}
'ACTIVITY_PRODUCTION_SEAM_SOURCE_WRITTEN_REQUIRES_INDEPENDENT_REVIEW'
"backup_directory=$backup"
'review_scope=7 source_targets=5 compatibility_methods_unchanged=42 builds=0 tests=0 database_opens=0 network_calls=0 git_mutations=0'
'Do not rerun this generator. Preserve partial results on failure and stop for review.'
