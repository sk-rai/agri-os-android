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
