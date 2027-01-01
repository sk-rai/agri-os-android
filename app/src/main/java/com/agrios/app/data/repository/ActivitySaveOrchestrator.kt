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
