package com.agrios.app.ui.activity

import com.agrios.app.core.auth.RecoveryPhase
import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.core.sync.QueueDispatchLease
import com.agrios.app.data.local.dao.AuthDao
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.remote.api.ActivityContextFakeHttp
import com.agrios.app.data.repository.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal enum class DraftMessage(val text: String) {
    EDITING("Not saved. Currency: INR. Dependencies: none."), WORKING("Working on this local operation."),
    SAVED("Saved locally. Not confirmed by server. Synchronization is not enabled."),
    RETAINED("Already saved locally. Current synchronization status is not confirmed here."),
    NOT_SAVED("Not saved locally. A separately explicit follow-up is required."),
    UNCONFIRMED("Local save outcome not confirmed. Do not create another activity."),
    REVIEW("Outcome needs review. No automatic replacement or retry."),
    INVALID("Input not accepted. Text was not silently repaired."), DETACHED("Form unavailable in this session.")
}
internal enum class DraftFollow { RESTART, RESUME, RETRY, RECONCILE }
internal enum class DraftHolderPhase { BEFORE_AUTHORIZE, AUTHORITY_RETURNED, TICKET_RETAINED, TICKET_COMPLETE, WORKER_COMPLETE, BEFORE_REDUCTION }
internal class DraftView(val model: ActivityDraftModel?, val message: DraftMessage, val editable: Boolean,
    val selected: Boolean, val working: Boolean, val instances: List<String> = emptyList(),
    val followUps: Set<DraftFollow> = emptySet()) { override fun toString() = "DraftView(REDACTED)" }
internal class DraftSubmission internal constructor(private val completion: Deferred<Unit>) {
    suspend fun await() = completion.await() // Observer cancellation never cancels holder or engine work.
    override fun toString() = "DraftSubmission(REDACTED)"
}
/** Uninstalled, fake-only runtime holder. No arbitrary engine/client injection entry point. */
internal class ActivityDraftHolder private constructor(private val dao: AuthDao, private val origin: QueueDispatchLease,
    private val batch: DraftStageBatch, private val ops: Ops, dispatcher: CoroutineDispatcher,
    private val phase: suspend (DraftHolderPhase) -> Unit, private val handoff: () -> Unit,
    private val beforeViewProvenance: () -> Unit) : java.io.Closeable {
    private class Ops(val start: (ActivitySaveDraft) -> ActivitySaveTicket,
        val authorize: suspend (ActivitySaveResult, ActivitySaveAction) -> ActivitySaveAuthority,
        val follow: (ActivitySaveAuthority) -> ActivitySaveTicket, val worker: suspend (ActivitySaveTicket) -> Unit,
        val feedback: suspend (QueueDispatchLease) -> ActivitySaveFeedback?, val cancel: (ActivitySaveTicket) -> Unit, val close: () -> Unit)
    private class Admission(val action: DraftFollow?, val previous: ActivitySaveResult?, val display: Long) {
        val done = CompletableDeferred<Unit>()
        val handle = DraftSubmission(done)
        var job: Job? = null
        var ticket: ActivitySaveTicket? = null
        var result: ActivitySaveResult? = null
        var authority: ActivitySaveAuthority? = null
        var cancelRequested = false
        var finished = false
        var unresolved = false
    }
    private val lock = Any()
    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(supervisor + dispatcher + CoroutineExceptionHandler { _, _ -> })
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow() // Signals only; raw drafts never enter a replayed StateFlow.
    private var model = ActivityDraftModel()
    private var selected: DraftStageBatch.Selection? = null
    private var frozen = false
    private var closed = false
    private var generation = 0L
    private var active: Admission? = null
    private val owned = mutableListOf<Admission>()
    private var message = DraftMessage.EDITING
    private var observed: AuthStateEntity? = null
    init {
        scope.launch {
            try {
                // Completion or failure of auth observation is NOT a retained valid session.
                val authentication = dao.observeAuthState().onCompletion { close() }
                combine(authentication, origin.coordinator.sessionEpoch, origin.coordinator.state) { a, _, _ -> a }
                    .collect { a ->
                        val detach = synchronized(lock) { observed = a; !closed && !displayAllowed() }
                        if (detach) close() else synchronized(lock) { signal() }
                    }
            } catch (e: CancellationException) { close(); throw e }
            catch (_: Exception) { close() }
        }
    }
    private fun signal() { revision.value = revision.value + 1 }
    private fun displayAllowed(): Boolean = observed == origin.selected.state &&
        origin.coordinator.owns(dao) && origin.coordinator.sessionEpoch.value == origin.selected.epoch &&
        origin.selected.state.isAuthenticated && !origin.selected.state.reauthRequired && origin.selected.state.role == "FARMER" &&
        origin.coordinator.state.value.phase in setOf(RecoveryPhase.NORMAL, RecoveryPhase.AUTHENTICATED_RESTORED)
    private fun detached() = DraftView(null, DraftMessage.DETACHED, false, false, false)
    // Presentation suppression only. A displayed candidate still MUST pass engine authorize().
    private fun candidates(a: Admission?): Set<DraftFollow> {
        if (a == null || !a.finished || a.unresolved) return emptySet()
        val r = a.result ?: return emptySet()
        if (r.detail == ActivitySaveDetail.OBSERVATION_UNAVAILABLE ||
            (r.registered && r.latestCoreState == null)) return emptySet()
        return when (r.disposition) {
            ActivitySaveDisposition.NO_COMMAND -> setOf(DraftFollow.RESTART)
            ActivitySaveDisposition.PREPARED_NOT_SAVED -> setOf(DraftFollow.RESUME)
            ActivitySaveDisposition.ROLLED_BACK -> setOf(DraftFollow.RETRY)
            ActivitySaveDisposition.OUTCOME_UNCONFIRMED -> setOf(DraftFollow.RECONCILE)
            ActivitySaveDisposition.SAVED_LOCALLY, ActivitySaveDisposition.ALREADY_RETAINED -> emptySet()
        }
    }
    fun view(): DraftView {
        var invalidate = false
        val eligible = synchronized(lock) { !closed && displayAllowed() }
        if (eligible) {
            try { beforeViewProvenance() } catch (_: Exception) { close(); return detached() }
        }
        val value = synchronized(lock) {
            if (closed || !displayAllowed()) {
                invalidate = !closed && observed != null
                detached()
            } else try {
                // The epoch can change between this check and the stage provenance validation.
                val instances = batch.instances(origin)
                if (!displayAllowed()) { invalidate = true; detached() }
                else DraftView(model, message, !frozen, selected != null, active?.finished == false, instances, candidates(active))
            } catch (_: ActivityDraftRejected) { invalidate = true; detached() }
        }
        if (invalidate) close() // Engine/session calls are never made under holder lock.
        return value
    }
    fun edit(field: DraftField, value: DraftCell): Boolean = synchronized(lock) {
        if (closed || !displayAllowed() || frozen) return false
        try { model = model.edit(field, value); message = DraftMessage.EDITING; signal(); true }
        catch (_: ActivityDraftRejected) { message = DraftMessage.INVALID; signal(); false }
    }
    fun select(instance: String): Boolean = synchronized(lock) {
        if (closed || !displayAllowed() || frozen) return false
        try { selected = batch.choose(instance, origin); message = DraftMessage.EDITING; signal(); true }
        catch (_: ActivityDraftRejected) { selected = null; message = DraftMessage.INVALID; signal(); false }
    }
    private fun reserve(action: DraftFollow?, previous: ActivitySaveResult?): Admission {
        generation++; return Admission(action, previous, generation).also { active = it; owned.add(it); message = DraftMessage.WORKING; signal() }
    }
    fun save(): DraftSubmission? {
        val input: ActivitySaveDraft
        val a: Admission
        synchronized(lock) {
            if (closed || !displayAllowed()) return null
            active?.let { return it.handle } // Current holder admission, never an old engine ticket.
            try {
                val option = batch.selected(selected ?: throw ActivityDraftRejected(), origin)
                input = ActivitySaveDraft(batch.cycle, option.instance, batch.expectedFarmer, model.checked())
            } catch (_: ActivityDraftRejected) { message = DraftMessage.INVALID; signal(); return null }
            frozen = true; a = reserve(null, null)
        }
        try {
            val ticket = ops.start(input) // No holder lock; retain before any UI observer suspension.
            synchronized(lock) { a.ticket = ticket }
            if (synchronized(lock) { closed || a.cancelRequested }) ops.cancel(ticket)
            attach(a, false)
        } catch (_: Exception) { finish(a, true) }
        return a.handle
    }
    fun follow(action: DraftFollow): DraftSubmission? {
        val a = synchronized(lock) {
            if (closed || !displayAllowed()) return null
            val old = active ?: return null
            if (!old.finished) return if (old.action == action) old.handle else null
            if (action !in candidates(old)) return null // Do not replace definitive feedback with a rejected request.
            reserve(action, old.result)
        }
        attach(a, true); return a.handle
    }
    private fun attach(a: Admission, follow: Boolean) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (follow) {
                    phase(DraftHolderPhase.BEFORE_AUTHORIZE)
                    currentCoroutineContext().ensureActive()
                    if (synchronized(lock) { closed || a.cancelRequested || active !== a || generation != a.display || !displayAllowed() }) throw CancellationException()
                    val action = ActivitySaveAction.valueOf(checkNotNull(a.action).name)
                    val authority = ops.authorize(checkNotNull(a.previous), action)
                    // Non-suspending handoff. Cancellation requested here does not promise no follow().
                    synchronized(lock) { a.authority = authority }
                    handoff() // Synthetic synchronous witness, never a coroutine dispatcher hop.
                    if (synchronized(lock) { closed || active !== a || !displayAllowed() }) throw CancellationException()
                    val ticket = ops.follow(authority)
                    synchronized(lock) { a.ticket = ticket; a.authority = null }
                    if (synchronized(lock) { closed || a.cancelRequested }) ops.cancel(ticket)
                }
                phase(DraftHolderPhase.TICKET_RETAINED)
                val ticket = synchronized(lock) { checkNotNull(a.ticket) }
                val result = ticket.await()
                synchronized(lock) { a.result = result }
                phase(DraftHolderPhase.TICKET_COMPLETE)
                ops.worker(ticket) // Ticket completion is explicitly NOT feedback publication.
                phase(DraftHolderPhase.WORKER_COMPLETE)
                val feedback = ops.feedback(origin)
                phase(DraftHolderPhase.BEFORE_REDUCTION)
                val terminalMessage = when (feedback) {
                    ActivitySaveFeedback.SAVED_PENDING_NOT_CONFIRMED -> DraftMessage.SAVED
                    ActivitySaveFeedback.ALREADY_LOCAL_STATUS_UNKNOWN -> DraftMessage.RETAINED
                    ActivitySaveFeedback.NOT_SAVED -> DraftMessage.NOT_SAVED
                    ActivitySaveFeedback.UNCONFIRMED_DO_NOT_REPLACE -> DraftMessage.UNCONFIRMED
                    else -> DraftMessage.REVIEW
                }
                finish(a, false, terminalMessage)
            } catch (e: CancellationException) {
                val ticket = synchronized(lock) { a.ticket }
                ticket?.let { ops.cancel(it) }
                var correlated = false
                if (ticket != null) withContext(NonCancellable) {
                    try {
                        val retained = ticket.await(); ops.worker(ticket)
                        synchronized(lock) { a.result = retained }; correlated = true
                    } catch (_: Exception) { /* Unavailable evidence never authorizes replacement work. */ }
                }
                finish(a, !correlated, DraftMessage.REVIEW); throw e
            } catch (_: Exception) { finish(a, true) }
        }
        job.invokeOnCompletion { if (!a.done.isCompleted) finish(a, true) }
        val cancel = synchronized(lock) { a.job = job; closed || a.cancelRequested || active !== a }
        if (cancel) job.cancel() else job.start() // Never expose a joinable lazy worker before this choice.
    }
    private fun finish(a: Admission, unresolved: Boolean, terminalMessage: DraftMessage = DraftMessage.REVIEW) {
        synchronized(lock) {
            if (!a.finished) {
                // No returned authority and no follow ticket means this holder never called follow().
                // Preserve previous evidence for a FRESH explicit action, not an automatic retry.
                val untouched = unresolved && a.ticket == null && a.authority == null && a.previous != null
                if (untouched) a.result = a.previous
                a.finished = true; a.unresolved = unresolved && !untouched
                // Publish finished, unresolved, candidates and message as ONE committed presentation.
                if (active === a && !closed && displayAllowed() && generation == a.display) {
                    message = terminalMessage
                    signal()
                }
            }
        }
        a.done.complete(Unit)
    }
    fun cancelWork() {
        val targets = synchronized(lock) { active?.let { it.cancelRequested = true; it.job to it.ticket } }
        targets?.first?.cancel(); targets?.second?.let(ops.cancel)
    }
    suspend fun awaitOwnedWork() {
        val attempts = synchronized(lock) { owned.toList() }
        for (a in attempts) {
            a.done.await()
            synchronized(lock) { a.ticket }?.let { ops.worker(it) }
            a.job?.join()
        }
    }
    override fun close() {
        val wasOpen = synchronized(lock) {
            if (closed) false else { closed = true; generation++; selected = null; model = ActivityDraftModel(); message = DraftMessage.DETACHED; signal(); true }
        }
        if (wasOpen) { ops.close(); supervisor.cancel() }
    }
    override fun toString() = "ActivityDraftHolder(REDACTED)"
    companion object {
        fun synthetic(dao: AuthDao, coordinator: SessionExpiryCoordinator, origin: QueueDispatchLease, batch: DraftStageBatch,
            terminal: ActivityContextFakeHttp, persistence: ActivityLocalPersistence, notice: ActivityLocalNotification? = null,
            dispatcher: CoroutineDispatcher = Dispatchers.Default, ids: () -> String = { UUID.randomUUID().toString() },
            enginePhase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> },
            phase: suspend (DraftHolderPhase) -> Unit = {}, handoff: () -> Unit = {},
            engineDispatcher: CoroutineDispatcher = dispatcher, beforeEngineAttach: () -> Unit = {},
            beforeViewProvenance: () -> Unit = {}): ActivityDraftHolder {
            if (origin.coordinator !== coordinator || !coordinator.owns(dao)) throw ActivityDraftRejected()
            batch.instances(origin)
            val e = ActivitySaveOrchestrator.fake(dao, coordinator, origin, terminal, persistence, notice, engineDispatcher,
                ids = ids, phase = enginePhase, beforeAttach = beforeEngineAttach)
            return ActivityDraftHolder(dao, origin, batch, Ops(e::start, e::authorize, e::follow, e::awaitWorker, e::feedback, e::cancel, e::close), dispatcher, phase, handoff, beforeViewProvenance)
        }
        fun syntheticRoom(db: AppDatabase, origin: QueueDispatchLease, batch: DraftStageBatch, terminal: ActivityContextFakeHttp,
            dispatcher: CoroutineDispatcher = Dispatchers.Default, ids: () -> String = { UUID.randomUUID().toString() },
            enginePhase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> },
            phase: suspend (DraftHolderPhase) -> Unit = {}, handoff: () -> Unit = {}, beforeViewProvenance: () -> Unit = {}): ActivityDraftHolder {
            if (origin.coordinator !== db.sessionExpiry || !db.sessionExpiry.owns(db.authDao())) throw ActivityDraftRejected()
            batch.instances(origin)
            val e = RestrictedActivitySaveFactory.synthetic(db, origin, terminal, dispatcher, enginePhase, ids)
            return ActivityDraftHolder(db.authDao(), origin, batch, Ops(e::start, e::authorize, e::follow, e::awaitWorker, e::feedback, e::cancel, e::close), dispatcher, phase, handoff, beforeViewProvenance)
        }
    }
}
