package com.agrios.app.core.sync

import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.data.local.dao.AuthDao
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.remote.api.ActivityContextFakeHttp
import com.agrios.app.data.repository.*
import com.agrios.app.ui.activity.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActivityDraftHolderTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private class Accounts : AuthDao {
        val row = MutableStateFlow<AuthStateEntity?>(null)
        val observationFailure = MutableStateFlow(false)
        override fun observeAuthState(): Flow<AuthStateEntity?> = combine(row, observationFailure) { state, failed ->
            if (failed) throw IllegalStateException("SYNTHETIC_AUTH_OBSERVATION_FAILURE")
            state
        }
        val failNextRead = java.util.concurrent.atomic.AtomicBoolean(false)
        val failedReads = AtomicInteger()
        override suspend fun getAuthState(): AuthStateEntity? {
            if (failNextRead.compareAndSet(true, false)) {
                failedReads.incrementAndGet()
                throw IllegalStateException("SYNTHETIC_CORE_OBSERVATION_READ_FAILURE")
            }
            return row.value
        }
        override suspend fun saveAuthState(state: AuthStateEntity) { row.value = state }
        override suspend fun clearAuth() { row.value = null }
    }
    private fun json() = """{"context_version":"crop_activity_context.v1","tenant_id":"${id(10)}","actor_id":"${id(11)}","role":"FARMER","relationship":"SELF","farmer_id":"${id(12)}","crop_cycle_id":"${id(13)}","cycle_status":"ACTIVE","stage_instance_id":"${id(18)}","stage_code":"NURSERY_STAGE","stage_status":"ACTIVE"}"""
    private inner class Fixture {
        val dao = Accounts().also { it.row.value = AuthStateEntity(jwt = "synthetic-draft", deviceKey = null,
            userId = id(11), tenantId = id(10), role = "FARMER", mobileNumber = null, isAuthenticated = true) }
        val c = SessionExpiryCoordinator(dao)
        lateinit var origin: QueueDispatchLease
        lateinit var batch: DraftStageBatch
        lateinit var h: ActivityDraftHolder
        val requests = AtomicInteger(); val ids = AtomicInteger(); val writes = AtomicInteger(); val notices = AtomicInteger()
        var status = 200
        var response = json()
        var beforeResponse: () -> Unit = {}
        var insert: suspend (ActivityPair) -> ActivityLocalInsert = { ActivityLocalInsert.INSERTED }
        var enginePhase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> }
        var holderPhase: suspend (DraftHolderPhase) -> Unit = {}
        var handoff: () -> Unit = {}
        var beforeEngineAttach: () -> Unit = {}
        var beforeViewProvenance: () -> Unit = {}
        val pairs = java.util.Collections.synchronizedList(mutableListOf<ActivityPair>())
        suspend fun open(dispatcher: CoroutineDispatcher = Dispatchers.Default, engineDispatcher: CoroutineDispatcher = dispatcher) {
            origin = QueueDispatchLease(c, checkNotNull(c.requestLease()))
            batch = options()
            h = ActivityDraftHolder.synthetic(dao, c, origin, batch, ActivityContextFakeHttp { request ->
                requests.incrementAndGet()
                check(request.method == "GET" && request.url.encodedPath == "/api/v1/crop-cycles/${id(13)}/activity-context")
                check(request.header("Authorization") == "Bearer synthetic-draft" && request.header("X-Actor-ID") == id(11) && request.header("X-Tenant-ID") == id(10))
                val tag = checkNotNull(request.tag(QueueDispatchLease::class.java))
                check(tag.coordinator === c && tag.selected.state == origin.selected.state && tag.selected.epoch == origin.selected.epoch)
                beforeResponse()
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("synthetic").body(response.toResponseBody()).build()
            }, ActivityLocalPersistence { _, pair -> writes.incrementAndGet(); pairs.add(pair); insert(pair) },
                ActivityLocalNotification { _, _ -> notices.incrementAndGet() }, dispatcher, ids = { id(100 + ids.incrementAndGet()) },
                enginePhase = { p, a -> enginePhase(p, a) }, phase = { holderPhase(it) }, handoff = { handoff() },
                engineDispatcher = engineDispatcher, beforeEngineAttach = { beforeEngineAttach() }, beforeViewProvenance = { beforeViewProvenance() })
        }
        fun options(coordinator: SessionExpiryCoordinator = c, lease: QueueDispatchLease = origin,
            cycle: String = id(13), values: List<DraftStageOption> = listOf(DraftStageOption(id(18), cycle, "ACTIVE", "ACTIVE", "NURSERY_STAGE"))) =
            DraftStageBatch.synthetic(dao, coordinator, lease, cycle, id(12), values)
        suspend fun ready() { withTimeout(10000) { h.changes.first { h.view().model != null } } }
        fun fill() {
            check(h.edit(DraftField.TYPE, DraftCell.Text("OTHER")))
            check(h.edit(DraftField.DATE, DraftCell.Text("2026-11-17")))
            check(h.select(id(18)))
        }
        suspend fun done(action: DraftSubmission?) { withTimeout(10000) { checkNotNull(action).await() } }
        suspend fun replace(user: String = id(11)) {
            check(c.completeAuthentication(c.beginAuthentication(), dao.row.value!!.copy(userId = user)))
        }
        suspend fun close() { h.close(); withContext(NonCancellable) { withTimeout(10000) { h.awaitOwnedWork() } } }
    }
    private fun exercise(block: suspend Fixture.() -> Unit) = runBlocking {
        val f = Fixture(); f.open()
        try { f.ready(); f.block() } finally { f.close() }
    }
    private fun rejected(block: () -> Unit) {
        var hit = false; try { block() } catch (_: ActivityDraftRejected) { hit = true }; check(hit)
    }
    private fun validModel() = ActivityDraftModel().edit(DraftField.TYPE, DraftCell.Text("OTHER"))
        .edit(DraftField.DATE, DraftCell.Text("2026-11-17"))
    @Test fun exactlyTwentyFourClosedFieldsAndNoProducerOverrides() {
        val fields = validModel().checked()
        check(fields.size == 24 && fields.keys == DraftField.values().map { it.wire }.toSet())
        check(fields.keys.none { it in setOf("activity_id", "event_id", "cost_currency", "farmer_id", "crop_cycle_id", "requested_stage_id", "metadata") })
    }
    @Test fun nullEmptyAndWhitespaceRemainDistinct() {
        val original = validModel(); check(original.fields()["notes"] == null)
        val empty = original.edit(DraftField.NOTES, DraftCell.Text("")); check(empty.checked()["notes"] == "")
        val spaced = empty.edit(DraftField.NOTES, DraftCell.Text("  \n")); check(spaced.checked()["notes"] == "  \n")
        check(spaced.edit(DraftField.NOTES, DraftCell.Null).checked()["notes"] == null && original.fields()["notes"] == null)
    }
    @Test fun decimalPreflightNeverRepairsRawText() {
        for (s in listOf("1e2", "1,2", "01", ".5", "-0", "-0.00", "+1", "")) {
            val m = validModel().edit(DraftField.LAT, DraftCell.Text(s)); rejected { m.checked() }
            check(m.fields()["gps_lat"] == s)
        }
        check(validModel().edit(DraftField.LAT, DraftCell.Text("-12.50")).checked()["gps_lat"] == "-12.50")
    }
    @Test fun unsupportedUnicodeAndNulStayVisibleButDenySubmission() {
        for (s in listOf("e\u0301", "\uD83D\uDE00", "a\u0000b")) {
            val m = validModel().edit(DraftField.NOTES, DraftCell.Text(s)); rejected { m.checked() }; check(m.fields()["notes"] == s)
        }
    }
    @Test fun exactStringAndAggregateBoundaries() {
        val full = "a".repeat(262144)
        val m = validModel().edit(DraftField.NOTES, DraftCell.Text(full)); check(m.checked()["notes"] == full)
        rejected { m.edit(DraftField.NOTES, DraftCell.Text(full + "a")) }
        var n = m.edit(DraftField.INPUT_NAME, DraftCell.Text(full)).edit(DraftField.REASON, DraftCell.Text(full))
        val prior = n.fields(); rejected { n = n.edit(DraftField.INPUT_CODE, DraftCell.Text(full)) }; check(n.fields() == prior)
    }
    @Test fun invalidRequiredCellsAndUuidSpellingsRejectWithoutCoercion() {
        rejected { ActivityDraftModel().checked() }
        rejected { validModel().edit(DraftField.TYPE, DraftCell.Text("other")).checked() }
        for (s in listOf("", id(12).replace("-", ""), "{${id(12)}}", " ${id(12)}")) rejected { validModel().edit(DraftField.PRODUCT, DraftCell.Text(s)).checked() }
        check(validModel().edit(DraftField.PRODUCT, DraftCell.Text(id(12))).checked()["product_id"] == id(12))
    }
    @Test fun constructionObservationAndEditsHaveNoBusinessSideEffects() = exercise {
        repeat(5) { h.view(); h.changes.value }; fill(); h.edit(DraftField.NOTES, DraftCell.Text("private"))
        check(requests.get() == 0 && ids.get() == 0 && writes.get() == 0 && notices.get() == 0)
        check(!h.toString().contains("private") && !h.view().model.toString().contains("private"))
    }
    @Test fun exactStageInstanceRequiredNoCodeOrTemplateFallback() = exercise {
        fill(); check(!h.select("NURSERY_STAGE") && !h.select(id(19)) && h.save() == null)
        check(requests.get() == 0 && ids.get() == 0 && writes.get() == 0)
    }
    @Test fun activeCycleAndStageStatusesAreExplicit() = exercise {
        for (status in listOf("", "active", "IN_PROGRESS", "STARTED", "PENDING")) {
            rejected { options(values = listOf(DraftStageOption(id(18), id(13), status, "ACTIVE", "NURSERY_STAGE"))) }
            rejected { options(values = listOf(DraftStageOption(id(18), id(13), "ACTIVE", status, "NURSERY_STAGE"))) }
        }
        check(requests.get() == 0)
    }
    @Test fun duplicateAndCrossCycleOptionsReject() = exercise {
        val good = DraftStageOption(id(18), id(13), "ACTIVE", "ACTIVE", "NURSERY_STAGE")
        rejected { options(values = listOf(good, good)) }
        rejected { options(values = listOf(DraftStageOption(id(18), id(99), "ACTIVE", "ACTIVE", "NURSERY_STAGE"))) }
        rejected { options(values = listOf(DraftStageOption(id(18), id(13), "ACTIVE", "ACTIVE", "nursery stage"))) }
    }
    @Test fun equalOwnerEpochOnDifferentCoordinatorCannotStampOptions() = exercise {
        val other = SessionExpiryCoordinator(dao)
        val foreign = QueueDispatchLease(other, checkNotNull(other.requestLease()))
        check(foreign.selected.state == origin.selected.state && foreign.selected.epoch == origin.selected.epoch)
        rejected { options(other, origin) }; rejected { options(c, foreign) }
        val otherDao = Accounts().also { it.row.value = dao.row.value }
        rejected { DraftStageBatch.synthetic(otherDao, c, origin, id(13), id(12), listOf(DraftStageOption(id(18), id(13), "ACTIVE", "ACTIVE", "NURSERY_STAGE"))) }
    }
    @Test fun copiedBatchCannotRestampAnExistingSelection() = exercise {
        val selected = batch.choose(id(18), origin); val copy = options()
        rejected { copy.selected(selected, origin) }; check(batch.selected(selected, origin).instance == id(18))
    }
    @Test fun changedEpochInvalidatesSelectionBeforeHttp() = exercise {
        val selected = batch.choose(id(18), origin); replace()
        rejected { batch.selected(selected, origin) }; check(h.save() == null && requests.get() == 0 && ids.get() == 0)
    }
    @Test fun oneExplicitSaveFreezesAndCurrentDuplicatesJoin() = exercise {
        fill(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        enginePhase = { p, _ -> if (p == ActivitySavePhase.PROTECTED) { entered.complete(Unit); release.await() } }
        val t = checkNotNull(h.save())
        try {
            withTimeout(5000) { entered.await() }; check(h.save() === t)
            check(!h.edit(DraftField.NOTES, DraftCell.Text("changed")) && !h.select(id(18)))
            release.complete(Unit); done(t); check(h.view().message == DraftMessage.SAVED)
            check(h.save() === t && requests.get() == 1 && ids.get() == 2 && writes.get() == 1 && notices.get() == 1)
        } finally { release.complete(Unit) }
    }
    @Test fun ticketCompletionDoesNotPublishFeedbackEarly() = exercise {
        fill(); val blocked = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val ticket = CompletableDeferred<Unit>()
        enginePhase = { p, _ -> if (p == ActivitySavePhase.BEFORE_FEEDBACK) { blocked.complete(Unit); release.await() } }
        holderPhase = { if (it == DraftHolderPhase.TICKET_COMPLETE) ticket.complete(Unit) }
        val t = h.save()
        try {
            withTimeout(5000) { blocked.await(); ticket.await() }; check(h.view().message == DraftMessage.WORKING)
            release.complete(Unit); done(t); check(h.view().message == DraftMessage.SAVED)
        } finally { release.complete(Unit) }
    }
    @Test fun cancelledPublicationDoesNotInventSavedOrNotSavedMessage() = exercise {
        fill(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        enginePhase = { p, _ -> if (p == ActivitySavePhase.BEFORE_FEEDBACK) { entered.complete(Unit); release.await() } }
        val t = h.save()
        try {
            withTimeout(5000) { entered.await() }; h.cancelWork(); release.complete(Unit); done(t)
            check(h.view().message == DraftMessage.REVIEW && writes.get() == 1 && pairs.size == 1)
        } finally { release.complete(Unit) }
    }
    @Test fun cancelledUiWaiterDoesNotCancelOwnedSave() = exercise {
        fill(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        enginePhase = { p, _ -> if (p == ActivitySavePhase.PROTECTED) { entered.complete(Unit); release.await() } }
        val t = checkNotNull(h.save())
        try {
            withTimeout(5000) { entered.await() }
            val waiter = CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) { t.await() }
            waiter.cancelAndJoin(); check(waiter.isCancelled); release.complete(Unit); done(t)
            check(h.view().message == DraftMessage.SAVED && writes.get() == 1 && h.save() === t)
        } finally { release.complete(Unit) }
    }
    @Test fun atomicFollowupAdmissionCoalescesSameAndRejectsDifferentAction() = exercise {
        fill(); insert = { ActivityLocalInsert.DEFINITELY_ROLLED_BACK }; done(h.save())
        check(h.view().message == DraftMessage.NOT_SAVED)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val auth = AtomicInteger()
        holderPhase = { if (it == DraftHolderPhase.BEFORE_AUTHORIZE) { auth.incrementAndGet(); entered.complete(Unit); release.await() } }
        val next = checkNotNull(h.follow(DraftFollow.RETRY))
        try {
            withTimeout(5000) { entered.await() }; check(h.follow(DraftFollow.RETRY) === next)
            check(h.follow(DraftFollow.RECONCILE) == null && h.save() === next && writes.get() == 1)
            insert = { ActivityLocalInsert.INSERTED }; release.complete(Unit); done(next)
            check(auth.get() == 1 && writes.get() == 2 && ids.get() == 2 && requests.get() == 1 && h.view().message == DraftMessage.SAVED)
        } finally { release.complete(Unit) }
    }
    @Test fun cancelledFollowupBeforeAuthorizeDoesNotStartPersistence() = exercise {
        fill(); insert = { ActivityLocalInsert.DEFINITELY_ROLLED_BACK }; done(h.save())
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        holderPhase = { if (it == DraftHolderPhase.BEFORE_AUTHORIZE) { entered.complete(Unit); release.await() } }
        val t = h.follow(DraftFollow.RETRY)
        try {
            withTimeout(5000) { entered.await() }; h.cancelWork(); done(t)
            check(writes.get() == 1 && h.view().message == DraftMessage.REVIEW)
            holderPhase = {}; insert = { ActivityLocalInsert.INSERTED }
            done(h.follow(DraftFollow.RETRY)); check(writes.get() == 2 && ids.get() == 2 && h.view().message == DraftMessage.SAVED)
        } finally { release.complete(Unit) }
    }
    @Test fun neverEnteredFollowupFinalizesWithoutAutomaticRetry() = runBlocking {
        val queue = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val gate = java.util.concurrent.atomic.AtomicBoolean(false)
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (gate.get()) queue.add(block) else Dispatchers.Default.dispatch(context, block)
            }
        }
        val f = Fixture(); f.open(dispatcher)
        try {
            f.ready(); f.fill(); f.insert = { ActivityLocalInsert.DEFINITELY_ROLLED_BACK }; f.done(f.h.save())
            val entries = AtomicInteger(); f.holderPhase = { if (it == DraftHolderPhase.BEFORE_AUTHORIZE) entries.incrementAndGet() }
            gate.set(true)
            val next = f.h.follow(DraftFollow.RETRY)
            check(!queue.isEmpty()); f.h.cancelWork(); gate.set(false)
            repeat(10) { queue.poll()?.run() }; check(queue.isEmpty()); f.done(next)
            check(entries.get() == 0)
            check(f.writes.get() == 1 && f.h.view().message == DraftMessage.REVIEW)
            f.insert = { ActivityLocalInsert.INSERTED }; f.done(f.h.follow(DraftFollow.RETRY)); check(f.writes.get() == 2 && f.ids.get() == 2)
        } finally { gate.set(false); repeat(10) { queue.poll()?.run() }; f.close() }
    }
    @Test fun cancellationRequestedAfterAuthorityStillRetainsActualTicket() = exercise {
        fill(); insert = { ActivityLocalInsert.DEFINITELY_ROLLED_BACK }; done(h.save())
        val handed = AtomicInteger()
        enginePhase = { p, a -> if (a == ActivitySaveAction.RETRY && p == ActivitySavePhase.ENTERED) awaitCancellation() }
        insert = { ActivityLocalInsert.INSERTED }; handoff = { handed.incrementAndGet(); h.cancelWork() }
        val t = h.follow(DraftFollow.RETRY); done(t)
        withTimeout(10000) { h.awaitOwnedWork() }
        check(handed.get() == 1 && ids.get() == 2 && requests.get() == 1 && writes.get() == 1 && h.view().message == DraftMessage.REVIEW)
        handoff = {}; enginePhase = { _, _ -> }; done(h.follow(DraftFollow.RETRY))
        check(writes.get() == 2 && ids.get() == 2 && h.view().message == DraftMessage.SAVED)
    }
    @Test fun uncertaintySurvivesFailedReconciliationThenResolvesExactlyRetained() = exercise {
        fill(); insert = { ActivityLocalInsert.UNCONFIRMED }; done(h.save()); check(h.view().message == DraftMessage.UNCONFIRMED)
        insert = { ActivityLocalInsert.DEFINITELY_ROLLED_BACK }; done(h.follow(DraftFollow.RECONCILE))
        check(h.view().message == DraftMessage.UNCONFIRMED)
        insert = { ActivityLocalInsert.ALREADY_RETAINED }; done(h.follow(DraftFollow.RECONCILE))
        check(h.view().message == DraftMessage.RETAINED && ids.get() == 2 && requests.get() == 1 && notices.get() == 0)
        check(pairs.map { it.intent.activityId }.distinct().size == 1 && pairs.map { it.intent.eventId }.distinct().size == 1)
    }
    @Test fun restartAfterContextFailureRetainsOneOperation() = exercise {
        fill(); response = "{}"; done(h.save()); check(ids.get() == 0 && writes.get() == 0)
        response = json(); done(h.follow(DraftFollow.RESTART)); check(h.view().message == DraftMessage.SAVED)
        check(requests.get() == 2 && ids.get() == 2 && writes.get() == 1)
    }
    @Test fun explicitResumeAfterPreparedCancellationUsesSameCommand() = exercise {
        fill(); enginePhase = { p, _ -> if (p == ActivitySavePhase.AFTER_PREPARE) throw CancellationException("synthetic") }
        done(h.save()); check(h.view().message == DraftMessage.REVIEW && writes.get() == 0 && ids.get() == 2)
        enginePhase = { _, _ -> }; done(h.follow(DraftFollow.RESUME))
        check(h.view().message == DraftMessage.SAVED && writes.get() == 1 && requests.get() == 1 && ids.get() == 2)
    }
    @Test fun unavailableFreshCoreObservationCannotCreateHolderAuthority() = exercise {
        fill(); insert = { throw CancellationException("synthetic") }
        enginePhase = { p, _ -> if (p == ActivitySavePhase.BEFORE_OBSERVE) throw IllegalStateException("synthetic") }
        done(h.save()); val before = writes.get()
        // Closed engine remains the authority; no follow-up button can manufacture a core token.
        check(h.follow(DraftFollow.RECONCILE) == null && h.view().followUps.isEmpty())
        check(writes.get() == before && h.view().message == DraftMessage.REVIEW)
    }
    @Test fun resumeRetryAndReconcileCancellationBeforeAndAfterRegistrationKeepSameIds() = runBlocking {
        for (action in listOf(DraftFollow.RESUME, DraftFollow.RETRY, DraftFollow.RECONCILE)) {
            for (boundary in listOf(ActivitySavePhase.BEFORE_CORE, ActivitySavePhase.REGISTERED)) {
                val f = Fixture(); f.open(); f.ready(); f.fill()
                try {
                    f.insert = { if (action == DraftFollow.RECONCILE) ActivityLocalInsert.UNCONFIRMED else ActivityLocalInsert.DEFINITELY_ROLLED_BACK }
                    if (action == DraftFollow.RESUME) f.enginePhase = { p, _ -> if (p == ActivitySavePhase.AFTER_PREPARE) throw CancellationException("synthetic") }
                    f.done(f.h.save()); val before = f.writes.get()
                    val entered = CompletableDeferred<Unit>()
                    f.enginePhase = { p, a -> if (p == boundary && a.name == action.name) { entered.complete(Unit); awaitCancellation() } }
                    val t = f.h.follow(action)
                    withTimeout(5000) { entered.await() }; f.h.cancelWork(); f.done(t)
                    withTimeout(10000) { f.h.awaitOwnedWork() }
                    check(f.writes.get() == before && f.ids.get() == 2 && f.requests.get() == 1 && f.h.view().message == DraftMessage.REVIEW)
                    f.enginePhase = { _, _ -> }; f.insert = { if (action == DraftFollow.RECONCILE) ActivityLocalInsert.ALREADY_RETAINED else ActivityLocalInsert.INSERTED }
                    val next = when {
                        action == DraftFollow.RECONCILE -> DraftFollow.RECONCILE
                        action == DraftFollow.RESUME && boundary == ActivitySavePhase.BEFORE_CORE -> DraftFollow.RESUME
                        else -> DraftFollow.RETRY
                    }
                    f.done(f.h.follow(next)); check(f.writes.get() == before + 1 && f.ids.get() == 2 && f.requests.get() == 1)
                    check(f.h.view().message == if (action == DraftFollow.RECONCILE) DraftMessage.RETAINED else DraftMessage.SAVED)
                } finally { f.close() }
            }
        }
    }
    @Test fun followupCancelledWhileSessionAuthorizationWaitsNeverPersistsAutomatically() = exercise {
        fill(); insert = { ActivityLocalInsert.DEFINITELY_ROLLED_BACK }; done(h.save())
        val locked = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val entering = CompletableDeferred<Unit>()
        val blocker = CoroutineScope(currentCoroutineContext()).launch {
            c.withCurrentLease(origin.selected) { locked.complete(Unit); release.await() }
        }
        try {
            withTimeout(5000) { locked.await() }
            holderPhase = { if (it == DraftHolderPhase.BEFORE_AUTHORIZE) entering.complete(Unit) }
            val t = h.follow(DraftFollow.RETRY); withTimeout(5000) { entering.await() }
            check(writes.get() == 1); h.cancelWork(); done(t); check(writes.get() == 1)
            release.complete(Unit); withTimeout(5000) { blocker.join() }
            holderPhase = {}; insert = { ActivityLocalInsert.INSERTED }; done(h.follow(DraftFollow.RETRY))
            check(writes.get() == 2 && ids.get() == 2 && requests.get() == 1)
        } finally { release.complete(Unit); blocker.cancelAndJoin() }
    }
    @Test fun stale401CannotInvalidateReplacementSessionOrPublishOldFeedback() = exercise {
        fill(); val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        beforeResponse = { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) }; status = 401
        val t = h.save()
        try {
            check(withContext(Dispatchers.IO) { entered.await(5, java.util.concurrent.TimeUnit.SECONDS) })
            replace(id(99)); release.countDown(); done(t); withTimeout(10000) { h.awaitOwnedWork() }
            check(dao.row.value!!.userId == id(99) && dao.row.value!!.isAuthenticated && !dao.row.value!!.reauthRequired)
            check(h.view().model == null && h.view().message == DraftMessage.DETACHED && writes.get() == 0)
        } finally { release.countDown() }
    }
    @Test fun delayedSuccessAndFailureReductionsCannotSurviveDismissal() = runBlocking {
        for (failure in listOf(false, true)) {
            val f = Fixture(); f.open(); f.ready(); f.fill(); if (failure) f.response = "{}"
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.holderPhase = { if (it == DraftHolderPhase.BEFORE_REDUCTION) { entered.complete(Unit); release.await() } }
            val t = f.h.save()
            try {
                withTimeout(5000) { entered.await() }; f.h.close(); release.complete(Unit); f.done(t)
                check(f.h.view().model == null && f.h.view().message == DraftMessage.DETACHED)
            } finally { release.complete(Unit); f.close() }
        }
    }
    @Test fun changedOwnerHidesDraftAndRejectsActionsEvenBeforeCollectorDelivery() = exercise {
        fill(); h.edit(DraftField.NOTES, DraftCell.Text("owner-private")); replace(id(99))
        check(h.view().model == null && h.save() == null && !h.edit(DraftField.NOTES, DraftCell.Text("replacement")))
        check(requests.get() == 0 && ids.get() == 0 && writes.get() == 0)
    }
    @Test fun protectedCommitAfterDisposalIsNotReportedAsRollback() = exercise {
        fill(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        insert = { entered.complete(Unit); withContext(NonCancellable) { release.await() }; ActivityLocalInsert.INSERTED }
        val t = h.save()
        try {
            withTimeout(5000) { entered.await() }; h.close(); release.complete(Unit); done(t); withTimeout(10000) { h.awaitOwnedWork() }
            check(pairs.size == 1 && writes.get() == 1 && h.view().message == DraftMessage.DETACHED && h.view().model == null)
        } finally { release.complete(Unit) }
    }
    @Test fun oversizedEditIsRejectedWithoutDestroyingPreviousValue() = exercise {
        check(h.edit(DraftField.NOTES, DraftCell.Text("previous")))
        check(!h.edit(DraftField.NOTES, DraftCell.Text("a".repeat(262145))))
        check(h.view().model!!.fields()["notes"] == "previous" && h.view().message == DraftMessage.INVALID && requests.get() == 0)
    }
    @Test fun terminalCollectorSeesMessageAndFinishedTogether() = exercise {
        fill(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        holderPhase = { if (it == DraftHolderPhase.BEFORE_REDUCTION) { entered.complete(Unit); release.await() } }
        val observed = CompletableDeferred<DraftView>()
        val collector = CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
            h.changes.collect { val value = h.view(); if (value.message == DraftMessage.SAVED) observed.complete(value) }
        }
        val t = h.save()
        try {
            withTimeout(5000) { entered.await() }; check(h.view().working)
            release.complete(Unit)
            val terminal = withTimeout(5000) { observed.await() }
            check(!terminal.working && !terminal.editable && terminal.followUps.isEmpty()); done(t)
        } finally { release.complete(Unit); collector.cancelAndJoin() }
    }
    @Test fun successfulInsertedAndRetainedFeedbackRejectsAllFollowupsWithoutReplacement() = runBlocking {
        for (retained in listOf(false, true)) {
            val f = Fixture(); f.open(); f.ready(); f.fill()
            try {
                f.insert = { if (retained) ActivityLocalInsert.ALREADY_RETAINED else ActivityLocalInsert.INSERTED }
                val original = f.h.save(); f.done(original)
                val message = if (retained) DraftMessage.RETAINED else DraftMessage.SAVED
                check(f.h.view().message == message && !f.h.view().editable && f.h.view().followUps.isEmpty())
                for (action in DraftFollow.values()) check(f.h.follow(action) == null)
                check(f.h.save() === original && f.h.view().message == message && !f.h.view().working)
                check(f.requests.get() == 1 && f.ids.get() == 2 && f.writes.get() == 1 && f.notices.get() == if (retained) 0 else 1)
            } finally { f.close() }
        }
    }
    @Test fun authCollectionFailureAfterValidEmissionDetachesAndRejectsEveryAction() = exercise {
        fill(); check(h.view().model != null)
        dao.observationFailure.value = true
        withTimeout(5000) { h.changes.first { h.view().message == DraftMessage.DETACHED } }
        check(h.view().model == null && h.view().followUps.isEmpty() && h.save() == null)
        for (action in DraftFollow.values()) check(h.follow(action) == null)
        check(!h.edit(DraftField.NOTES, DraftCell.Text("replacement")) && requests.get() == 0 && ids.get() == 0 && writes.get() == 0)
    }
    @Test fun epochChangeBetweenDisplayCheckAndProvenanceReadReturnsDetachedNotException() = exercise {
        fill(); val boundary = AtomicInteger()
        beforeViewProvenance = {
            if (boundary.incrementAndGet() == 1) runBlocking { replace() }
        }
        val value = h.view()
        check(boundary.get() >= 1 && value.message == DraftMessage.DETACHED && value.model == null)
        check(h.save() == null && requests.get() == 0 && ids.get() == 0)
    }
    @Test fun disposalWhileFollowupAuthorizationWaitsSuppressesTicketAndFurtherWork() = exercise {
        fill(); insert = { ActivityLocalInsert.DEFINITELY_ROLLED_BACK }; done(h.save())
        val locked = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val entering = CompletableDeferred<Unit>()
        val blocker = CoroutineScope(currentCoroutineContext()).launch {
            c.withCurrentLease(origin.selected) { locked.complete(Unit); release.await() }
        }
        try {
            withTimeout(5000) { locked.await() }
            holderPhase = { if (it == DraftHolderPhase.BEFORE_AUTHORIZE) entering.complete(Unit) }
            val t = h.follow(DraftFollow.RETRY); withTimeout(5000) { entering.await() }
            h.close(); release.complete(Unit); done(t); withTimeout(5000) { blocker.join(); h.awaitOwnedWork() }
            check(h.view().message == DraftMessage.DETACHED && h.follow(DraftFollow.RETRY) == null)
            check(writes.get() == 1 && requests.get() == 1 && ids.get() == 2)
        } finally { release.complete(Unit); blocker.cancelAndJoin() }
    }
    @Test fun disposalDuringFollowTicketAttachmentRetainsLateTicketAndCancelsIt() = exercise {
        fill(); insert = { ActivityLocalInsert.DEFINITELY_ROLLED_BACK }; done(h.save())
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val attachments = AtomicInteger()
        beforeEngineAttach = { attachments.incrementAndGet(); entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
        insert = { ActivityLocalInsert.INSERTED }
        val t = h.follow(DraftFollow.RETRY)
        try {
            check(withContext(Dispatchers.IO) { entered.await(5, java.util.concurrent.TimeUnit.SECONDS) })
            h.close(); release.countDown(); done(t); withTimeout(10000) { h.awaitOwnedWork() }
            check(attachments.get() == 1 && writes.get() == 1 && ids.get() == 2 && requests.get() == 1)
            check(h.view().message == DraftMessage.DETACHED && h.save() == null)
        } finally { release.countDown() }
    }
    @Test fun cancellationBeforeInitialHolderEntryKeepsAlreadyExistingEngineReceipt() = runBlocking {
        val queue = java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val gate = java.util.concurrent.atomic.AtomicBoolean(false)
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (gate.get()) queue.add(block) else Dispatchers.Default.dispatch(context, block)
            }
        }
        val f = Fixture(); f.open(dispatcher, Dispatchers.Default); f.ready(); f.fill()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val holderEntries = AtomicInteger()
        f.enginePhase = { p, _ -> if (p == ActivitySavePhase.BEFORE_FEEDBACK) { entered.complete(Unit); release.await() } }
        f.holderPhase = { if (it == DraftHolderPhase.TICKET_RETAINED) holderEntries.incrementAndGet() }
        try {
            gate.set(true); val t = f.h.save()
            withTimeout(5000) { entered.await() }
            check(f.writes.get() == 1 && f.pairs.size == 1 && !queue.isEmpty())
            f.h.cancelWork(); release.complete(Unit); gate.set(false)
            repeat(10) { queue.poll()?.run() }; check(queue.isEmpty()); f.done(t)
            withTimeout(10000) { f.h.awaitOwnedWork() }
            check(holderEntries.get() == 0 && f.writes.get() == 1 && f.ids.get() == 2 && f.requests.get() == 1)
            check(f.h.view().message == DraftMessage.REVIEW && !f.h.view().working && f.h.view().followUps.isEmpty())
        } finally { release.complete(Unit); gate.set(false); repeat(10) { queue.poll()?.run() }; f.close() }
    }
    @Test fun failedFeedbackPublicationCannotInferTerminalMessageOrOfferFollowups() = exercise {
        fill(); val publications = AtomicInteger()
        enginePhase = { p, _ -> if (p == ActivitySavePhase.BEFORE_FEEDBACK) { publications.incrementAndGet(); throw java.io.IOException("synthetic") } }
        done(h.save()); withTimeout(10000) { h.awaitOwnedWork() }
        check(publications.get() >= 1 && writes.get() == 1 && pairs.size == 1)
        check(h.view().message == DraftMessage.REVIEW && !h.view().working && h.view().followUps.isEmpty())
        for (action in DraftFollow.values()) check(h.follow(action) == null)
        check(writes.get() == 1 && requests.get() == 1 && ids.get() == 2)
    }
    @Test fun sessionReplacementDuringBlockedSuccessAndFailurePublicationCannotRepublish() = runBlocking {
        for (failure in listOf(false, true)) {
            val f = Fixture(); f.open(); f.ready(); f.fill(); if (failure) f.response = "{}"
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.enginePhase = { p, _ -> if (p == ActivitySavePhase.BEFORE_FEEDBACK) { entered.complete(Unit); release.await() } }
            val t = f.h.save()
            try {
                withTimeout(5000) { entered.await() }; f.replace(id(99)); release.complete(Unit); f.done(t)
                withTimeout(10000) { f.h.awaitOwnedWork() }
                check(f.h.view().model == null && f.h.view().message == DraftMessage.DETACHED && f.h.view().followUps.isEmpty())
                check(f.writes.get() == if (failure) 0 else 1)
                check(f.h.save() == null && f.h.follow(DraftFollow.RESTART) == null)
            } finally { release.complete(Unit); f.close() }
        }
    }
    @Test fun registeredCancellationWithUnavailableFreshCoreStateSuppressesReconciliation() = exercise {
        // Establish the exact engine result through a real closed-engine control, not a forged result.
        val registered = AtomicInteger(); val observation = AtomicInteger(); val controlWrites = AtomicInteger()
        val controlIds = AtomicInteger(); val controlRequests = AtomicInteger()
        val observeFailure: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { p, _ ->
            if (p == ActivitySavePhase.REGISTERED) {
                registered.incrementAndGet(); throw CancellationException("synthetic")
            }
            if (p == ActivitySavePhase.BEFORE_OBSERVE) {
                observation.incrementAndGet(); dao.failNextRead.set(true)
            }
        }
        val control = ActivitySaveOrchestrator.fake(dao, c, origin, ActivityContextFakeHttp { request ->
            controlRequests.incrementAndGet()
            check(request.method == "GET" && request.header("Authorization") == "Bearer synthetic-draft")
            val tag = checkNotNull(request.tag(QueueDispatchLease::class.java))
            check(tag.coordinator === c && tag.selected.epoch == origin.selected.epoch && tag.selected.state == origin.selected.state)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("synthetic").body(json().toResponseBody()).build()
        }, ActivityLocalPersistence { _, _ -> controlWrites.incrementAndGet(); ActivityLocalInsert.INSERTED },
            ids = { id(500 + controlIds.incrementAndGet()) }, phase = observeFailure)
        var controlTicket: ActivitySaveTicket? = null
        try {
            val ticket = control.start(ActivitySaveDraft(id(13), id(18), id(12), mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17")))
            controlTicket = ticket
            val result = withTimeout(10000) { val value = ticket.await(); control.awaitWorker(ticket); value }
            check(result.detail == ActivitySaveDetail.CANCELLED && result.registered && result.latestCoreState == null)
            check(result.disposition == ActivitySaveDisposition.OUTCOME_UNCONFIRMED)
            var denied = false
            try { control.authorize(result, ActivitySaveAction.RECONCILE) } catch (_: ActivitySaveRejected) { denied = true }
            check(denied && controlRequests.get() == 1 && controlIds.get() == 2 && controlWrites.get() == 0)
            check(registered.get() == 1 && observation.get() == 1 && dao.failedReads.get() == 1)
        } finally {
            control.close()
            withContext(NonCancellable) { withTimeout(10000) { controlTicket?.let { control.awaitWorker(it) } } }
        }
        // Repeat the same witnessed path through the actual holder/engine composition.
        fill(); enginePhase = observeFailure
        done(h.save()); withTimeout(10000) { h.awaitOwnedWork() }
        check(registered.get() == 2 && observation.get() == 2 && dao.failedReads.get() == 2)
        check(h.view().message == DraftMessage.REVIEW && !h.view().working && h.view().followUps.isEmpty())
        val before = h.view().message
        for (action in DraftFollow.values()) check(h.follow(action) == null)
        check(h.view().message == before && requests.get() == 1 && ids.get() == 2 && writes.get() == 0 && notices.get() == 0)
    }
}
