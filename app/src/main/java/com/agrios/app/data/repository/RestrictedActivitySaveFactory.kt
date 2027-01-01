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
