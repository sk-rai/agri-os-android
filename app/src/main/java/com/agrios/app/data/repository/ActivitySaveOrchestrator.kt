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
