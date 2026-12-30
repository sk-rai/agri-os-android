package com.agrios.app.data.repository

import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.core.sync.ActivityPreparationInput
import com.agrios.app.core.sync.ActivityWireError
import com.agrios.app.core.sync.ActivityWirePreparation
import com.agrios.app.core.sync.ActivityWireRejected
import com.agrios.app.core.sync.QueueDispatchLease
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Data, NOT business authority. No production issuer or caller is installed. */
internal class ActivityLocalContext(private val bound: QueueDispatchLease,
    val farmerId: String, val cycleId: String, val stageId: String?, val stageCode: String?, dependencies: List<String>) {
    private val retainedDependencies = dependencies.toList()
    val dependencies get() = retainedDependencies.toList()
    fun boundTo(origin: QueueDispatchLease): Boolean = bound.coordinator === origin.coordinator &&
        bound.selected.epoch == origin.selected.epoch && bound.selected.state == origin.selected.state
    fun snapshot() = ActivityLocalContext(bound, farmerId, cycleId, stageId, stageCode, retainedDependencies)
    override fun toString() = "ActivityLocalContext(REDACTED)"
}
internal fun interface ActivityLocalContextAdmission {
    suspend fun admits(origin: QueueDispatchLease, context: ActivityLocalContext): Boolean
}
internal enum class ActivityLocalInsert { INSERTED, ALREADY_RETAINED, DEFINITELY_ROLLED_BACK, UNCONFIRMED }
internal fun interface ActivityLocalPersistence {
    suspend fun insert(origin: QueueDispatchLease, pair: ActivityPair): ActivityLocalInsert
}
/** No outer Room transaction or session lock. Exceptions alone are not rollback proof. */
internal class ActivityLocalRoomPersistence(private val store: QueuedActivityStore) : ActivityLocalPersistence {
    override suspend fun insert(origin: QueueDispatchLease, pair: ActivityPair): ActivityLocalInsert =
        if (store.insert(origin, pair)) ActivityLocalInsert.INSERTED else ActivityLocalInsert.ALREADY_RETAINED
    // The command conservatively records UNCONFIRMED if this call throws without a result.
}
internal enum class ActivityLocalState { PREPARED, SAVING, SAVED_LOCALLY, ALREADY_RETAINED, ROLLED_BACK, OUTCOME_UNCONFIRMED }
internal enum class ActivityLocalReason { NONE, NO_WRITE_ADMITTED, TRANSACTION_ROLLED_BACK, LOCAL_SAVE_OUTCOME_UNCONFIRMED }
internal enum class ActivityLocalNotice { NOT_INSTALLED, NOT_APPLICABLE, ATTEMPTED, NOTIFIED, FAILED, CANCELLED }
internal enum class ActivityLocalRejection { ORIGIN, CONTEXT, INPUT, UNSUPPORTED_UNICODE, RETRY_AUTHORITY }
internal class ActivityLocalRejected(val category: ActivityLocalRejection) : IllegalStateException("ACTIVITY_LOCAL_${category.name}")
internal class ActivityLocalReceipt internal constructor(val kind: ActivityLocalState) {
    override fun toString() = "ActivityLocalReceipt(REDACTED)"
}
internal class ActivityLocalRetryToken internal constructor(internal val owner: Any, internal val attempt: Any) {
    override fun toString() = "ActivityLocalRetryToken(REDACTED)"
}
internal class ActivityLocalOutcome internal constructor(internal val owner: Any, internal val attempt: Any,
    val state: ActivityLocalState, val reason: ActivityLocalReason, val receipt: ActivityLocalReceipt?,
    val notice: ActivityLocalNotice, val retryToken: ActivityLocalRetryToken?) {
    override fun toString() = "ActivityLocalOutcome(REDACTED)"
}
/** Fake-only synchronous notification, NOT a scheduler/transport interface installed in the app. */
internal fun interface ActivityLocalNotification {
    fun committed(origin: QueueDispatchLease, receipt: ActivityLocalReceipt)
}
internal enum class ActivityLocalPhase { REGISTERED, JOINED, PROTECTED, BEFORE_FEEDBACK }

/** One frozen command; no automatic retry, production context issuer, API, scheduler or UI. */
internal class ActivityLocalSave private constructor(private val origin: QueueDispatchLease,
    frozen: ActivityPair, private val persistence: ActivityLocalPersistence,
    private val notification: ActivityLocalNotification?, private val phase: suspend (ActivityLocalPhase) -> Unit) {
    private val frozen = ActivityPair(frozen.queue, frozen.intent)
    private val identity = Any()
    private val mutex = Mutex()
    private class Attempt(val generation: Long) {
        var started = false // Admission/terminal mutations occur under mutex.
        @Volatile var state = ActivityLocalState.PREPARED
        @Volatile var outcome: ActivityLocalOutcome? = null
        @Volatile var receipt: ActivityLocalReceipt? = null
        @Volatile var notice = ActivityLocalNotice.NOT_APPLICABLE
        val done = CompletableDeferred<ActivityLocalOutcome>() // No caller Job as parent.
    }
    private val active = AtomicReference(Attempt(1))
    val state get() = active.get().state
    fun snapshot() = ActivityPair(frozen.queue, frozen.intent)
    fun retainedReceipt(): ActivityLocalReceipt? = active.get().receipt

    private suspend fun requireCurrent() {
        val current = try { origin.coordinator.isCurrentLease(origin.selected) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
        if (!current) throw ActivityLocalRejected(ActivityLocalRejection.ORIGIN)
    }
    suspend fun save(): ActivityLocalOutcome {
        val attempt = active.get() // Bind BEFORE auth/lock/await: never migrate an old caller to a new attempt.
        currentCoroutineContext().ensureActive()
        requireCurrent()
        val leader = mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (attempt.started) false else {
                check(active.get() === attempt) { "ACTIVITY_LOCAL_ATTEMPT_CHANGED" }
                attempt.started = true; attempt.state = ActivityLocalState.SAVING; true
            }
        }
        if (leader) return perform(attempt)
        if (!attempt.done.isCompleted) phase(ActivityLocalPhase.JOINED)
        return attempt.done.await() // Cancelling a waiter never cancels the completion or persistence.
    }
    suspend fun retry(token: ActivityLocalRetryToken) = explicit(token, ActivityLocalState.ROLLED_BACK)
    suspend fun reconcile(token: ActivityLocalRetryToken) = explicit(token, ActivityLocalState.OUTCOME_UNCONFIRMED)
    private suspend fun explicit(token: ActivityLocalRetryToken, required: ActivityLocalState): ActivityLocalOutcome {
        currentCoroutineContext().ensureActive(); requireCurrent()
        val next = mutex.withLock {
            currentCoroutineContext().ensureActive()
            val old = active.get()
            if (token.owner !== identity || token.attempt !== old || old.outcome?.retryToken !== token || old.state != required) {
                throw ActivityLocalRejected(ActivityLocalRejection.RETRY_AUTHORITY)
            }
            check(old.generation < Long.MAX_VALUE) { "ACTIVITY_LOCAL_ATTEMPT_LIMIT" }
            Attempt(old.generation + 1).also { it.started = true; it.state = ActivityLocalState.SAVING; active.set(it) }
        }
        return perform(next) // The consumed token cannot admit another attempt.
    }
    private fun failure(attempt: Attempt, reason: ActivityLocalReason): ActivityLocalOutcome {
        val state = if (reason == ActivityLocalReason.LOCAL_SAVE_OUTCOME_UNCONFIRMED) ActivityLocalState.OUTCOME_UNCONFIRMED
            else ActivityLocalState.ROLLED_BACK
        return ActivityLocalOutcome(identity, attempt, state, reason, null, ActivityLocalNotice.NOT_APPLICABLE,
            ActivityLocalRetryToken(identity, attempt))
    }
    private fun retained(attempt: Attempt): ActivityLocalOutcome? = attempt.receipt?.let {
        ActivityLocalOutcome(identity, attempt, it.kind, ActivityLocalReason.NONE, it, attempt.notice, null)
    }
    private suspend fun finish(attempt: Attempt, proposed: ActivityLocalOutcome): ActivityLocalOutcome = mutex.withLock {
        attempt.outcome ?: (retained(attempt) ?: proposed).also {
            attempt.state = it.state; attempt.outcome = it
            check(attempt.done.complete(it)) { "ACTIVITY_LOCAL_COMPLETION_CHANGED" }
        }
    }
    private suspend fun perform(attempt: Attempt): ActivityLocalOutcome {
        var admitted = false
        var delayedCancellation: CancellationException? = null
        try {
            phase(ActivityLocalPhase.REGISTERED)
            currentCoroutineContext().ensureActive() // Immediately before protected admission.
            val result = withContext(NonCancellable) {
                admitted = true // Waiting for store's session mutex after here MAY still commit after caller cancellation.
                var reason = ActivityLocalReason.LOCAL_SAVE_OUTCOME_UNCONFIRMED
                var terminal: ActivityLocalOutcome? = null
                try {
                    phase(ActivityLocalPhase.PROTECTED)
                    when (persistence.insert(origin, snapshot())) {
                        ActivityLocalInsert.INSERTED -> {
                            val receipt = ActivityLocalReceipt(ActivityLocalState.SAVED_LOCALLY)
                            attempt.receipt = receipt // Retain BEFORE notification, including throwing notification.
                            attempt.notice = if (notification == null) ActivityLocalNotice.NOT_INSTALLED else ActivityLocalNotice.ATTEMPTED
                            if (notification != null) {
                                try { notification.committed(origin, receipt); attempt.notice = ActivityLocalNotice.NOTIFIED }
                                catch (e: CancellationException) { attempt.notice = ActivityLocalNotice.CANCELLED; delayedCancellation = e }
                                catch (_: Exception) { attempt.notice = ActivityLocalNotice.FAILED }
                            }
                        }
                        ActivityLocalInsert.ALREADY_RETAINED -> {
                            attempt.receipt = ActivityLocalReceipt(ActivityLocalState.ALREADY_RETAINED)
                            attempt.notice = ActivityLocalNotice.NOT_APPLICABLE
                        }
                        ActivityLocalInsert.DEFINITELY_ROLLED_BACK -> reason = ActivityLocalReason.TRANSACTION_ROLLED_BACK
                        ActivityLocalInsert.UNCONFIRMED -> Unit
                    }
                } catch (e: CancellationException) { delayedCancellation = e }
                catch (_: Exception) { /* No successful return means unknown outcome, not proof of rollback. */ }
                finally {
                    if (attempt.receipt != null && attempt.notice == ActivityLocalNotice.ATTEMPTED) attempt.notice = ActivityLocalNotice.FAILED
                    terminal = finish(attempt, retained(attempt) ?: failure(attempt, reason))
                }
                checkNotNull(terminal)
            }
            delayedCancellation?.let { throw it }
            currentCoroutineContext().ensureActive()
            return result
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                finish(attempt, failure(attempt, if (admitted) ActivityLocalReason.LOCAL_SAVE_OUTCOME_UNCONFIRMED else ActivityLocalReason.NO_WRITE_ADMITTED))
            }
            throw e
        } catch (_: Exception) {
            return withContext(NonCancellable) {
                finish(attempt, failure(attempt, if (admitted) ActivityLocalReason.LOCAL_SAVE_OUTCOME_UNCONFIRMED else ActivityLocalReason.NO_WRITE_ADMITTED))
            }
        } catch (fatal: Throwable) {
            withContext(NonCancellable) {
                finish(attempt, failure(attempt, if (admitted) ActivityLocalReason.LOCAL_SAVE_OUTCOME_UNCONFIRMED else ActivityLocalReason.NO_WRITE_ADMITTED))
            }
            throw fatal // Do not disguise fatal errors, but do not strand shared live-process waiters.
        }
    }
    /** Fake feedback only. No receipt grants display authority after a session/generation change. */
    suspend fun publish(outcome: ActivityLocalOutcome, callback: (ActivityLocalOutcome) -> Unit): Boolean {
        phase(ActivityLocalPhase.BEFORE_FEEDBACK)
        return try {
            mutex.withLock {
                val current = active.get()
                if (outcome.owner !== identity || outcome.attempt !== current || current.outcome !== outcome) false
                else origin.coordinator.withCurrentLease(origin.selected) { callback(outcome); true } == true
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }
    override fun toString() = "ActivityLocalSave(REDACTED)"

    companion object {
        suspend fun prepare(expected: SessionExpiryCoordinator, origin: QueueDispatchLease, context: ActivityLocalContext,
            fields: Map<String, String?>, admission: ActivityLocalContextAdmission, persistence: ActivityLocalPersistence,
            notification: ActivityLocalNotification? = null, newId: () -> String = { UUID.randomUUID().toString() },
            clock: () -> Long = System::currentTimeMillis, phase: suspend (ActivityLocalPhase) -> Unit = {}): ActivityLocalSave {
            val input = fields.toMap()
            val c = context.snapshot()
            suspend fun current() {
                currentCoroutineContext().ensureActive()
                val yes = try { expected === origin.coordinator && c.boundTo(origin) && expected.isCurrentLease(origin.selected) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
                if (!yes) throw ActivityLocalRejected(ActivityLocalRejection.ORIGIN)
            }
            current()
            val reserved = setOf("tenant_id", "actor_id", "user_id", "farmer_id", "crop_cycle_id", "requested_stage_id",
                "requested_stage_code", "activity_id", "event_id", "cost_currency", "metadata", "dependency_ids", "entity_id",
                "entity_type", "operation", "version", "client_version", "intent_version")
            if (input.keys.any { it in reserved }) throw ActivityLocalRejected(ActivityLocalRejection.INPUT)
            val allowed = try { admission.admits(origin, c) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            if (!allowed) throw ActivityLocalRejected(ActivityLocalRejection.CONTEXT)
            current() // Admission may suspend; revalidate before identity allocation.
            val pair = try {
                ActivityWirePreparation().prepare(ActivityPreparationInput(origin.selected.state.tenantId!!,
                    origin.selected.state.userId!!, newId(), newId(), input + mapOf("farmer_id" to c.farmerId,
                        "crop_cycle_id" to c.cycleId, "requested_stage_id" to c.stageId, "requested_stage_code" to c.stageCode),
                    c.dependencies, clock()))
            } catch (e: CancellationException) { throw e }
            catch (e: ActivityWireRejected) {
                throw ActivityLocalRejected(if (e.code == ActivityWireError.UNSUPPORTED_UNICODE_PROFILE)
                    ActivityLocalRejection.UNSUPPORTED_UNICODE else ActivityLocalRejection.INPUT)
            } catch (_: Exception) { throw ActivityLocalRejected(ActivityLocalRejection.INPUT) }
            return ActivityLocalSave(origin, pair, persistence, notification, phase)
        }
    }
}
