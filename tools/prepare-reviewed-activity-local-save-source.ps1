# Operator-run SOURCE authoring only. Do not rerun against existing targets.
& {
    $ErrorActionPreference = 'Stop'
    Set-Location (Split-Path -Parent $PSScriptRoot)
    $utf8 = New-Object System.Text.UTF8Encoding($false, $true)
    $pins = [ordered]@{
        'docs/android-activity-local-save-design.md' = '8CDC85CD9C4BFC099A17726936EFCE67A1C123175A6CC4D98CA35EA0D43A1FA9'
        'app/src/main/java/com/agrios/app/core/sync/ActivityWirePreparation.kt' = '4A26F0804B9D94FA6E068D4D544D1EA4850043C771E5BCBD84D058E142E64F6D'
        'app/src/main/java/com/agrios/app/core/sync/ActivityWireJson.kt' = '57C7FA6A635DA9822066E9B6C00D75BCECE9E6463CA032BB8C4FE1E22AC12F84'
        'app/src/main/java/com/agrios/app/core/sync/ActivityBatchDispatch.kt' = '950580423CE06B4D85EF36FDCA9A88819FACFFCCEA14CE69542DB2574DEDC6D5'
        'app/src/main/java/com/agrios/app/data/repository/QueuedActivityStore.kt' = 'C402EA6411437ACEDAFBE8639EE3467F36B3A1C56DBCAB5DD168E951A9ED7891'
        'app/src/main/java/com/agrios/app/core/auth/SessionExpiryCoordinator.kt' = 'A795DCEA6ED0D3E810EE27914764790BADE876384A046748C0C7FF7C5D5D815A'
    }
    foreach ($p in $pins.Keys) {
        if ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -cne $pins[$p]) { throw 'LOCAL_SAVE_SOURCE_PIN_MISMATCH' }
    }
    $previous = $ErrorActionPreference
    try { $ErrorActionPreference = 'Continue'; $head = @(& git rev-parse HEAD 2>&1); $code = $LASTEXITCODE }
    finally { $ErrorActionPreference = $previous }
    if ($code -ne 0 -or $head.Count -ne 1 -or [string]$head[0] -cne 'a1f08ebe40883243abbd6815ac30c7b3629f8d87') {
        throw 'LOCAL_SAVE_SOURCE_HEAD_MISMATCH'
    }
    $out = [ordered]@{}
    $out['app/src/main/java/com/agrios/app/data/repository/ActivityLocalSave.kt'] = @'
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
'@

    $out['app/src/test/java/com/agrios/app/core/sync/ActivityLocalSaveStateTest.kt'] = @'
package com.agrios.app.core.sync

import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.data.local.dao.AuthDao
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.repository.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ActivityLocalSaveStateTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private class Accounts : AuthDao {
        val row = MutableStateFlow<AuthStateEntity?>(null)
        var failure: Exception? = null
        override fun observeAuthState() = row
        override suspend fun getAuthState(): AuthStateEntity? { failure?.let { throw it }; return row.value }
        override suspend fun saveAuthState(state: AuthStateEntity) { row.value = state }
        override suspend fun clearAuth() { row.value = null }
    }
    private inner class Fixture {
        val accounts = Accounts().also { it.row.value = AuthStateEntity(jwt = "synthetic-local-save-session", deviceKey = null,
            userId = id(11), tenantId = id(10), role = "FARMER", mobileNumber = null, isAuthenticated = true) }
        val coordinator = SessionExpiryCoordinator(accounts)
        lateinit var origin: QueueDispatchLease
        var ids = 0
        suspend fun start(): Fixture { origin = QueueDispatchLease(coordinator, checkNotNull(coordinator.requestLease())); return this }
        fun context(origin: QueueDispatchLease = this.origin, farmer: String = id(12), cycle: String = id(13),
            stage: String? = id(18), code: String? = "NURSERY_STAGE", deps: List<String> = listOf(id(16), id(16), id(17))) =
            ActivityLocalContext(origin, farmer, cycle, stage, code, deps)
        val authority = ActivityLocalContextAdmission { o, c ->
            o.coordinator === coordinator && o.selected.state.tenantId == id(10) && o.selected.state.userId == id(11) &&
                c.boundTo(o) && c.farmerId == id(12) && c.cycleId == id(13) && c.stageId == id(18) &&
                c.stageCode == "NURSERY_STAGE" && c.dependencies == listOf(id(16), id(16), id(17))
        }
        suspend fun command(persistence: ActivityLocalPersistence, context: ActivityLocalContext = this.context(),
            fields: Map<String, String?> = this@ActivityLocalSaveStateTest.fields(), notification: ActivityLocalNotification? = null,
            admission: ActivityLocalContextAdmission = authority, phase: suspend (ActivityLocalPhase) -> Unit = {}) =
            ActivityLocalSave.prepare(coordinator, origin, context, fields, admission, persistence, notification,
                newId = { id(if (++ids % 2 == 1) 101 else 201) }, clock = { 1234L }, phase = phase)
    }
    private fun fields() = mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17", "notes" to "local note", "quantity" to "1.00")
    private suspend fun rejected(category: ActivityLocalRejection, block: suspend () -> Unit) {
        var actual: ActivityLocalRejection? = null
        try { block() } catch (e: ActivityLocalRejected) { actual = e.category }
        check(actual == category) { "EXPECTED_LOCAL_SAVE_REJECTION" }
    }
    private suspend fun cancelled(block: suspend () -> Unit) {
        try { block() } catch (e: CancellationException) { throw e }
        error("EXPECTED_CANCELLATION_PROPAGATION")
    }
    @Test fun staleAndWrongOriginRejectBeforeIdentityAllocation() = runTest {
        val f = Fixture().start(); var writes = 0
        val persistence = ActivityLocalPersistence { _, _ -> writes++; ActivityLocalInsert.INSERTED }
        val oldContext = f.context()
        check(f.coordinator.completeAuthentication(f.coordinator.beginAuthentication(), f.accounts.row.value!!))
        rejected(ActivityLocalRejection.ORIGIN) { f.command(persistence, oldContext) }
        check(f.ids == 0 && writes == 0)
        val other = SessionExpiryCoordinator(f.accounts)
        rejected(ActivityLocalRejection.ORIGIN) {
            ActivityLocalSave.prepare(other, f.origin, oldContext, fields(), f.authority, persistence,
                newId = { f.ids++; id(99) })
        }
        check(f.ids == 0 && writes == 0)
        for (tenantChanged in listOf(false, true)) {
            val g = Fixture().start()
            g.accounts.row.value = if (tenantChanged) g.accounts.row.value!!.copy(tenantId = id(99))
                else g.accounts.row.value!!.copy(userId = id(99))
            rejected(ActivityLocalRejection.ORIGIN) { g.command(persistence) }
            check(g.ids == 0 && writes == 0)
        }
    }
    @Test fun independentlyAllowlistedContextAndReservedFieldsCannotBeOverridden() = runTest {
        val f = Fixture().start(); var writes = 0
        val persistence = ActivityLocalPersistence { _, _ -> writes++; ActivityLocalInsert.INSERTED }
        for (c in listOf(f.context(farmer = id(99)), f.context(cycle = id(99)), f.context(stage = null),
            f.context(code = "OTHER"), f.context(deps = listOf(id(16))))) {
            rejected(ActivityLocalRejection.CONTEXT) { f.command(persistence, c) }
        }
        for (key in listOf("farmer_id", "crop_cycle_id", "requested_stage_id", "tenant_id", "actor_id", "activity_id",
            "event_id", "cost_currency", "metadata", "dependency_ids")) {
            rejected(ActivityLocalRejection.INPUT) { f.command(persistence, fields = fields() + (key to null)) }
        }
        check(f.ids == 0 && writes == 0)
    }
    @Test fun admissionSuspensionRechecksLeaseBeforeIdsAndFreezesInput() = runTest {
        val f = Fixture().start(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val values = fields().toMutableMap(); val deps = mutableListOf(id(16), id(16), id(17))
        var seen: ActivityPair? = null
        val command = async { f.command(ActivityLocalPersistence { _, pair -> seen = pair; ActivityLocalInsert.INSERTED },
            context = f.context(deps = deps), fields = values, admission = ActivityLocalContextAdmission { o, c ->
                entered.complete(Unit); release.await(); f.authority.admits(o, c)
            }) }
        entered.await(); values["notes"] = "changed"; deps.clear(); release.complete(Unit)
        val save = command.await(); save.save()
        check(f.ids == 2 && seen!!.queue.payload.contains("local note") && !seen!!.queue.payload.contains("changed"))
        check(seen!!.queue.dependencyIds == listOf(id(16), id(16), id(17)).joinToString(","))
        val wire = save.snapshot().intent.eventWireUtf8; wire.fill(0)
        check(save.snapshot().intent.eventWireUtf8.any { it != 0.toByte() })
        val g = Fixture().start()
        rejected(ActivityLocalRejection.ORIGIN) {
            g.command(ActivityLocalPersistence { _, _ -> error("NO_WRITE") }, admission = ActivityLocalContextAdmission { _, _ ->
                g.coordinator.completeAuthentication(g.coordinator.beginAuthentication(), g.accounts.row.value!!); true
            })
        }
        check(g.ids == 0)
    }
    @Test fun unsupportedUnicodeAndInvalidDecimalsNeverReachPersistence() = runTest {
        val f = Fixture().start(); var writes = 0
        val p = ActivityLocalPersistence { _, _ -> writes++; ActivityLocalInsert.INSERTED }
        rejected(ActivityLocalRejection.UNSUPPORTED_UNICODE) { f.command(p, fields = fields() + ("notes" to "Caf\u00e9")) }
        rejected(ActivityLocalRejection.INPUT) { f.command(p, fields = fields() + ("quantity" to "1e0")) }
        check(writes == 0)
    }
    @Test fun concurrentSuccessfulSavesInsertAndNotifyOnceInOrder() = runTest {
        val f = Fixture().start(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var writes = 0; var notices = 0; val order = mutableListOf<String>(); lateinit var command: ActivityLocalSave
        command = f.command(ActivityLocalPersistence { _, _ -> writes++; entered.complete(Unit); release.await(); order.add("commit"); ActivityLocalInsert.INSERTED },
            notification = ActivityLocalNotification { o, receipt ->
                check(o === f.origin && command.retainedReceipt() === receipt); notices++; order.add("notification")
            })
        val first = async { command.save() }; entered.await()
        val second = async { command.save() }; runCurrent()
        release.complete(Unit); val result = first.await(); check(second.await() === result)
        check(command.save() === result && writes == 1 && notices == 1 && result.notice == ActivityLocalNotice.NOTIFIED)
        check(command.publish(result) { order.add("feedback") })
        check(order == listOf("commit", "notification", "feedback"))
    }
    @Test fun concurrentRollbackWaitersDoNotRetryWithoutSingleUseAuthority() = runTest {
        val f = Fixture().start(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var writes = 0
        val command = f.command(ActivityLocalPersistence { _, _ ->
            if (++writes == 1) { entered.complete(Unit); release.await(); ActivityLocalInsert.DEFINITELY_ROLLED_BACK }
            else ActivityLocalInsert.INSERTED
        })
        val first = async { command.save() }; entered.await(); val second = async { command.save() }; runCurrent()
        release.complete(Unit); val failed = first.await()
        check(second.await() === failed && command.save() === failed && writes == 1)
        check(failed.state == ActivityLocalState.ROLLED_BACK && failed.reason == ActivityLocalReason.TRANSACTION_ROLLED_BACK && failed.receipt == null)
        val token = checkNotNull(failed.retryToken)
        rejected(ActivityLocalRejection.RETRY_AUTHORITY) { command.reconcile(token) }
        val succeeded = command.retry(token); check(succeeded.state == ActivityLocalState.SAVED_LOCALLY && writes == 2 && f.ids == 2)
        rejected(ActivityLocalRejection.RETRY_AUTHORITY) { command.retry(token) }
        check(writes == 2)
    }
    @Test fun concurrentUncertainWaitersRequireExplicitSameIdentityReconciliation() = runTest {
        val f = Fixture().start(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val pairs = mutableListOf<ActivityPair>(); var notices = 0
        val command = f.command(ActivityLocalPersistence { _, pair ->
            pairs.add(pair)
            if (pairs.size == 1) { entered.complete(Unit); release.await(); throw IllegalStateException("synthetic") }
            ActivityLocalInsert.ALREADY_RETAINED
        }, notification = ActivityLocalNotification { _, _ -> notices++ })
        val first = async { command.save() }; entered.await(); val second = async { command.save() }; runCurrent()
        release.complete(Unit); val unknown = first.await()
        check(second.await() === unknown && command.save() === unknown && pairs.size == 1 && notices == 0)
        check(unknown.state == ActivityLocalState.OUTCOME_UNCONFIRMED && unknown.reason == ActivityLocalReason.LOCAL_SAVE_OUTCOME_UNCONFIRMED)
        rejected(ActivityLocalRejection.RETRY_AUTHORITY) { command.retry(checkNotNull(unknown.retryToken)) }
        val reconciled = command.reconcile(checkNotNull(unknown.retryToken))
        check(reconciled.state == ActivityLocalState.ALREADY_RETAINED && reconciled.notice == ActivityLocalNotice.NOT_APPLICABLE)
        check(pairs.size == 2 && pairs[0].queue == pairs[1].queue && pairs[0].intent.sameSnapshot(pairs[1].intent) && f.ids == 2 && notices == 0)
    }
    @Test fun delayedOldWaiterKeepsItsFailureAfterExplicitRetryCompletes() = runTest {
        val f = Fixture().start(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val joined = CompletableDeferred<Unit>(); val deliver = CompletableDeferred<Unit>(); var writes = 0
        val command = f.command(ActivityLocalPersistence { _, _ ->
            if (++writes == 1) { entered.complete(Unit); release.await(); ActivityLocalInsert.DEFINITELY_ROLLED_BACK } else ActivityLocalInsert.INSERTED
        }, phase = { if (it == ActivityLocalPhase.JOINED) { joined.complete(Unit); deliver.await() } })
        val leader = async { command.save() }; entered.await(); val waiter = async { command.save() }; joined.await()
        release.complete(Unit); val failed = leader.await()
        check(command.retry(checkNotNull(failed.retryToken)).state == ActivityLocalState.SAVED_LOCALLY)
        deliver.complete(Unit); check(waiter.await() === failed && failed.state == ActivityLocalState.ROLLED_BACK && writes == 2)
        var feedback = 0; check(!command.publish(failed) { feedback++ } && feedback == 0)
    }
    @Test fun concurrentAndForeignRetryTokensCannotAdmitAnotherWriter() = runTest {
        val f = Fixture().start(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var writes = 0
        val command = f.command(ActivityLocalPersistence { _, _ ->
            if (++writes == 1) ActivityLocalInsert.UNCONFIRMED else { entered.complete(Unit); release.await(); ActivityLocalInsert.INSERTED }
        })
        val token = checkNotNull(command.save().retryToken)
        val first = async { command.reconcile(token) }; entered.await()
        try {
            rejected(ActivityLocalRejection.RETRY_AUTHORITY) { command.reconcile(token) }
            val other = f.command(ActivityLocalPersistence { _, _ -> error("FOREIGN_TOKEN_WRITE") })
            rejected(ActivityLocalRejection.RETRY_AUTHORITY) { other.reconcile(token) }
        } finally { release.complete(Unit) }
        first.await(); check(writes == 2)
    }
    @Test fun cancellingWaiterDoesNotCancelLeaderOrSharedCompletion() = runTest {
        val f = Fixture().start(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var writes = 0
        val command = f.command(ActivityLocalPersistence { _, _ -> writes++; entered.complete(Unit); release.await(); ActivityLocalInsert.INSERTED })
        val leader = async { command.save() }; entered.await(); val waiter = async { command.save() }; runCurrent()
        waiter.cancelAndJoin(); release.complete(Unit)
        val result = leader.await(); check(waiter.isCancelled && result.state == ActivityLocalState.SAVED_LOCALLY && command.save() === result && writes == 1)
    }
    @Test fun cancellationBeforeProtectedAdmissionCompletesRetryGatedAttemptWithoutWrite() = runTest {
        val f = Fixture().start(); val registered = CompletableDeferred<Unit>(); val hold = CompletableDeferred<Unit>(); var writes = 0
        var pause = true
        val command = f.command(ActivityLocalPersistence { _, _ -> writes++; ActivityLocalInsert.INSERTED },
            phase = { if (it == ActivityLocalPhase.REGISTERED && pause) { registered.complete(Unit); hold.await() } })
        val leader = launch { cancelled { command.save() } }; registered.await()
        val waiter = async { command.save() }; runCurrent(); leader.cancelAndJoin()
        val noWrite = waiter.await()
        check(noWrite.state == ActivityLocalState.ROLLED_BACK && noWrite.reason == ActivityLocalReason.NO_WRITE_ADMITTED && writes == 0)
        check(command.save() === noWrite && writes == 0)
        pause = false; check(command.retry(checkNotNull(noWrite.retryToken)).state == ActivityLocalState.SAVED_LOCALLY && writes == 1)
    }
    @Test fun cancellationDuringProtectedWorkRetainsCommittedReceiptAndNotifiesOnce() = runTest {
        val f = Fixture().start(); val protected = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var writes = 0; var notices = 0
        val command = f.command(ActivityLocalPersistence { _, _ -> writes++; ActivityLocalInsert.INSERTED },
            notification = ActivityLocalNotification { _, _ -> notices++ },
            phase = { if (it == ActivityLocalPhase.PROTECTED) { protected.complete(Unit); release.await() } })
        val leader = launch { cancelled { command.save() } }; protected.await(); leader.cancel(); release.complete(Unit); leader.join()
        val result = command.save()
        check(leader.isCancelled && result.state == ActivityLocalState.SAVED_LOCALLY && result.notice == ActivityLocalNotice.NOTIFIED && writes == 1 && notices == 1)
    }
    @Test fun throwingAndCancellingNotificationsCannotEraseReceiptOrRepeatInsertion() = runTest {
        for (cancel in listOf(false, true)) {
            val f = Fixture().start(); var writes = 0; var notices = 0
            val command = f.command(ActivityLocalPersistence { _, _ -> writes++; ActivityLocalInsert.INSERTED },
                notification = ActivityLocalNotification { _, _ -> notices++; if (cancel) throw CancellationException("synthetic") else error("synthetic") })
            if (cancel) { val job = launch { cancelled { command.save() } }; job.join(); check(job.isCancelled) }
            val result = command.save()
            check(result.state == ActivityLocalState.SAVED_LOCALLY && result.receipt === command.retainedReceipt() && writes == 1 && notices == 1)
            check(result.notice == if (cancel) ActivityLocalNotice.CANCELLED else ActivityLocalNotice.FAILED)
        }
    }
    @Test fun feedbackSuppressesChangedUserTenantEpochAndAuthReadFailure() = runTest {
        for (variant in 1..4) {
            val f = Fixture().start(); var writes = 0; var shown = 0
            val command = f.command(ActivityLocalPersistence { _, _ -> writes++; ActivityLocalInsert.INSERTED })
            val result = command.save()
            when (variant) {
                1 -> f.accounts.row.value = f.accounts.row.value!!.copy(userId = id(99))
                2 -> f.accounts.row.value = f.accounts.row.value!!.copy(tenantId = id(99))
                3 -> check(f.coordinator.completeAuthentication(f.coordinator.beginAuthentication(), f.accounts.row.value!!))
                else -> f.accounts.failure = IllegalStateException("synthetic")
            }
            check(!command.publish(result) { shown++ } && shown == 0 && writes == 1 && result.receipt != null)
        }
    }
    @Test fun feedbackCancellationPropagatesAndForeignOutcomeCannotPublish() = runTest {
        val f = Fixture().start(); var shown = 0
        val command = f.command(ActivityLocalPersistence { _, _ -> ActivityLocalInsert.INSERTED })
        val result = command.save()
        val other = f.command(ActivityLocalPersistence { _, _ -> ActivityLocalInsert.INSERTED })
        check(!other.publish(result) { shown++ } && shown == 0)
        f.accounts.failure = CancellationException("synthetic")
        val job = launch { cancelled { command.publish(result) { shown++ } } }; job.join()
        check(job.isCancelled && shown == 0 && result.state == ActivityLocalState.SAVED_LOCALLY)
    }
    @Test fun exactRepeatHasNoPendingPromiseOrNotificationAndOutcomesAreRedacted() = runTest {
        val f = Fixture().start(); var notices = 0; var writes = 0
        val command = f.command(ActivityLocalPersistence { _, _ -> writes++; ActivityLocalInsert.ALREADY_RETAINED },
            notification = ActivityLocalNotification { _, _ -> notices++ })
        val result = command.save()
        check(result.state == ActivityLocalState.ALREADY_RETAINED && result.notice == ActivityLocalNotice.NOT_APPLICABLE && result.retryToken == null)
        check(command.save() === result && writes == 1 && notices == 0)
        check(result.toString() == "ActivityLocalOutcome(REDACTED)" && result.receipt.toString() == "ActivityLocalReceipt(REDACTED)" &&
            command.toString() == "ActivityLocalSave(REDACTED)" && f.context().toString() == "ActivityLocalContext(REDACTED)")
    }
}
'@

    $out['app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityLocalSaveRoomHostTest.kt'] = @'
package com.agrios.app.core.sync

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.repository.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.withTimeout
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
class ActivityLocalSaveRoomHostTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun principal(user: String = id(11), tenant: String = id(10)) = AuthStateEntity(jwt = "synthetic-local-save-session",
        deviceKey = null, userId = user, tenantId = tenant, role = "FARMER", mobileNumber = null, isAuthenticated = true)
    private suspend fun login(db: AppDatabase, fresh: AuthStateEntity = principal()): QueueDispatchLease {
        val c = db.sessionExpiry; check(c.completeAuthentication(c.beginAuthentication(), fresh))
        return QueueDispatchLease(c, checkNotNull(c.requestLease()))
    }
    private fun exercise(body: suspend (AppDatabase, QueuedActivityStore, QueueDispatchLease) -> Unit) = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication(); check(app.javaClass == Application::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try { body(db, QueuedActivityStore(db, ActivityWirePreparation().verifier()), login(db)) } finally { db.close() }
    }
    private suspend fun command(db: AppDatabase, store: QueuedActivityStore, lease: QueueDispatchLease, n: Int = 1,
        persistence: ActivityLocalPersistence = ActivityLocalRoomPersistence(store), notification: ActivityLocalNotification? = null,
        fields: Map<String, String?> = mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17", "notes" to "local note", "quantity" to "1.00"),
        phase: suspend (ActivityLocalPhase) -> Unit = {}): ActivityLocalSave {
        var allocated = 0
        val context = ActivityLocalContext(lease, id(12), id(13), id(18), "NURSERY_STAGE", listOf(id(16), id(16), id(17)))
        val authority = ActivityLocalContextAdmission { o, c -> o.coordinator === db.sessionExpiry &&
            o.selected.state.tenantId == id(10) && o.selected.state.userId == id(11) && c.boundTo(o) &&
            c.farmerId == id(12) && c.cycleId == id(13) && c.stageId == id(18) && c.stageCode == "NURSERY_STAGE" &&
            c.dependencies == listOf(id(16), id(16), id(17)) }
        return ActivityLocalSave.prepare(db.sessionExpiry, lease, context, fields, authority, persistence, notification,
            newId = { id(if (++allocated == 1) 100 + n else 200 + n) }, clock = { 1234L }, phase = phase)
    }
    private suspend fun pair(db: AppDatabase, command: ActivityLocalSave): ActivityPair {
        val p = command.snapshot(); val i = p.intent; val dao = db.queuedActivityIntentDao()
        return ActivityPair(dao.capturedQueues(i.tenantId, i.userId, i.activityId, i.eventId).single(),
            dao.capturedIntents(i.tenantId, i.userId, i.activityId, i.eventId).single())
    }
    private suspend fun unrelated(db: AppDatabase): List<List<String>> = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        val tables = sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT IN ('room_master_table','android_metadata','sync_queue','queued_activity_intents') ORDER BY name").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        tables.map { table ->
            check(Regex("[a-z_]+").matches(table))
            val columns = sql.query("PRAGMA table_info(`$table`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            val projection = columns.joinToString(",") { "typeof(`$it`),hex(CAST(`$it` AS BLOB))" }
            sql.query("SELECT $projection FROM `$table`").use { c -> buildList {
                while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "NULL" else c.getString(it) })
            }.sorted() }
        }
    }
    private suspend fun queueSnapshot(db: AppDatabase, excluding: String? = null): List<List<String>> = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        listOf("sync_queue", "queued_activity_intents").map { table ->
            val columns = sql.query("PRAGMA table_info(`$table`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            val projection = columns.joinToString(",") { "typeof(`$it`),hex(CAST(`$it` AS BLOB))" }
            sql.query("SELECT $projection FROM `$table` WHERE event_id IS NOT ?", arrayOf(excluding)).use { c -> buildList {
                while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "NULL" else c.getString(it) })
            }.sorted() }
        }
    }
    private suspend fun cancelled(body: suspend () -> Unit) {
        try { body() } catch (e: CancellationException) { throw e }
        error("EXPECTED_LOCAL_CANCELLATION")
    }
    private suspend fun <T> boundedResult(result: Deferred<T>): T = withTimeout(30000) { result.await() }
    private suspend fun boundedJoin(job: Job) = withTimeout(30000) { job.join() }
    private suspend fun cleanupInterleaving(primary: Throwable?, gates: List<CompletableDeferred<Unit>>, vararg jobs: Job?) =
        withContext(NonCancellable) {
            // Always release our test gates, even when the parent was cancelled or an assertion failed.
            gates.forEach { it.complete(Unit) }
            val started = jobs.filterNotNull()
            started.forEach { it.cancel() }
            try { withTimeout(30000) { started.forEach { it.join() } } }
            catch (_: Throwable) {
                val secondary = IllegalStateException("ACTIVITY_LOCAL_TEST_CLEANUP_FAILED")
                if (primary != null) primary.addSuppressed(secondary) else throw secondary
            }
        }
    private fun requireRepeatFixture(n: Int, original: ActivityPair, actual: ActivityPair) {
        val disposition = when (n) { 1 -> "PENDING"; 2 -> "UNCERTAIN_HELD"; 3 -> "INTEGRITY_HELD"; 4 -> "SYNCED"; else -> error("BAD_FIXTURE_CASE") }
        val status = when (n) { 1, 3 -> "PENDING"; 2 -> "SYNCING"; else -> "SYNCED" }
        val claim = if (n == 2 || n == 4) id(900 + n) else null
        val diagnostic = when (n) { 2 -> "ACTIVITY_UNCERTAIN_HELD"; 3 -> "ACTIVITY_INTEGRITY_HELD"; else -> null }
        val outcome = if (n == 4) "COMMITTED" else null
        val i = actual.intent; val q = actual.queue
        check(i.disposition == disposition && i.dispatchClaimId == claim && i.diagnosticCode == diagnostic && i.acceptedOutcome == outcome) {
            "ACTIVITY_LOCAL_REPEAT_INTENT_PRECONDITION"
        }
        check(q.syncStatus == status && q.dispatchReserved == (n != 1) && q.dispatchClaimId == claim && q.lastError == diagnostic) {
            "ACTIVITY_LOCAL_REPEAT_QUEUE_PRECONDITION"
        }
        check(i.copy(disposition = "PENDING", dispatchClaimId = null, diagnosticCode = null, acceptedOutcome = null).sameSnapshot(original.intent))
        check(q.copy(syncStatus = "PENDING", dispatchReserved = false, dispatchClaimId = null, lastError = null) == original.queue)
        check(ActivityWirePreparation().verifier().verifies(q, i))
    }
    @Test fun atomicLocalSavePreservesUnrelatedDataAndFrozenProofWithoutDispatch() = exercise { db, store, lease ->
        db.queuedActivityIntentDao().insertQueue(com.agrios.app.data.local.entity.SyncQueueEntity(id(998), "PARCEL", id(997), "CREATE", "{}",
            createdAt = 42L, originTenantId = id(50), originUserId = id(51)))
        db.queuedActivityIntentDao().insertQueue(com.agrios.app.data.local.entity.SyncQueueEntity(id(996), "FARMER", id(995), "CREATE", "{}", createdAt = 43L))
        val before = unrelated(db); val queueBefore = queueSnapshot(db); var notices = 0
        val save = command(db, store, lease, notification = ActivityLocalNotification { origin, receipt ->
            check(origin === lease && receipt.kind == ActivityLocalState.SAVED_LOCALLY && !db.inTransaction())
            db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM queued_activity_intents").use { c -> check(c.moveToFirst() && c.getInt(0) == 1) }
            db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM sync_queue").use { c -> check(c.moveToFirst() && c.getInt(0) == 3) }
            notices++
        })
        val result = save.save(); val p = pair(db, save)
        check(result.state == ActivityLocalState.SAVED_LOCALLY && result.notice == ActivityLocalNotice.NOTIFIED && notices == 1)
        check(p.queue == save.snapshot().queue && p.intent.sameSnapshot(save.snapshot().intent))
        check(p.intent.tenantId == id(10) && p.intent.userId == id(11) && p.intent.farmerId == id(12) && p.intent.cropCycleId == id(13))
        check(p.intent.activityId == id(101) && p.intent.eventId == id(201) && p.intent.requestedStageId == id(18) && p.intent.requestedStageCode == "NURSERY_STAGE")
        check(p.queue.createdAt == 1234L && p.queue.dependencyIds == listOf(id(16), id(16), id(17)).joinToString(","))
        // Standalone ASCII contract-reference expectations, not calculated by app preparation or a backend response.
        check(p.intent.eventWireUtf8.size == 1124 && ActivityWirePreparation.sha256(p.intent.eventWireUtf8) ==
            "34dcaaed1b642668ceb5fa98246fa8e311ca2a1ef8ada9eca8a5ae2578c41465")
        check(p.intent.canonicalIntentText.toByteArray(Charsets.UTF_8).size == 2996 && p.intent.intentSha256 ==
            "186fd9ffce666bc7ef070406eb8f3ca82c46c439d353c21f4fb4266822855afe")
        check(ActivityWirePreparation.sha256(p.intent.canonicalIntentText.toByteArray(Charsets.UTF_8)) == p.intent.intentSha256)
        check(p.queue.syncStatus == "PENDING" && !p.queue.dispatchReserved && p.queue.dispatchClaimId == null && p.intent.disposition == "PENDING")
        check(ActivityWirePreparation().verifier().verifies(p.queue, p.intent) && unrelated(db) == before)
        check(queueSnapshot(db, p.queue.eventId) == queueBefore)
        check(save.save() === result && notices == 1)
    }
    @Test fun lateInsertFailureLeavesNeitherPartnerAndExplicitReconciliationReusesIdentity() = exercise { db, store, lease ->
        val before = unrelated(db); var writes = 0
        val real = ActivityLocalRoomPersistence(store)
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p -> writes++; real.insert(o, p) })
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER reject_local_queue BEFORE INSERT ON sync_queue
            BEGIN SELECT RAISE(ABORT, 'SYNTHETIC_LOCAL_REJECTION'); END""")
        val unknown = save.save()
        check(unknown.state == ActivityLocalState.OUTCOME_UNCONFIRMED && unknown.receipt == null && writes == 1)
        check(db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
        check(save.save() === unknown && writes == 1 && unrelated(db) == before)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_local_queue")
        val result = save.reconcile(checkNotNull(unknown.retryToken))
        check(result.state == ActivityLocalState.SAVED_LOCALLY && writes == 2 && pair(db, save).intent.sameSnapshot(save.snapshot().intent))
    }
    @Test fun lostLocalReturnReconcilesExactRetainedPairWithoutNotification() = exercise { db, store, lease ->
        val real = ActivityLocalRoomPersistence(store); var writes = 0; var notices = 0
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p ->
            val result = real.insert(o, p); if (++writes == 1) error("synthetic-lost-return"); result
        }, notification = ActivityLocalNotification { _, _ -> notices++ })
        val unknown = save.save(); val retained = pair(db, save)
        check(unknown.state == ActivityLocalState.OUTCOME_UNCONFIRMED && writes == 1 && notices == 0)
        check(save.save() === unknown && writes == 1)
        val result = save.reconcile(checkNotNull(unknown.retryToken))
        val after = pair(db, save)
        check(result.state == ActivityLocalState.ALREADY_RETAINED && writes == 2 && notices == 0 && after.queue == retained.queue && after.intent.sameSnapshot(retained.intent))
    }
    @Test fun concurrentLocalSaveHasOneAtomicPairAndNotificationAfterCommit() = exercise { db, store, lease -> coroutineScope {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val joined = CompletableDeferred<Unit>(); var calls = 0; var notices = 0
        val real = ActivityLocalRoomPersistence(store)
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p ->
            calls++; entered.complete(Unit); release.await(); real.insert(o, p)
        }, notification = ActivityLocalNotification { _, _ -> check(!db.inTransaction()); notices++ },
            phase = { if (it == ActivityLocalPhase.JOINED) joined.complete(Unit) })
        val first = async { save.save() }; entered.await(); val second = async { save.save() }
        try { withTimeout(30000) { joined.await() } } finally { release.complete(Unit) }
        val result = first.await(); check(second.await() === result)
        check(calls == 1 && notices == 1 && result.notice == ActivityLocalNotice.NOTIFIED)
        check(db.queuedActivityIntentDao().scanIntents().size == 1 && db.queuedActivityIntentDao().scanActivityQueue().size == 1)
    } }
    @Test fun staleAccountOrEpochBeforeSaveCannotWriteOrPublish() = exercise { db, store, lease ->
        val save = command(db, store, lease); login(db)
        var rejected = false
        try { save.save() } catch (e: ActivityLocalRejected) { rejected = e.category == ActivityLocalRejection.ORIGIN }
        check(rejected && db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
        val fresh = login(db); val other = command(db, store, fresh); login(db, principal(id(51), id(50)))
        rejected = false
        try { other.save() } catch (e: ActivityLocalRejected) { rejected = e.category == ActivityLocalRejection.ORIGIN }
        check(rejected && db.queuedActivityIntentDao().scanIntents().isEmpty())
    }
    @Test fun accountReplacementAfterCommitSuppressesFeedbackWithoutLosingReceipt() = exercise { db, store, lease ->
        val save = command(db, store, lease); val result = save.save(); var shown = 0
        login(db, principal(id(51), id(50)))
        check(!save.publish(result) { shown++ } && shown == 0 && result.state == ActivityLocalState.SAVED_LOCALLY)
        val retained = pair(db, save)
        check(retained.intent.tenantId == id(10) && retained.intent.userId == id(11) && retained.intent.disposition == "INTEGRITY_HELD")
        check(retained.queue.dispatchReserved && retained.queue.dispatchClaimId == null && retained.intent.dispatchClaimId == null)
    }
    @Test fun exactRepeatsPreservePendingHeldIntegrityAndSyncedPairsWithoutNotification() = exercise { db, store, lease ->
        for (n in 1..4) {
            var notices = 0
            val save = command(db, store, lease, n, notification = ActivityLocalNotification { _, _ -> notices++ })
            val initial = save.snapshot(); check(store.insert(lease, initial))
            if (n in listOf(2, 4)) {
                val claimed = store.reserve(lease, listOf(initial), id(900 + n), 2000)
                val i = initial.intent
                val receipts = if (n == 4) listOf(QueuedActivityStore.Acceptance(i.eventId, i.activityId, "crop_activity", i.activityId, i.intentVersion, i.intentSha256, "COMMITTED")) else emptyList()
                store.settle(lease, claimed, receipts, emptyMap())
            } else if (n == 3) db.withTransaction { QuarantineQueuedActivities.run(db.queuedActivityIntentDao()) }
            val before = pair(db, save)
            requireRepeatFixture(n, initial, before) // Prove the intended starting case, not merely preservation of an arbitrary state.
            val allBefore = queueSnapshot(db); val result = save.save(); val after = pair(db, save)
            requireRepeatFixture(n, initial, after)
            check(result.state == ActivityLocalState.ALREADY_RETAINED && result.notice == ActivityLocalNotice.NOT_APPLICABLE && notices == 0)
            check(before.queue == after.queue && before.intent.sameSnapshot(after.intent) && queueSnapshot(db) == allBefore)
        }
    }
    @Test fun changedCollisionIsPrivateUnconfirmedAndCannotReplaceExistingContent() = exercise { db, store, lease ->
        val first = command(db, store, lease); first.save(); val before = pair(db, first)
        val changed = command(db, store, lease, fields = mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17", "notes" to "changed"))
        val failed = changed.save(); val after = pair(db, first)
        check(failed.state == ActivityLocalState.OUTCOME_UNCONFIRMED && failed.receipt == null && failed.reason == ActivityLocalReason.LOCAL_SAVE_OUTCOME_UNCONFIRMED)
        check(before.queue == after.queue && before.intent.sameSnapshot(after.intent))
        check(changed.save() === failed)
    }
    @Test fun cancellationBeforeProtectedAdmissionWritesNothingAndDoesNotStrandWaiters() = exercise { db, store, lease -> coroutineScope {
        val registered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val joined = CompletableDeferred<Unit>()
        val save = command(db, store, lease, phase = {
            if (it == ActivityLocalPhase.REGISTERED) { registered.complete(Unit); release.await() }
            if (it == ActivityLocalPhase.JOINED) joined.complete(Unit)
        })
        val leader = launch { cancelled { save.save() } }; registered.await()
        val waiter = async { save.save() }
        try { withTimeout(30000) { joined.await() } } finally { leader.cancel() }
        leader.join()
        val outcome = waiter.await()
        check(leader.isCancelled && outcome.state == ActivityLocalState.ROLLED_BACK && outcome.reason == ActivityLocalReason.NO_WRITE_ADMITTED)
        check(db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
    } }
    @Test fun cancellationAfterAdmissionWhileWaitingForSessionMutexMayCommit() = exercise { db, store, lease -> coroutineScope {
        val admitted = CompletableDeferred<Unit>(); val startInsert = CompletableDeferred<Unit>()
        val sessionHeld = CompletableDeferred<Unit>(); val releaseSession = CompletableDeferred<Unit>()
        val persistenceEntered = CompletableDeferred<Pair<QueueDispatchLease, ActivityPair>>()
        val calls = AtomicInteger(); val real = ActivityLocalRoomPersistence(store)
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p ->
            calls.incrementAndGet()
            persistenceEntered.complete(o to ActivityPair(p.queue, p.intent))
            real.insert(o, p) // No intervening test gate: immediately attempts the store's held session mutex.
        }, phase = { if (it == ActivityLocalPhase.PROTECTED) { admitted.complete(Unit); withTimeout(30000) { startInsert.await() } } })
        var leader: Job? = null; var blocker: Job? = null; var primary: Throwable? = null
        try {
            val running = launch { cancelled { save.save() } }; leader = running
            boundedResult(admitted)
            val holding = launch {
                check(db.sessionExpiry.withCurrentLease(lease.selected) {
                    sessionHeld.complete(Unit); withTimeout(30000) { releaseSession.await() }; true
                } == true)
            }
            blocker = holding; boundedResult(sessionHeld)
            startInsert.complete(Unit)
            val entered = boundedResult(persistenceEntered) // Must precede caller cancellation and releasing the session lock.
            val frozen = save.snapshot()
            check(entered.first === lease && entered.second.queue == frozen.queue && entered.second.intent.sameSnapshot(frozen.intent))
            check(calls.get() == 1 && !running.isCompleted && save.state == ActivityLocalState.SAVING)
            check(db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
            running.cancel()
            releaseSession.complete(Unit)
            boundedJoin(holding); boundedJoin(running)
            val result = withTimeout(30000) { save.save() }
            check(running.isCancelled && result.state == ActivityLocalState.SAVED_LOCALLY && result.receipt === save.retainedReceipt())
            check(result.reason == ActivityLocalReason.NONE && result.notice == ActivityLocalNotice.NOT_INSTALLED && result.retryToken == null && calls.get() == 1)
            val retained = pair(db, save)
            check(retained.queue == frozen.queue && retained.intent.sameSnapshot(frozen.intent))
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally { cleanupInterleaving(primary, listOf(startInsert, releaseSession), leader, blocker) }
    } }
    @Test fun replacementQueuedBeforeStoreSessionAdmissionRejectsOriginalOwnerWrite() = exercise { db, store, lease -> coroutineScope {
        val admitted = CompletableDeferred<Unit>(); val insert = CompletableDeferred<Unit>()
        val sessionHeld = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val replacementRequested = CompletableDeferred<Unit>()
        val persistenceEntered = CompletableDeferred<Pair<QueueDispatchLease, ActivityPair>>()
        val calls = AtomicInteger(); val real = ActivityLocalRoomPersistence(store)
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p ->
            calls.incrementAndGet()
            persistenceEntered.complete(o to ActivityPair(p.queue, p.intent))
            real.insert(o, p)
        }, phase = { if (it == ActivityLocalPhase.PROTECTED) { admitted.complete(Unit); withTimeout(30000) { insert.await() } } })
        val pendingAuth = db.sessionExpiry.beginAuthentication()
        var leader: Job? = null; var blocker: Job? = null; var replacing: Job? = null; var primary: Throwable? = null
        try {
            val running = async { save.save() }; leader = running
            boundedResult(admitted)
            val holding = launch {
                check(db.sessionExpiry.withCurrentLease(lease.selected) {
                    sessionHeld.complete(Unit); withTimeout(30000) { release.await() }; true
                } == true)
            }
            blocker = holding; boundedResult(sessionHeld)
            // In the unchanged coordinator this UNDISPATCHED call reaches its one mutex acquisition
            // before returning; the replacement is queued before persistence is allowed to enter.
            val replacement = async(start = CoroutineStart.UNDISPATCHED) {
                replacementRequested.complete(Unit)
                db.sessionExpiry.completeAuthentication(pendingAuth, principal(id(51), id(50)))
            }
            replacing = replacement; boundedResult(replacementRequested)
            check(!replacement.isCompleted)
            insert.complete(Unit)
            val entered = boundedResult(persistenceEntered) // Witness before release: no test-only pause stands in for store entry.
            val frozen = save.snapshot()
            check(entered.first === lease && entered.second.queue == frozen.queue && entered.second.intent.sameSnapshot(frozen.intent))
            check(calls.get() == 1 && !running.isCompleted && !replacement.isCompleted && save.state == ActivityLocalState.SAVING)
            check(db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
            release.complete(Unit)
            boundedJoin(holding); check(boundedResult(replacement))
            val result = boundedResult(running)
            check(result.state == ActivityLocalState.OUTCOME_UNCONFIRMED && result.receipt == null && result.retryToken != null)
            check(result.reason == ActivityLocalReason.LOCAL_SAVE_OUTCOME_UNCONFIRMED && result.notice == ActivityLocalNotice.NOT_APPLICABLE && calls.get() == 1)
            check(db.authDao().getAuthState() == principal(id(51), id(50)))
            check(!db.sessionExpiry.isCurrentLease(lease.selected))
            check(db.queuedActivityIntentDao().scanIntents().isEmpty() && db.queuedActivityIntentDao().scanActivityQueue().isEmpty())
            var shown = 0; check(!save.publish(result) { shown++ } && shown == 0 && calls.get() == 1)
        } catch (failure: Throwable) { primary = failure; throw failure }
        finally { cleanupInterleaving(primary, listOf(insert, release), leader, blocker, replacing) }
    } }
    @Test fun cancellingNotificationAfterCommitPreservesSavedPairAndPropagates() = exercise { db, store, lease -> coroutineScope {
        var notices = 0; var calls = 0; val real = ActivityLocalRoomPersistence(store)
        val save = command(db, store, lease, persistence = ActivityLocalPersistence { o, p -> calls++; real.insert(o, p) },
            notification = ActivityLocalNotification { _, _ -> notices++; throw CancellationException("synthetic") })
        val job = launch { cancelled { save.save() } }; job.join()
        val retained = save.save(); check(job.isCancelled && retained.state == ActivityLocalState.SAVED_LOCALLY && retained.notice == ActivityLocalNotice.CANCELLED)
        check(calls == 1 && notices == 1 && pair(db, save).intent.sameSnapshot(save.snapshot().intent))
    } }
}
'@

    $doc = 'docs/android-activity-local-save-design.md'
    $checkpoint = @'

## Source-only implementation checkpoint

The five-file local-save slice is now authored for independent source review.
This status supersedes earlier design-only progress wording, not its restrictions.
Authored source counts are 16 state methods and 12 Room methods; none has executed.
No generator, compilation, test, database, scheduler, device or backend execution
is established by source generation. No app caller, production context issuer,
notification adapter, transport or UI integration is installed.

Implementation details requiring review:

- Each normal Save snapshots an immutable attempt reference before waiting.
  Shared completions have no caller Job as parent. Terminal failure/uncertainty
  is cached, and explicit retry/reconciliation uses a single-use referential token.
- The command admission mutex is short-lived. The protected local section calls
  store.insert directly, captures receipts before fake notification and finalizes
  shared outcomes before propagating cancellation. Session-lock acquisition inside
  the store remains after protected admission and may commit despite cancellation.
- The Room adapter never interprets a thrown store exception as rollback proof.
  It conservatively records unconfirmed outcomes. DEFINITELY_ROLLED_BACK is a
  typed persistence-boundary result exercised by pure controlled storage tests;
  native rollback and absence of partial rows are independently checked by Room tests.
- The proof verifier uses the unchanged ASCII-only preparation profile. No broader
  normalization capability or global production verifier has been installed.
- The ASCII Room fixture includes literal independent wire/digest expectations from
  a standalone contract calculation without application modules. Their correctness
  remains a source-review item, not a new runtime parity or general Unicode claim.

Only ActivityLocalSaveStateTest and ActivityLocalSaveRoomHostTest are candidates
for separately approved exact-filter offline host execution after source review.
Do not rerun closed storage, wire, dispatch, migration or WorkManager suites.
No staging, commit or push is authorized by this source checkpoint.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.
'@
    $out[$doc] = [IO.File]::ReadAllText((Join-Path (Get-Location) $doc), $utf8).Replace("`r`n", "`n").TrimEnd("`n") + "`n" + $checkpoint.Replace("`r`n", "`n") + "`n"
    $new = @($out.Keys | Where-Object { $_ -ne $doc })
    foreach ($p in $new) { if (Test-Path -LiteralPath $p) { throw 'LOCAL_SAVE_TARGET_ALREADY_EXISTS_NO_RERUN' } }
    if ($out.Count -ne 4 -or $new.Count -ne 3) { throw 'LOCAL_SAVE_SOURCE_SCOPE_MISMATCH' }
    if ([regex]::Matches($out['app/src/test/java/com/agrios/app/core/sync/ActivityLocalSaveStateTest.kt'], '@Test fun ').Count -ne 16 -or
        [regex]::Matches($out['app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityLocalSaveRoomHostTest.kt'], '@Test fun ').Count -ne 12) {
        throw 'LOCAL_SAVE_AUTHORED_METHOD_COUNT_MISMATCH'
    }
    foreach ($p in @($out.Keys)) {
        $out[$p] = $out[$p].Replace("`r`n", "`n").TrimEnd("`n") + "`n"
        if ([regex]::IsMatch($out[$p], '[\t ]+\n') -or [regex]::IsMatch($out[$p], '[\x00-\x08\x0B\x0C\x0E-\x1F]')) { throw 'LOCAL_SAVE_SOURCE_FORMAT_FAILED' }
    }
    foreach ($p in $pins.Keys) {
        if ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -cne $pins[$p]) { throw 'LOCAL_SAVE_PIN_CHANGED_BEFORE_WRITE' }
    }
    $backup = Join-Path (Get-Location) ('app/build/local-save-source-backup-' + [guid]::NewGuid())
    [IO.Directory]::CreateDirectory($backup) | Out-Null
    [IO.File]::Copy((Join-Path (Get-Location) $doc), (Join-Path $backup 'design.md'), $false)
    foreach ($p in $out.Keys) {
        $absolute = Join-Path (Get-Location) $p
        [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($absolute)) | Out-Null
        if ($p -eq $doc) { [IO.File]::WriteAllText($absolute, $out[$p], $utf8) }
        else {
            $stream = [IO.File]::Open($absolute, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
            try { $bytes = $utf8.GetBytes($out[$p]); $stream.Write($bytes, 0, $bytes.Length) } finally { $stream.Dispose() }
        }
        "$p sha256=$((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash)"
    }
    "generator_sha256=$((Get-FileHash -LiteralPath $PSCommandPath -Algorithm SHA256).Hash)"
    "authored_state_methods=$([regex]::Matches($out['app/src/test/java/com/agrios/app/core/sync/ActivityLocalSaveStateTest.kt'], '@Test fun ').Count)"
    "authored_room_methods=$([regex]::Matches($out['app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityLocalSaveRoomHostTest.kt'], '@Test fun ').Count)"
    'LOCAL_SAVE_SOURCE_WRITTEN_REQUIRES_INDEPENDENT_REVIEW'
    "backup_directory=$backup"
    'review_scope=5 builds=0 tests=0 database_opens=0 git_mutations=0'
    'Do not rerun this generator. Preserve a partial result on failure and stop for review.'
}
