[CmdletBinding()]
param([switch]$Approved)
$ErrorActionPreference = 'Stop'
if (!$Approved) { throw 'ORCHESTRATION_SOURCE_APPROVAL_REQUIRED' }
$root = 'C:\Users\SANTOSH\Documents\FarmInt'
Set-Location -LiteralPath $root
$old = $ErrorActionPreference
try { $ErrorActionPreference = 'Continue'; $head = @(& git rev-parse HEAD 2>&1); $code = $LASTEXITCODE }
finally { $ErrorActionPreference = $old }
if ($code -ne 0 -or $head.Count -ne 1 -or [string]$head[0] -cne '2862c2644b250d23f30a993fe5fb2b4711c2c77b') { throw 'BASELINE_MISMATCH' }
$doc = 'docs/android-activity-local-save-orchestration-design.md'
$pins = [ordered]@{
    $doc = '0E52D52B0BE6F76BC03046FDE1CB8EC63BD052CD906C14E2AA1F36719070034C'
    'app/src/main/java/com/agrios/app/data/repository/ActivityLocalSave.kt' = '0F6ABC2B51E4B2A0110A03BF2E096E0476AC2029257AFDAB5AD613AA6CAAF98D'
    'app/src/main/java/com/agrios/app/data/repository/ActivityContextIssuer.kt' = 'F01410FDB2E2695C6E7BE92BDCA1DCD3A8CC11C7FB2A2A8C5EB9A1E9F6302E3C'
    'app/src/main/java/com/agrios/app/data/remote/api/ActivityContextReadApi.kt' = '7AE6DFBEE4E138247C403967F304E4A6482AE9C9CE0BF81A6126DD010E9240B2'
}
$utf8 = New-Object System.Text.UTF8Encoding($false, $true)
foreach ($p in $pins.Keys) {
    if ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -cne $pins[$p]) { throw 'REVIEWED_INPUT_MISMATCH' }
}
$sources = [ordered]@{}
$sources['app/src/main/java/com/agrios/app/data/repository/ActivitySaveOrchestrator.kt'] = @'
package com.agrios.app.data.repository

import com.agrios.app.core.auth.RecoveryPhase
import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.core.sync.QueueDispatchLease
import com.agrios.app.data.local.dao.AuthDao
import com.agrios.app.data.remote.api.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

internal enum class ActivitySaveAction { START, RESTART, RESUME, RETRY, RECONCILE }
internal enum class ActivitySavePhase { ENTERED, BEFORE_ISSUE, ISSUER_CAPTURE, READ_ORIGIN_REJECTED, BEFORE_OBSERVE, AFTER_GRANT, AFTER_PREPARE, BEFORE_CORE, REGISTERED, PROTECTED, BEFORE_FEEDBACK }
internal enum class ActivitySaveDetail { COMPLETE, CONTEXT_DENIED, PREPARATION_DENIED, CANCELLED, NEVER_ENTERED, OBSERVATION_UNAVAILABLE }
internal enum class ActivitySaveDisposition { NO_COMMAND, PREPARED_NOT_SAVED, ROLLED_BACK, OUTCOME_UNCONFIRMED, SAVED_LOCALLY, ALREADY_RETAINED }
internal enum class ActivitySaveFeedback { SAVED_PENDING_NOT_CONFIRMED, ALREADY_LOCAL_STATUS_UNKNOWN, NOT_SAVED, UNCONFIRMED_DO_NOT_REPLACE, UNAVAILABLE }
internal class ActivitySaveRejected : IllegalStateException("ACTIVITY_ORCHESTRATION_REJECTED")
internal class ActivitySaveDraft(val cycle: String, val stage: String, val expectedFarmer: String?, fields: Map<String, String?>) {
    private val retained = fields.toMap()
    val fields get() = retained.toMap()
    fun snapshot() = ActivitySaveDraft(cycle, stage, expectedFarmer, retained)
    internal fun matches(other: ActivitySaveDraft) = cycle == other.cycle && stage == other.stage &&
        expectedFarmer == other.expectedFarmer && retained == other.retained
    override fun toString() = "ActivitySaveDraft(REDACTED)"
}
internal class ActivitySaveResult internal constructor(internal val owner: Any, internal val attempt: Any,
    val disposition: ActivitySaveDisposition, val detail: ActivitySaveDetail, val registered: Boolean,
    val latestCoreState: ActivityLocalState?) {
    override fun toString() = "ActivitySaveResult(REDACTED)"
}
internal class ActivitySaveTicket internal constructor(internal val owner: Any, internal val attempt: Any,
    private val done: Deferred<ActivitySaveResult>) {
    suspend fun await(): ActivitySaveResult = done.await() // Cancelling a waiter never cancels owned work.
    override fun toString() = "ActivitySaveTicket(REDACTED)"
}
internal class ActivitySaveAuthority internal constructor(internal val owner: Any, internal val previous: Any,
    internal val action: ActivitySaveAction, internal val core: ActivityLocalOutcome?) {
    override fun toString() = "ActivitySaveAuthority(REDACTED)"
}

/** Fake-only composition, one immutable operation. No production factory, scheduler or UI. */
internal class ActivitySaveOrchestrator private constructor(private val dao: AuthDao,
    private val coordinator: SessionExpiryCoordinator, private val origin: QueueDispatchLease,
    private val responder: ActivityContextFakeHttp, private val persistence: ActivityLocalPersistence,
    private val notice: ActivityLocalNotification?, dispatcher: CoroutineDispatcher,
    private val monotonic: () -> Long, private val ids: () -> String, private val wallClock: () -> Long,
    private val phase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit,
    private val beforeAttach: () -> Unit) : java.io.Closeable {
    private val lock = Any() // Never hold across command/session APIs, callbacks or suspension.
    private val identity = Any()
    private val supervisor = SupervisorJob()
    // Failures remain observable on the owned job; never print raw coroutine failures.
    private val scope = CoroutineScope(supervisor + dispatcher + CoroutineExceptionHandler { _, _ -> })
    private class Attempt(val action: ActivitySaveAction, val display: Long, val baseline: ActivityLocalOutcome?) {
        val entered = AtomicBoolean(false)
        val terminal = AtomicReference<ActivitySaveResult?>(null)
        val done = CompletableDeferred<ActivitySaveResult>()
        val attached = CompletableDeferred<Job?>()
        @Volatile var job: Job? = null
        @Volatile var cancelRequested = false
        @Volatile var registered = false
        @Volatile var protected = false
        @Volatile var issuer: ActivityContextIssuer? = null
        @Volatile var observed: ActivityLocalOutcome? = null
        lateinit var ticket: ActivitySaveTicket
    }
    private var draft: ActivitySaveDraft? = null
    private var first: Attempt? = null
    private var active: Attempt? = null
    private var permit: ActivitySaveAuthority? = null
    private var generation = 0L
    private var closed = false
    private var command: ActivityLocalSave? = null
    private var lastCore: ActivityLocalOutcome? = null
    private var uncertain = false // Operation-level: a later transaction rollback does not clear it.
    private var coreAuthorityBlocked = false // Historical tokens are not current proof after lost fresh-attempt observation.
    private var receipt: ActivityLocalReceipt? = null
    private var feedback: ActivitySaveFeedback? = null
    private val coreWindow = AtomicReference<Attempt?>(null)
    private fun nextGeneration(): Long {
        if (generation == Long.MAX_VALUE) throw ActivitySaveRejected()
        generation++; feedback = null; return generation
    }
    private fun make(action: ActivitySaveAction): Attempt {
        val a = Attempt(action, nextGeneration(), lastCore)
        a.ticket = ActivitySaveTicket(identity, a, a.done); active = a; return a
    }
    fun start(input: ActivitySaveDraft): ActivitySaveTicket {
        var launch: Attempt? = null
        val ticket = synchronized(lock) {
            if (closed) throw ActivitySaveRejected()
            val original = first
            if (original != null) {
                if (draft?.matches(input) != true) throw ActivitySaveRejected()
                checkNotNull(active).ticket // New arrivals bind current work; already-issued tickets never migrate.
            } else {
                draft = input.snapshot()
                make(ActivitySaveAction.START).also { first = it; launch = it }.ticket
            }
        }
        launch?.let(::attach)
        return ticket
    }
    private fun attach(a: Attempt) {
        try {
            beforeAttach() // Fake-only deterministic registration/attachment test seam; outside locks.
            val job = scope.launch(start = CoroutineStart.LAZY) { work(a) }
            job.invokeOnCompletion {
                // Independent synchronous fallback, installed before start, even for an already-cancelled job.
                if (a.terminal.get() == null) finish(a,
                    if (a.entered.get()) ActivitySaveDetail.OBSERVATION_UNAVAILABLE else ActivitySaveDetail.NEVER_ENTERED,
                    a.entered.get())
            }
            val cancel = synchronized(lock) { a.job = job; closed || a.cancelRequested }
            // join() starts a lazy coroutine. Resolve pending cancellation/start BEFORE
            // exposing a joinable job to worker observers.
            if (cancel) job.cancel() else job.start()
            a.attached.complete(job)
        } catch (failure: Throwable) {
            finish(a, if (a.entered.get()) ActivitySaveDetail.OBSERVATION_UNAVAILABLE else ActivitySaveDetail.NEVER_ENTERED, a.entered.get())
            a.attached.complete(null)
            if (failure !is Exception) throw failure
        }
    }
    private fun attempt(ticket: ActivitySaveTicket): Attempt {
        if (ticket.owner !== identity) throw ActivitySaveRejected()
        return (ticket.attempt as? Attempt)?.takeIf { it.ticket === ticket } ?: throw ActivitySaveRejected()
    }
    suspend fun workerCancelled(ticket: ActivitySaveTicket): Boolean {
        val job = attempt(ticket).attached.await() ?: return false
        job.join(); return job.isCancelled
    }
    suspend fun awaitWorker(ticket: ActivitySaveTicket) { attempt(ticket).attached.await()?.join() }
    fun cancel(ticket: ActivitySaveTicket) {
        val a = attempt(ticket)
        synchronized(lock) { a.cancelRequested = true; if (active === a) nextGeneration() }
        a.issuer?.invalidate(); a.job?.cancel()
    }
    override fun close() {
        val a = synchronized(lock) { closed = true; feedback = null; active?.also { it.cancelRequested = true } }
        a?.issuer?.invalidate(); supervisor.cancel() // Registered lazy workers still run their fallback.
    }
    private suspend fun current() {
        currentCoroutineContext().ensureActive()
        val valid = try { origin.coordinator === coordinator && coordinator.owns(dao) &&
            origin.selected.state.role == "FARMER" && coordinator.isCurrentLease(origin.selected) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        if (!valid) throw ActivitySaveRejected()
    }
    private fun sameOrigin(other: QueueDispatchLease) = other.coordinator === coordinator &&
        other.selected.state == origin.selected.state && other.selected.epoch == origin.selected.epoch
    private suspend fun corePhase(p: ActivityLocalPhase) {
        val a = coreWindow.get() ?: return // BEFORE_FEEDBACK is mapped separately.
        when (p) {
            ActivityLocalPhase.REGISTERED -> {
                synchronized(lock) { a.registered = true; coreAuthorityBlocked = true; permit = null }
                phase(ActivitySavePhase.REGISTERED, a.action)
            }
            ActivityLocalPhase.PROTECTED -> { a.protected = true; phase(ActivitySavePhase.PROTECTED, a.action) }
            else -> Unit
        }
    }
    private suspend fun prepare(a: Attempt): ActivityLocalSave {
        val input = synchronized(lock) { checkNotNull(draft).snapshot() }
        current(); phase(ActivitySavePhase.BEFORE_ISSUE, a.action); current()
        val fake = ActivityContextFakeClient.create(dao, coordinator, responder)
        val grant = try {
            val boundApi = object : ActivityContextReadApi {
                override suspend fun get(cycle: String, origin: QueueDispatchLease): retrofit2.Response<okhttp3.ResponseBody> {
                    if (!sameOrigin(origin)) {
                        phase(ActivitySavePhase.READ_ORIGIN_REJECTED, a.action)
                        throw ActivitySaveRejected()
                    }
                    current(); return fake.api.get(cycle, origin)
                }
            }
            val issuer = ActivityContextIssuer(dao, coordinator, boundApi, monotonic)
            a.issuer = issuer
            current()
            // Explicit witness after the last controller lease check, before issuer capture.
            // A replacement here MUST be rejected by the bound read adapter, not an earlier check.
            phase(ActivitySavePhase.ISSUER_CAPTURE, a.action)
            val result = issuer.issue(input.cycle, input.stage, input.expectedFarmer)
            if (result.result != ActivityContextIssue.ISSUED) returnContextDenied()
            checkNotNull(result.grant)
        } finally { fake.close() }
        if (!sameOrigin(grant.origin)) returnContextDenied()
        phase(ActivitySavePhase.AFTER_GRANT, a.action); current()
        // Direct call, no dispatcher hop: retain returned command before the next suspension.
        val prepared = ActivityLocalSave.prepare(coordinator, origin, grant.context, input.fields,
            grant.admission, persistence, notice, ids, wallClock, ::corePhase)
        synchronized(lock) { if (command != null) throw ActivitySaveRejected(); command = prepared }
        phase(ActivitySavePhase.AFTER_PREPARE, a.action)
        return prepared
    }
    private class ContextDenied : IllegalStateException("ACTIVITY_ORCHESTRATION_CONTEXT_DENIED")
    private fun returnContextDenied(): Nothing = throw ContextDenied()
    private suspend fun invokeCore(a: Attempt, cmd: ActivityLocalSave): ActivityLocalOutcome {
        current(); coreWindow.set(a)
        phase(ActivitySavePhase.BEFORE_CORE, a.action); current()
        val result = when (a.action) {
            ActivitySaveAction.START, ActivitySaveAction.RESTART, ActivitySaveAction.RESUME -> cmd.save()
            ActivitySaveAction.RETRY -> cmd.retry(checkNotNull(a.baseline?.retryToken))
            ActivitySaveAction.RECONCILE -> when (a.baseline?.state) {
                ActivityLocalState.OUTCOME_UNCONFIRMED -> cmd.reconcile(checkNotNull(a.baseline?.retryToken))
                ActivityLocalState.ROLLED_BACK -> cmd.retry(checkNotNull(a.baseline?.retryToken))
                else -> throw ActivitySaveRejected()
            }
        }
        if (!a.registered || result === a.baseline) throw ActivitySaveRejected()
        remember(a, result); return result
    }
    private fun remember(a: Attempt, result: ActivityLocalOutcome): Unit = synchronized(lock) {
        if (active !== a || !a.registered || result === a.baseline) throw ActivitySaveRejected()
        a.observed = result; lastCore = result; coreAuthorityBlocked = false
        if (result.receipt != null) { receipt = result.receipt; uncertain = false }
        else if (result.state == ActivityLocalState.OUTCOME_UNCONFIRMED) uncertain = true
        // ROLLED_BACK intentionally preserves any earlier operation uncertainty.
    }
    private suspend fun observe(a: Attempt) {
        val cmd = synchronized(lock) { command } ?: return
        cmd.retainedReceipt()?.let { known -> synchronized(lock) { receipt = known; uncertain = false } }
        if (!a.registered) return // The old outcome/token remains baseline evidence, not a new attempt result.
        phase(ActivitySavePhase.BEFORE_OBSERVE, a.action)
        if (cmd.state in setOf(ActivityLocalState.SAVED_LOCALLY, ActivityLocalState.ALREADY_RETAINED,
                ActivityLocalState.ROLLED_BACK, ActivityLocalState.OUTCOME_UNCONFIRMED)) {
            try {
                val result = cmd.save() // Only already-terminal state, no concurrent follow-up permitted.
                if (result !== a.baseline) { remember(a, result); return }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
        synchronized(lock) { coreAuthorityBlocked = true; permit = null; if (receipt == null) uncertain = true }
    }
    private fun disposition(): ActivitySaveDisposition = when {
        receipt?.kind == ActivityLocalState.SAVED_LOCALLY -> ActivitySaveDisposition.SAVED_LOCALLY
        receipt?.kind == ActivityLocalState.ALREADY_RETAINED -> ActivitySaveDisposition.ALREADY_RETAINED
        uncertain -> ActivitySaveDisposition.OUTCOME_UNCONFIRMED
        lastCore?.state == ActivityLocalState.ROLLED_BACK -> ActivitySaveDisposition.ROLLED_BACK
        command?.state == ActivityLocalState.PREPARED -> ActivitySaveDisposition.PREPARED_NOT_SAVED
        else -> ActivitySaveDisposition.NO_COMMAND
    }
    private fun finish(a: Attempt, detail: ActivitySaveDetail, unavailable: Boolean = false): ActivitySaveResult {
        val result = synchronized(lock) {
            a.terminal.get() ?: run {
                if (unavailable && a.registered) {
                    coreAuthorityBlocked = true; permit = null
                    if (receipt == null) uncertain = true
                }
                val result = ActivitySaveResult(identity, a, disposition(), detail, a.registered, a.observed?.state)
                check(a.terminal.compareAndSet(null, result)); result
            }
        }
        a.done.complete(result) // Outside locks: resumed waiters cannot run inside controller/session locks.
        return result
    }
    private suspend fun work(a: Attempt) {
        try {
            a.entered.set(true) // First worker instruction, inside protected try/finally.
            phase(ActivitySavePhase.ENTERED, a.action); current()
            val cmd = if (a.action == ActivitySaveAction.START || a.action == ActivitySaveAction.RESTART) prepare(a)
                else synchronized(lock) { command } ?: throw ActivitySaveRejected()
            invokeCore(a, cmd)
            val result = finish(a, ActivitySaveDetail.COMPLETE)

            publish(a, result)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { observe(a); finish(a, ActivitySaveDetail.CANCELLED) }
            throw e
        } catch (_: ContextDenied) {
            val result = finish(a, ActivitySaveDetail.CONTEXT_DENIED); publish(a, result)
        } catch (_: Exception) {
            withContext(NonCancellable) { observe(a); finish(a, ActivitySaveDetail.PREPARATION_DENIED) }
            a.terminal.get()?.let { publish(a, it) }
        } catch (fatal: Throwable) {
            withContext(NonCancellable) { observe(a); finish(a, ActivitySaveDetail.OBSERVATION_UNAVAILABLE, true) }
            throw fatal
        } finally { coreWindow.compareAndSet(a, null) }
    }
    private suspend fun publish(a: Attempt, result: ActivitySaveResult) {
        if (result.detail in setOf(ActivitySaveDetail.CANCELLED, ActivitySaveDetail.NEVER_ENTERED, ActivitySaveDetail.OBSERVATION_UNAVAILABLE)) return
        phase(ActivitySavePhase.BEFORE_FEEDBACK, a.action)
        currentCoroutineContext().ensureActive()
        val value = when (result.disposition) {
            ActivitySaveDisposition.SAVED_LOCALLY -> ActivitySaveFeedback.SAVED_PENDING_NOT_CONFIRMED
            ActivitySaveDisposition.ALREADY_RETAINED -> ActivitySaveFeedback.ALREADY_LOCAL_STATUS_UNKNOWN
            ActivitySaveDisposition.OUTCOME_UNCONFIRMED -> ActivitySaveFeedback.UNCONFIRMED_DO_NOT_REPLACE
            ActivitySaveDisposition.ROLLED_BACK -> ActivitySaveFeedback.NOT_SAVED
            else -> ActivitySaveFeedback.UNAVAILABLE
        }
        val store = {
            synchronized(lock) {
                if (!closed && !a.cancelRequested && active === a && generation == a.display) feedback = value
            }
        }
        val cmd = synchronized(lock) { command }
        val outcome = a.observed
        if (cmd != null && outcome != null) cmd.publish(outcome) { store() }
        else coordinator.withCurrentLease(origin.selected) { store() }
    }
    suspend fun feedback(observed: QueueDispatchLease): ActivitySaveFeedback? = try {
        if (!sameOrigin(observed)) null else coordinator.withCurrentLease(origin.selected) {
            synchronized(lock) {
                if (closed || coordinator.state.value.phase !in setOf(RecoveryPhase.NORMAL, RecoveryPhase.AUTHENTICATED_RESTORED)) null else feedback
            }
        }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    suspend fun authorize(result: ActivitySaveResult, action: ActivitySaveAction): ActivitySaveAuthority {
        if (result.owner !== identity) throw ActivitySaveRejected()
        val a = result.attempt as? Attempt ?: throw ActivitySaveRejected()
        a.attached.await()?.join(); current()
        return synchronized(lock) {
            if (closed || coreAuthorityBlocked || active !== a || a.terminal.get() !== result || receipt != null) throw ActivitySaveRejected()
            val cmd = command
            val allowed = when (action) {
                ActivitySaveAction.RESTART -> cmd == null && !uncertain
                ActivitySaveAction.RESUME -> cmd?.state == ActivityLocalState.PREPARED && lastCore == null && !uncertain
                ActivitySaveAction.RETRY -> !uncertain && lastCore?.state == ActivityLocalState.ROLLED_BACK && lastCore?.retryToken != null
                ActivitySaveAction.RECONCILE -> uncertain && lastCore?.state in setOf(ActivityLocalState.ROLLED_BACK, ActivityLocalState.OUTCOME_UNCONFIRMED) && lastCore?.retryToken != null
                else -> false
            }
            if (!allowed) throw ActivitySaveRejected()
            ActivitySaveAuthority(identity, a, action, lastCore).also { permit = it }
        }
    }
    fun follow(authority: ActivitySaveAuthority): ActivitySaveTicket {
        val a = synchronized(lock) {
            if (closed || coreAuthorityBlocked || authority.owner !== identity || permit !== authority || active !== authority.previous ||
                lastCore !== authority.core || active?.job?.isCompleted != true) throw ActivitySaveRejected()
            permit = null // Controller authority is consumed even if the lazy worker never runs.
            make(authority.action)
        }
        attach(a); return a.ticket
    }
    internal fun frozenForTest(): ActivityPair? = synchronized(lock) { command?.snapshot() }
    override fun toString() = "ActivitySaveOrchestrator(REDACTED)"
    companion object {
        fun fake(dao: AuthDao, coordinator: SessionExpiryCoordinator, origin: QueueDispatchLease,
            responder: ActivityContextFakeHttp, persistence: ActivityLocalPersistence,
            notice: ActivityLocalNotification? = null, dispatcher: CoroutineDispatcher = Dispatchers.Default,
            monotonic: () -> Long = { System.nanoTime() / 1000000 }, ids: () -> String = { UUID.randomUUID().toString() },
            wallClock: () -> Long = System::currentTimeMillis,
            phase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> }, beforeAttach: () -> Unit = {}) =
            ActivitySaveOrchestrator(dao, coordinator, origin, responder, persistence, notice, dispatcher, monotonic, ids, wallClock, phase, beforeAttach)
    }
}
'@
$sources['app/src/test/java/com/agrios/app/core/sync/ActivitySaveOrchestratorTest.kt'] = @'
package com.agrios.app.core.sync

import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.data.local.dao.AuthDao
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.remote.api.ActivityContextFakeHttp
import com.agrios.app.data.repository.*
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActivitySaveOrchestratorTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private class Accounts : AuthDao {
        val row = MutableStateFlow<AuthStateEntity?>(null)
        val reads = AtomicInteger()
        var onRead: suspend (Int) -> Unit = {}
        override fun observeAuthState() = row
        override suspend fun getAuthState(): AuthStateEntity? { onRead(reads.incrementAndGet()); return row.value }
        override suspend fun saveAuthState(state: AuthStateEntity) { row.value = state }
        override suspend fun clearAuth() { row.value = null }
    }
    private fun json() = """{"context_version":"crop_activity_context.v1","tenant_id":"${id(10)}","actor_id":"${id(11)}","role":"FARMER","relationship":"SELF","farmer_id":"${id(12)}","crop_cycle_id":"${id(13)}","cycle_status":"ACTIVE","stage_instance_id":"${id(18)}","stage_code":"NURSERY_STAGE","stage_status":"ACTIVE"}"""
    private fun draft(note: String = "local note") = ActivitySaveDraft(id(13), id(18), id(12),
        mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17", "notes" to note))
    private inner class Fixture {
        val accounts = Accounts().also { it.row.value = AuthStateEntity(jwt = "synthetic-orchestrator-session", deviceKey = null,
            userId = id(11), tenantId = id(10), role = "FARMER", mobileNumber = null, isAuthenticated = true) }
        val coordinator = SessionExpiryCoordinator(accounts)
        lateinit var origin: QueueDispatchLease
        lateinit var controller: ActivitySaveOrchestrator
        val requests = AtomicInteger(); val allocations = AtomicInteger(); val writes = AtomicInteger(); val notices = AtomicInteger()
        val pairs = Collections.synchronizedList(mutableListOf<ActivityPair>())
        val tickets = Collections.synchronizedList(mutableListOf<ActivitySaveTicket>())
        var now = 100L
        var status = 200
        var response = json()
        var beforeResponse: () -> Unit = {}
        var onPhase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> }
        var onAttach: () -> Unit = {}
        var insert: suspend (QueueDispatchLease, ActivityPair) -> ActivityLocalInsert = { _, _ -> ActivityLocalInsert.INSERTED }
        var notice: () -> Unit = {}
        suspend fun open(dispatcher: CoroutineDispatcher = Dispatchers.Default) {
            origin = QueueDispatchLease(coordinator, checkNotNull(coordinator.requestLease()))
            controller = ActivitySaveOrchestrator.fake(accounts, coordinator, origin, ActivityContextFakeHttp { request ->
                requests.incrementAndGet(); beforeResponse()
                check(request.method == "GET" && request.url.encodedPath == "/api/v1/crop-cycles/${id(13)}/activity-context")
                check(request.header("X-Tenant-ID") == id(10) && request.header("X-Actor-ID") == id(11))
                check(request.header("Authorization") == "Bearer synthetic-orchestrator-session")
                val tag = checkNotNull(request.tag(QueueDispatchLease::class.java))
                check(tag.coordinator === coordinator && tag.selected.epoch == origin.selected.epoch && tag.selected.state == origin.selected.state)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("synthetic")
                    .body(response.toResponseBody()).build()
            }, ActivityLocalPersistence { o, p -> writes.incrementAndGet(); pairs.add(p); insert(o, p) },
                ActivityLocalNotification { _, _ -> notices.incrementAndGet(); notice() }, dispatcher,
                monotonic = { now }, ids = { id(100 + allocations.incrementAndGet()) }, wallClock = { 1234L },
                phase = { p, a -> onPhase(p, a) }, beforeAttach = { onAttach() })
        }
        fun start(input: ActivitySaveDraft = draft()) = controller.start(input).also { tickets.add(it) }
        fun follow(a: ActivitySaveAuthority) = controller.follow(a).also { tickets.add(it) }
        suspend fun done(t: ActivitySaveTicket): ActivitySaveResult = withTimeout(10000) {
            val result = t.await(); controller.awaitWorker(t); result
        }
        suspend fun replace(user: String = id(11), tenant: String = id(10)) {
            check(coordinator.completeAuthentication(coordinator.beginAuthentication(), accounts.row.value!!.copy(userId = user, tenantId = tenant)))
        }
        suspend fun dispose() {
            controller.close()
            withContext(NonCancellable) { withTimeout(10000) { tickets.toList().forEach { controller.awaitWorker(it) } } }
        }
    }
    private fun exercise(block: suspend Fixture.() -> Unit) = runBlocking {
        val f = Fixture(); f.open()
        try { f.block() } finally { f.dispose() }
    }
    private fun rejected(block: () -> Unit) {
        var denied = false; try { block() } catch (_: ActivitySaveRejected) { denied = true }; check(denied)
    }
    private suspend fun rejectedSuspend(block: suspend () -> Unit) {
        var denied = false; try { block() } catch (_: ActivitySaveRejected) { denied = true }; check(denied)
    }
    private fun same(a: ActivityPair, b: ActivityPair) { check(a.queue == b.queue && a.intent.sameSnapshot(b.intent)) }
    @Test fun explicitActionOnlyAndOneSavedPendingReceipt() = exercise {
        check(requests.get() == 0 && writes.get() == 0)
        val t = start(); val r = done(t)
        check(r.disposition == ActivitySaveDisposition.SAVED_LOCALLY && r.registered && r.latestCoreState == ActivityLocalState.SAVED_LOCALLY)
        check(requests.get() == 1 && allocations.get() == 2 && writes.get() == 1 && notices.get() == 1)
        check(controller.feedback(origin) == ActivitySaveFeedback.SAVED_PENDING_NOT_CONFIRMED)
        same(checkNotNull(controller.frozenForTest()), pairs.single())
    }
    @Test fun duplicateStartsJoinWhileResolvingPreparingAndSaving() = runBlocking {
        for (boundary in listOf(ActivitySavePhase.BEFORE_ISSUE, ActivitySavePhase.AFTER_PREPARE, ActivitySavePhase.PROTECTED)) {
            val f = Fixture(); f.open()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.onPhase = { p, _ -> if (p == boundary) { entered.complete(Unit); withTimeout(5000) { release.await() } } }
            val first = f.start()
            try {
                withTimeout(5000) { entered.await() }
                val duplicate = f.start(); check(first === duplicate)
                release.complete(Unit); check(f.done(first) === f.done(duplicate))
                check(f.start() === first && f.requests.get() == 1 && f.writes.get() == 1)
            } finally { release.complete(Unit); f.dispose() }
        }
    }
    @Test fun changedInputDoesNotReplaceFrozenOperation() = exercise {
        val t = start(); done(t); rejected { start(draft("different")) }
        check(requests.get() == 1 && writes.get() == 1 && allocations.get() == 2)
    }
    @Test fun duplicateContextFailureNeverBecomesAnImplicitRestart() = exercise {
        status = 404; val first = start(); val r = done(first)
        check(r.disposition == ActivitySaveDisposition.NO_COMMAND && r.detail == ActivitySaveDetail.CONTEXT_DENIED)
        status = 200; check(start() === first); check(done(first) === r)
        check(requests.get() == 1 && writes.get() == 0 && allocations.get() == 0)
        val auth = controller.authorize(r, ActivitySaveAction.RESTART)
        check(done(follow(auth)).disposition == ActivitySaveDisposition.SAVED_LOCALLY)
        check(requests.get() == 2 && allocations.get() == 2); rejected { follow(auth) }
    }
    @Test fun waitingDuplicatesObserveRollbackOrUncertaintyWithoutAnotherWrite() = runBlocking {
        for (insertResult in listOf(ActivityLocalInsert.DEFINITELY_ROLLED_BACK, ActivityLocalInsert.UNCONFIRMED)) {
            val f = Fixture(); f.open()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            try {
                f.insert = { _, _ -> entered.complete(Unit); withTimeout(5000) { release.await() }; insertResult }
                val first = f.start(); withTimeout(5000) { entered.await() }
                val duplicate = f.start(); check(duplicate === first)
                val one = async { first.await() }; val two = async { duplicate.await() }
                release.complete(Unit)
                val r = withTimeout(10000) { one.await() }; check(withTimeout(10000) { two.await() } === r)
                f.controller.awaitWorker(first)
                check(r.disposition == (if (insertResult == ActivityLocalInsert.UNCONFIRMED) ActivitySaveDisposition.OUTCOME_UNCONFIRMED else ActivitySaveDisposition.ROLLED_BACK))
                check(f.start() === first && f.writes.get() == 1 && f.allocations.get() == 2 && f.requests.get() == 1 && f.notices.get() == 0)
            } finally { release.complete(Unit); f.dispose() }
        }
    }
    @Test fun deniedPreparationAfterConsumptionCanOnlyExplicitlyRestart() = exercise {
        val input = ActivitySaveDraft(id(13), id(18), id(12), mapOf("activity_type" to "INVALID", "activity_date" to "2026-11-17"))
        val t = start(input); val r = done(t)
        check(r.detail == ActivitySaveDetail.PREPARATION_DENIED && r.disposition == ActivitySaveDisposition.NO_COMMAND)
        check(start(input) === t && writes.get() == 0 && notices.get() == 0)
        rejected { start(draft()) } // No silent field repair/replacement.
    }
    @Test fun neverEnteredWorkerCompletesWaitersExactlyOnce() = runTest {
        val f = Fixture(); f.open(StandardTestDispatcher(testScheduler))
        try {
            val t = f.start(); val duplicate = f.start(); f.controller.cancel(t); runCurrent()
            val r = t.await(); check(duplicate.await() === r && r.detail == ActivitySaveDetail.NEVER_ENTERED)
            check(f.controller.workerCancelled(t) && !r.registered)
            check(f.requests.get() == 0 && f.allocations.get() == 0 && f.writes.get() == 0 && f.notices.get() == 0)
        } finally { f.dispose() }
    }
    @Test fun cancellationBeforeAttachmentAndAlreadyCancelledParentCannotStrand() = exercise {
        onAttach = { controller.close() }
        val r = done(start())
        check(r.detail == ActivitySaveDetail.NEVER_ENTERED && requests.get() == 0 && allocations.get() == 0 && writes.get() == 0)
    }
    @Test fun registeredBeforeAttachmentCancellationAllowsOnlyExplicitRestart() = exercise {
        onAttach = { val duplicate = controller.start(draft()); controller.cancel(duplicate) }
        val t = start(); val r = done(t)
        check(r.detail == ActivitySaveDetail.NEVER_ENTERED && controller.workerCancelled(t) && requests.get() == 0)
        check(start() === t && done(t) === r && writes.get() == 0)
        onAttach = {}; val a = controller.authorize(r, ActivitySaveAction.RESTART)
        check(done(follow(a)).disposition == ActivitySaveDisposition.SAVED_LOCALLY)
        check(requests.get() == 1 && allocations.get() == 2 && writes.get() == 1)
    }
    @Test fun cancellationDuringFakeReadCannotPrepareOrPersist() = exercise {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        beforeResponse = { runBlocking { entered.complete(Unit); withTimeout(5000) { release.await() } } }
        val t = start()
        try {
            withTimeout(5000) { entered.await() }; controller.cancel(t); release.complete(Unit)
            val r = done(t)
            check(controller.workerCancelled(t) && r.disposition == ActivitySaveDisposition.NO_COMMAND)
            check(requests.get() == 1 && allocations.get() == 0 && writes.get() == 0 && notices.get() == 0)
        } finally { release.complete(Unit) }
    }
    @Test fun cancelledWaiterDoesNotCancelOwnedSave() = exercise { coroutineScope {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        insert = { _, _ -> entered.complete(Unit); withTimeout(5000) { release.await() }; ActivityLocalInsert.INSERTED }
        val t = start(); val waiter = async { t.await() }
        try {
            withTimeout(5000) { entered.await() }; waiter.cancelAndJoin(); check(waiter.isCancelled)
            release.complete(Unit); check(done(t).disposition == ActivitySaveDisposition.SAVED_LOCALLY)
            check(!controller.workerCancelled(t) && writes.get() == 1)
        } finally { release.complete(Unit); waiter.cancelAndJoin() }
    } }
    @Test fun preparedCommandCancellationNeedsExplicitSameIdentityResume() = exercise {
        onPhase = { p, _ -> if (p == ActivitySavePhase.AFTER_PREPARE) throw CancellationException("synthetic") }
        val t = start(); val r = done(t); val frozen = checkNotNull(controller.frozenForTest())
        check(controller.workerCancelled(t) && r.disposition == ActivitySaveDisposition.PREPARED_NOT_SAVED && !r.registered && writes.get() == 0)
        onPhase = { _, _ -> }; val auth = controller.authorize(r, ActivitySaveAction.RESUME)
        check(done(follow(auth)).disposition == ActivitySaveDisposition.SAVED_LOCALLY)
        same(frozen, pairs.single()); check(requests.get() == 1 && allocations.get() == 2)
    }
    @Test fun cancellationAfterProtectedAdmissionRetainsCommittedReceipt() = exercise {
        lateinit var t: ActivitySaveTicket
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        insert = { _, _ -> entered.complete(Unit); withTimeout(5000) { release.await() }; ActivityLocalInsert.INSERTED }
        t = start()
        try {
            withTimeout(5000) { entered.await() }; controller.cancel(t); release.complete(Unit)
            val r = done(t); check(r.disposition == ActivitySaveDisposition.SAVED_LOCALLY && controller.workerCancelled(t))
            check(writes.get() == 1 && notices.get() == 1 && controller.feedback(origin) == null)
        } finally { release.complete(Unit) }
    }
    @Test fun notificationCancellationNeverTurnsReceiptIntoUncertainty() = exercise {
        notice = { throw CancellationException("synthetic") }
        val t = start(); check(done(t).disposition == ActivitySaveDisposition.SAVED_LOCALLY && controller.workerCancelled(t))
        check(writes.get() == 1 && notices.get() == 1)
    }
    @Test fun notificationFailureKeepsSavedStatusWithoutAnotherWrite() = exercise {
        notice = { throw IOException("synthetic") }
        val t = start(); val r = done(t); check(r.disposition == ActivitySaveDisposition.SAVED_LOCALLY)
        check(start() === t && done(t) === r && notices.get() == 1 && writes.get() == 1)
    }
    @Test fun rollbackAndUncertaintyRequireDifferentExplicitActions() = exercise {
        insert = { _, _ -> ActivityLocalInsert.DEFINITELY_ROLLED_BACK }
        val t = start(); val r = done(t); check(r.disposition == ActivitySaveDisposition.ROLLED_BACK)
        check(controller.feedback(origin) == ActivitySaveFeedback.NOT_SAVED && start() === t && writes.get() == 1)
        rejectedSuspend { controller.authorize(r, ActivitySaveAction.RECONCILE) }
        val a = controller.authorize(r, ActivitySaveAction.RETRY)
        insert = { _, _ -> ActivityLocalInsert.UNCONFIRMED }
        val u = done(follow(a)); check(u.disposition == ActivitySaveDisposition.OUTCOME_UNCONFIRMED)
        check(controller.feedback(origin) == ActivitySaveFeedback.UNCONFIRMED_DO_NOT_REPLACE)
        rejectedSuspend { controller.authorize(u, ActivitySaveAction.RETRY) }
        check(requests.get() == 1 && allocations.get() == 2 && writes.get() == 2)
    }
    @Test fun reconciliationRollbackCannotEraseEarlierUncertainty() = exercise {
        insert = { _, _ -> ActivityLocalInsert.UNCONFIRMED }
        val first = done(start()); val a = controller.authorize(first, ActivitySaveAction.RECONCILE)
        insert = { _, _ -> ActivityLocalInsert.DEFINITELY_ROLLED_BACK }
        val rollback = done(follow(a))
        check(rollback.latestCoreState == ActivityLocalState.ROLLED_BACK && rollback.disposition == ActivitySaveDisposition.OUTCOME_UNCONFIRMED)
        check(controller.feedback(origin) == ActivitySaveFeedback.UNCONFIRMED_DO_NOT_REPLACE)
        val b = controller.authorize(rollback, ActivitySaveAction.RECONCILE)
        insert = { _, _ -> ActivityLocalInsert.ALREADY_RETAINED }
        val retained = done(follow(b)); check(retained.disposition == ActivitySaveDisposition.ALREADY_RETAINED)
        check(requests.get() == 1 && allocations.get() == 2 && writes.get() == 3 && notices.get() == 0)
        pairs.forEach { same(pairs.first(), it) }
    }
    @Test fun unsuccessfulFollowupsBeforeRegistrationPreserveUnspentCoreToken() = exercise {
        // Retry of a known rollback: cancelled controller authority is not automatically reissued.
        insert = { _, _ -> ActivityLocalInsert.DEFINITELY_ROLLED_BACK }
        val previous = done(start()); val a = controller.authorize(previous, ActivitySaveAction.RETRY)
        onPhase = { p, action -> if (action == ActivitySaveAction.RETRY && p == ActivitySavePhase.BEFORE_CORE) throw CancellationException("synthetic") }
        val t = follow(a); val cancelled = done(t)
        check(controller.workerCancelled(t) && !cancelled.registered && cancelled.latestCoreState == null && writes.get() == 1)
        rejected { follow(a) }; rejectedSuspend { controller.authorize(previous, ActivitySaveAction.RETRY) }
        onPhase = { _, _ -> }; insert = { _, _ -> ActivityLocalInsert.INSERTED }
        val fresh = controller.authorize(cancelled, ActivitySaveAction.RETRY)
        check(done(follow(fresh)).disposition == ActivitySaveDisposition.SAVED_LOCALLY && writes.get() == 2)
    }
    @Test fun resumeRetryAndReconcileCancellationHaveFreshAttemptWitnesses() = runBlocking {
        for (action in listOf(ActivitySaveAction.RESUME, ActivitySaveAction.RETRY, ActivitySaveAction.RECONCILE)) for (registered in listOf(false, true)) {
            val f = Fixture(); f.open()
            try {
                when (action) {
                    ActivitySaveAction.RESUME -> f.onPhase = { p, a -> if (a == ActivitySaveAction.START && p == ActivitySavePhase.AFTER_PREPARE) throw CancellationException("synthetic") }
                    ActivitySaveAction.RETRY -> f.insert = { _, _ -> ActivityLocalInsert.DEFINITELY_ROLLED_BACK }
                    else -> f.insert = { _, _ -> ActivityLocalInsert.UNCONFIRMED }
                }
                val previous = f.done(f.start()); val a = f.controller.authorize(previous, action)
                val baselineWrites = f.writes.get()
                f.onPhase = { p, which -> if (which == action && p == (if (registered) ActivitySavePhase.REGISTERED else ActivitySavePhase.BEFORE_CORE)) throw CancellationException("synthetic") }
                val t = f.follow(a); val r = f.done(t)
                check(f.controller.workerCancelled(t) && r.registered == registered && f.writes.get() == baselineWrites)
                if (registered) check(r.latestCoreState == ActivityLocalState.ROLLED_BACK) else check(r.latestCoreState == null)
                if (action == ActivitySaveAction.RECONCILE) check(r.disposition == ActivitySaveDisposition.OUTCOME_UNCONFIRMED)
                rejected { f.follow(a) }
                f.onPhase = { _, _ -> }; f.insert = { _, _ -> ActivityLocalInsert.INSERTED }
                val nextAction = when { action == ActivitySaveAction.RECONCILE -> ActivitySaveAction.RECONCILE
                    registered -> ActivitySaveAction.RETRY; else -> action }
                val fresh = f.controller.authorize(r, nextAction)
                check(f.done(f.follow(fresh)).disposition == ActivitySaveDisposition.SAVED_LOCALLY)
                check(f.requests.get() == 1 && f.allocations.get() == 2)
            } finally { f.dispose() }
        }
    }
    @Test fun neverEnteredFollowupPreservesPreviousCommandAndOutcome() = runTest {
        val f = Fixture(); f.open(StandardTestDispatcher(testScheduler))
        try {
            f.onPhase = { p, _ -> if (p == ActivitySavePhase.AFTER_PREPARE) throw CancellationException("synthetic") }
            // Drive real fake HTTP without a virtual-time deadline racing its callback.
            val t = f.start(); val r = t.await(); f.controller.awaitWorker(t)
            val frozen = checkNotNull(f.controller.frozenForTest())
            f.onPhase = { _, _ -> }
            val a = f.controller.authorize(r, ActivitySaveAction.RESUME)
            val follow = f.follow(a); f.controller.cancel(follow); runCurrent()
            check(follow.await().detail == ActivitySaveDetail.NEVER_ENTERED && f.writes.get() == 0)
            same(frozen, checkNotNull(f.controller.frozenForTest())); rejected { f.follow(a) }
        } finally { f.dispose() }
    }
    @Test fun neverEnteredReconciliationPreservesUncertaintyAndUnspentCoreToken() = runTest {
        val f = Fixture(); f.open(StandardTestDispatcher(testScheduler))
        try {
            f.insert = { _, _ -> ActivityLocalInsert.UNCONFIRMED }
            val original = f.start(); val previous = original.await(); f.controller.awaitWorker(original)
            val frozen = checkNotNull(f.controller.frozenForTest())
            val a = f.controller.authorize(previous, ActivitySaveAction.RECONCILE)
            val t = f.follow(a); f.controller.cancel(t); runCurrent()
            val r = t.await(); f.controller.awaitWorker(t)
            check(r.detail == ActivitySaveDetail.NEVER_ENTERED && !r.registered && r.latestCoreState == null)
            check(r.disposition == ActivitySaveDisposition.OUTCOME_UNCONFIRMED && f.writes.get() == 1)
            rejected { f.follow(a) }; same(frozen, checkNotNull(f.controller.frozenForTest()))
            f.insert = { _, _ -> ActivityLocalInsert.ALREADY_RETAINED }
            val fresh = f.controller.authorize(r, ActivitySaveAction.RECONCILE)
            val next = f.follow(fresh); check(next.await().disposition == ActivitySaveDisposition.ALREADY_RETAINED)
            f.controller.awaitWorker(next)
            check(f.writes.get() == 2 && f.requests.get() == 1 && f.allocations.get() == 2 && f.notices.get() == 0)
        } finally { f.dispose() }
    }
    @Test fun obsoleteAndForeignControllerAuthoritiesCannotWrite() = exercise {
        insert = { _, _ -> ActivityLocalInsert.DEFINITELY_ROLLED_BACK }
        val r = done(start()); val old = controller.authorize(r, ActivitySaveAction.RETRY)
        val current = controller.authorize(r, ActivitySaveAction.RETRY); rejected { follow(old) }
        val other = Fixture(); other.open()
        try { rejected { other.follow(current) } } finally { other.dispose() }
        replace(); val t = follow(current); val denied = done(t)
        check(!denied.registered && writes.get() == 1)
        rejectedSuspend { controller.authorize(denied, ActivitySaveAction.RETRY) }
    }
    @Test fun accountTenantEpochChangesBeforePublicationSuppressBothDeliveryOrders() = runBlocking {
        for (variant in 0..2) for (before in listOf(false, true)) {
            val f = Fixture(); f.open()
            try {
                if (before) f.onPhase = { p, _ -> if (p == ActivitySavePhase.BEFORE_FEEDBACK) {
                    when (variant) { 0 -> f.replace(user = id(99)); 1 -> f.replace(tenant = id(99)); else -> f.replace() }
                } }
                val r = f.done(f.start()); check(r.disposition == ActivitySaveDisposition.SAVED_LOCALLY)
                if (!before) when (variant) { 0 -> f.replace(user = id(99)); 1 -> f.replace(tenant = id(99)); else -> f.replace() }
                check(f.controller.feedback(f.origin) == null && f.writes.get() == 1)
            } finally { f.dispose() }
        }
    }
    @Test fun replacementBeforeIssuerLeaseCaptureNeverDelegatesForeignRead() = exercise {
        val capture = AtomicInteger(); val rejectedOrigin = AtomicInteger()
        onPhase = { p, _ -> when (p) {
            ActivitySavePhase.ISSUER_CAPTURE -> { capture.incrementAndGet(); replace(user = id(99)) }
            ActivitySavePhase.READ_ORIGIN_REJECTED -> rejectedOrigin.incrementAndGet()
            else -> Unit
        } }
        val r = done(start())
        check(capture.get() == 1 && rejectedOrigin.get() == 1 && r.detail == ActivitySaveDetail.CONTEXT_DENIED)
        check(r.disposition == ActivitySaveDisposition.NO_COMMAND && requests.get() == 0 && allocations.get() == 0 && writes.get() == 0)
    }
    @Test fun expiredGrantAndProtected401NeverPrepareOrFallback() = runBlocking {
        for (expired in listOf(false, true)) {
            val f = Fixture(); f.open()
            try {
                if (expired) f.onPhase = { p, _ -> if (p == ActivitySavePhase.AFTER_GRANT) f.now += 60001 } else f.status = 401
                val r = f.done(f.start()); check(r.disposition == ActivitySaveDisposition.NO_COMMAND)
                check(f.writes.get() == 0 && f.allocations.get() == 0 && f.requests.get() == 1)
                if (!expired) check(f.accounts.row.value!!.reauthRequired)
            } finally { f.dispose() }
        }
    }
    @Test fun realCoroutineTimeoutAndInjectedFailureHaveNoAutomaticRetry() = exercise {
        insert = { _, _ -> withTimeout(20) { awaitCancellation() } }
        val t = start(); val r = done(t)
        check(controller.workerCancelled(t) && r.disposition == ActivitySaveDisposition.OUTCOME_UNCONFIRMED && writes.get() == 1)
        check(start() === t)
        val a = controller.authorize(r, ActivitySaveAction.RECONCILE)
        insert = { _, _ -> throw IOException("synthetic") }
        check(done(follow(a)).disposition == ActivitySaveDisposition.OUTCOME_UNCONFIRMED && writes.get() == 2)
    }
    @Test fun retainedOutcomeHasNoPendingInferenceAndNoNotification() = exercise {
        insert = { _, _ -> ActivityLocalInsert.ALREADY_RETAINED }
        val t = start(); val r = done(t)
        check(r.disposition == ActivitySaveDisposition.ALREADY_RETAINED && notices.get() == 0)
        check(controller.feedback(origin) == ActivitySaveFeedback.ALREADY_LOCAL_STATUS_UNKNOWN)
        rejectedSuspend { controller.authorize(r, ActivitySaveAction.RECONCILE) }
        controller.close(); check(controller.feedback(origin) == null && done(t) === r)
    }
    @Test fun arrivingDuplicatesUseRecoveredSuccessWhileOldWaitersStayBound() = runBlocking {
        for (action in listOf(ActivitySaveAction.RESTART, ActivitySaveAction.RESUME, ActivitySaveAction.RETRY, ActivitySaveAction.RECONCILE)) {
            val f = Fixture(); f.open()
            try {
                when (action) {
                    ActivitySaveAction.RESTART -> f.status = 404
                    ActivitySaveAction.RESUME -> f.onPhase = { p, _ -> if (p == ActivitySavePhase.AFTER_PREPARE) throw CancellationException("synthetic") }
                    ActivitySaveAction.RETRY -> f.insert = { _, _ -> ActivityLocalInsert.DEFINITELY_ROLLED_BACK }
                    ActivitySaveAction.RECONCILE -> f.insert = { _, _ -> ActivityLocalInsert.UNCONFIRMED }
                    else -> error("SYNTHETIC_ACTION_INVALID")
                }
                val oldTicket = f.start(); val oldResult = f.done(oldTicket)
                f.status = 200; f.onPhase = { _, _ -> }
                f.insert = { _, _ -> if (action == ActivitySaveAction.RECONCILE) ActivityLocalInsert.ALREADY_RETAINED else ActivityLocalInsert.INSERTED }
                val recoveredTicket = f.follow(f.controller.authorize(oldResult, action))
                val recovered = f.done(recoveredTicket)
                check(recovered.disposition == (if (action == ActivitySaveAction.RECONCILE) ActivitySaveDisposition.ALREADY_RETAINED else ActivitySaveDisposition.SAVED_LOCALLY))
                val counts = listOf(f.requests.get(), f.allocations.get(), f.writes.get(), f.notices.get())
                check(f.start() === recoveredTicket && f.done(f.start()) === recovered)
                check(oldTicket.await() === oldResult && oldResult !== recovered)
                check(listOf(f.requests.get(), f.allocations.get(), f.writes.get(), f.notices.get()) == counts)
            } finally { f.dispose() }
        }
    }
    @Test fun lostFreshAttemptObservationBlocksHistoricalCoreAuthority() = exercise {
        insert = { _, _ -> ActivityLocalInsert.UNCONFIRMED }
        val old = done(start())
        val a = controller.authorize(old, ActivitySaveAction.RECONCILE)
        val registered = AtomicInteger(); val observing = AtomicInteger()
        onPhase = { p, action -> if (action == ActivitySaveAction.RECONCILE) when (p) {
            ActivitySavePhase.REGISTERED -> { registered.incrementAndGet(); throw CancellationException("synthetic") }
            ActivitySavePhase.BEFORE_OBSERVE -> { observing.incrementAndGet(); throw IOException("synthetic-observation-unavailable") }
            else -> Unit
        } }
        val t = follow(a); val failed = done(t)
        check(registered.get() == 1 && observing.get() == 1 && failed.detail == ActivitySaveDetail.OBSERVATION_UNAVAILABLE)
        check(failed.registered && failed.latestCoreState == null && failed.disposition == ActivitySaveDisposition.OUTCOME_UNCONFIRMED)
        check(writes.get() == 1 && allocations.get() == 2 && requests.get() == 1)
        onPhase = { _, _ -> }
        rejectedSuspend { controller.authorize(failed, ActivitySaveAction.RECONCILE) }
        rejectedSuspend { controller.authorize(failed, ActivitySaveAction.RETRY) }
        rejected { follow(a) }
        check(writes.get() == 1 && notices.get() == 0)
    }
    @Test fun pendingCancellationIsAppliedBeforeJoinersCanStartLazyWork() = runBlocking {
        val f = Fixture(); f.open(Dispatchers.Unconfined)
        val joining = CompletableDeferred<Unit>(); val joined = CompletableDeferred<Unit>()
        var observer: Job? = null
        val entered = AtomicInteger()
        try {
            f.onPhase = { p, _ -> if (p == ActivitySavePhase.ENTERED) entered.incrementAndGet() }
            f.onAttach = {
                val duplicate = f.controller.start(draft())
                f.controller.cancel(duplicate)
                observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    joining.complete(Unit); f.controller.awaitWorker(duplicate); joined.complete(Unit)
                }
                check(joining.isCompleted && !joined.isCompleted)
            }
            val t = f.start(); val result = f.done(t)
            withTimeout(5000) { joined.await(); checkNotNull(observer).join() }
            check(result.detail == ActivitySaveDetail.NEVER_ENTERED && !result.registered && f.controller.workerCancelled(t))
            check(entered.get() == 0 && f.requests.get() == 0 && f.allocations.get() == 0 && f.writes.get() == 0 && f.notices.get() == 0)
        } finally { observer?.cancelAndJoin(); f.dispose() }
    }
    @Test fun delayedFailureAndDismissalCannotPublishStaleFeedback() = runBlocking {
        for (failure in 0..2) for (change in 0..3) for (authFirst in listOf(false, true)) {
            val f = Fixture(); f.open()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            try {
                if (failure == 0) f.status = 404 else f.insert = { _, _ ->
                    if (failure == 1) ActivityLocalInsert.DEFINITELY_ROLLED_BACK else ActivityLocalInsert.UNCONFIRMED }
                if (authFirst) f.onPhase = { p, _ -> if (p == ActivitySavePhase.BEFORE_FEEDBACK) {
                    entered.complete(Unit); withTimeout(5000) { release.await() }
                } }
                val t = f.start()
                if (authFirst) withTimeout(5000) { entered.await() } else f.done(t)
                when (change) { 0 -> f.replace(user = id(99)); 1 -> f.replace(tenant = id(99)); 2 -> f.replace(); else -> f.controller.close() }
                release.complete(Unit)
                val result = f.done(t)
                check(result.disposition == when (failure) { 0 -> ActivitySaveDisposition.NO_COMMAND; 1 -> ActivitySaveDisposition.ROLLED_BACK; else -> ActivitySaveDisposition.OUTCOME_UNCONFIRMED })
                check(f.controller.feedback(f.origin) == null && f.requests.get() == 1 && f.writes.get() == (if (failure == 0) 0 else 1))
            } finally { release.complete(Unit); f.dispose() }
        }
    }
}
'@
$sources['app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivitySaveOrchestratorRoomHostTest.kt'] = @'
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
'@
$append = @'

## Source-only orchestration checkpoint

The accepted design pin for this historical generator is
0E52D52B0BE6F76BC03046FDE1CB8EC63BD052CD906C14E2AA1F36719070034C.
Android baseline remains 2862c2644b250d23f30a993fe5fb2b4711c2c77b.
This checkpoint authors only the bounded five-file scope; no execution is claimed.

The fake-only controller requires a mandatory terminal HTTP responder and has no
production client/factory, worker, scheduler, UI or direct submission path. It wraps
the closed issuer's read with captured-original-origin admission before delegation.
It composes the unchanged preparation, persistence, receipt and publication APIs.

Each controller owns one frozen operation and supervised lazy attempts. A synchronous
completion handler is installed before start and releases never-entered waiters.
Normal start is once-only; distinct explicit authority methods admit restart, resume,
retry or operation reconciliation. Controller authority consumption and fresh core
REGISTERED witnesses are separate. Lost observations fail closed, not as rollback.

Operation-level uncertainty survives later cancelled/rolled-back reconciliation.
Only INSERTED or exact ALREADY_RETAINED receipt resolves it. The controller maps
reconciliation to the actual current core token/state without replacing identities.
Feedback is fixed, lease/generation-bound and cannot claim submission or server
confirmation. An already-retained operation is not assumed to be pending sync.

Regression sources use terminal fake HTTP, synthetic persistence and in-memory Room
with plain android.app.Application. They are authored methods, not executed evidence.
No compiled binary linkage, backend interoperability, process restart, deployed
contract, Compose lifecycle or production readiness is established by source review.
All completed storage/wire/dispatch/local-save/issuer verification remains closed.

Next gate: independent read-only WSL source review. Execution requires separate
approval with exact new-class filters, offline host guard and retained evidence.
Do not rerun this generator or modify the accepted historical closed generators.
No staging/commit/push is authorized at this checkpoint.

Production installation, networking, scheduling, activity submission, automatic
retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.

### Authoritative source-review corrections

New identical start callers bind the currently registered controller attempt, including
recovered success. Tickets already returned to earlier callers remain bound forever to
their original attempts. No duplicate read/write/ID/notification is started by lookup.
This supersedes historical wording that every new start must return first.ticket.

Fresh core registration blocks controller write authority until that exact attempt's
finalized outcome is correlated. Unavailable observation preserves historical outcomes
only for diagnostics and retains the command/uncertainty; it cannot authorize using a
previously consumed token. Both authority creation and admission fail closed. No new
recovery bypass is installed; only valid current evidence could remove that block.

The lazy worker's completion fallback remains installed before start/cancellation.
Pending cancellation or explicit start is applied BEFORE exposing the joinable job.
Thus worker observers cannot accidentally start cancelled-before-entry work via join.

Regressions cover duplicates after each successful explicit follow-up, unavailable
fresh-core observation, cancellation with an attachment-time worker joiner, exact
Authorization/coordinator/epoch checks, explicit issuer-capture and rejected-origin
witnesses (not authentication-read counts), stale failure/dismissal in both delivery
orders and full typed preservation of a separately seeded unrelated queue row.
All five files remain source-only and require independent review before execution.
'@
foreach ($p in $sources.Keys) { if (Test-Path -LiteralPath $p) { throw 'TARGET_EXISTS_DO_NOT_RERUN' } }
$original = $utf8.GetString([IO.File]::ReadAllBytes((Join-Path $root $doc)))
foreach ($p in $sources.Keys) {
    $text = $sources[$p].Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n"
    if ($text.Contains("`r") -or $text -match '(?m)[ \t]+$') { throw 'SOURCE_FORMAT_INVALID' }
    $null = $utf8.GetBytes($text)
}
$backup = Join-Path $root ('app\build\orchestration-source-backup-' + [guid]::NewGuid())
[IO.Directory]::CreateDirectory($backup) | Out-Null
[IO.File]::Copy((Join-Path $root $doc), (Join-Path $backup 'android-activity-local-save-orchestration-design.md'), $false)
foreach ($p in $sources.Keys) {
    $path = Join-Path $root $p
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($path)) | Out-Null
    $bytes = $utf8.GetBytes($sources[$p].Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n")
    $stream = [IO.File]::Open($path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
    try { $stream.Write($bytes, 0, $bytes.Length) } finally { $stream.Dispose() }
}
if ((Get-FileHash -LiteralPath $doc -Algorithm SHA256).Hash -cne $pins[$doc]) { throw 'DESIGN_CHANGED_BEFORE_WRITE' }
[IO.File]::WriteAllText((Join-Path $root $doc), $original.Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n" + $append.Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n", $utf8)
foreach ($p in $pins.Keys) {
    if ($p -cne $doc -and (Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -cne $pins[$p]) { throw 'CLOSED_SOURCE_CHANGED' }
}
foreach ($p in @($sources.Keys) + @($doc, 'tools/prepare-reviewed-activity-orchestration-source.ps1')) {
    "$p sha256=$((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash)"
}
foreach ($p in $sources.Keys) {
    if ($p -match 'Test.kt$') { "authored_methods=$(([regex]::Matches($sources[$p], '@Test fun ')).Count) source=$p" }
}
'ACTIVITY_ORCHESTRATION_SOURCE_WRITTEN_REQUIRES_INDEPENDENT_REVIEW'
"backup_directory=$backup"
'review_scope=5 source_targets=3 builds=0 tests=0 database_opens=0 git_mutations=0'
'Do not rerun this generator. Preserve partial results and stop on failure.'
