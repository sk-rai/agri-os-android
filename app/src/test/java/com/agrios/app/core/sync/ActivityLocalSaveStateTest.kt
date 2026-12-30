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
