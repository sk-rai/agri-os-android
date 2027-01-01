param([switch]$Approved)
$ErrorActionPreference = 'Stop'
if (-not $Approved) { throw 'Source-only operator approval required.' }
$root = 'C:\Users\SANTOSH\Documents\FarmInt'
$design = 'docs/android-activity-isolated-form-design.md'
$designPin = '6F94FD0667B78749E7432A5FCEB488C62F214AF1D4FC17D8584D42F48EE5C587'
$head = & git -C $root rev-parse HEAD
if ($LASTEXITCODE -ne 0 -or $head.Trim() -ne '773b6260b0e3a63e57604944ff810f96b08727af') { throw 'Baseline mismatch.' }
$pins = @{
    $design = $designPin
    'app/src/main/java/com/agrios/app/data/repository/ActivitySaveEngine.kt' = '5AAA8E5B42293FE86E57D45051D97208DDB86381890B703D79E2C8D191A48DAF'
    'app/src/main/java/com/agrios/app/data/repository/ActivitySaveOrchestrator.kt' = 'DD3AB28F55B5F6F2D5328122226BACA3B235B142F3DCE5DFA87DF987DC3EE79B'
    'app/src/main/java/com/agrios/app/data/repository/RestrictedActivitySaveFactory.kt' = 'B971E6F49D0EC225927712B30C1CF1161EF9E883E1B0F657A07441E5D2AB2CD1'
}
foreach ($p in $pins.Keys) { if ((Get-FileHash -LiteralPath (Join-Path $root $p) -Algorithm SHA256).Hash -ne $pins[$p]) { throw ('Input mismatch: ' + $p) } }
$sources = [ordered]@{}
$sources['app/src/main/java/com/agrios/app/ui/activity/ActivityDraftModel.kt'] = @'
package com.agrios.app.ui.activity

import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.core.sync.QueueDispatchLease
import com.agrios.app.data.local.dao.AuthDao
import java.util.UUID

internal class ActivityDraftRejected : IllegalStateException("ACTIVITY_DRAFT_REJECTED")
internal enum class DraftField(val wire: String, val kind: Kind) {
    TYPE("activity_type", Kind.TYPE), DATE("activity_date", Kind.DATE),
    QUANTITY("quantity", Kind.DECIMAL), AREA("area_applied", Kind.DECIMAL),
    RECOMMENDED("recommended_quantity", Kind.DECIMAL), ACTUAL("actual_quantity", Kind.DECIMAL),
    COST("cost_amount", Kind.DECIMAL), LAT("gps_lat", Kind.DECIMAL), LNG("gps_lng", Kind.DECIMAL), DURATION("duration_hours", Kind.DECIMAL),
    INPUT_CODE("input_code", Kind.CODE), QUANTITY_UNIT("quantity_unit", Kind.CODE), AREA_UNIT("area_unit", Kind.CODE),
    RECOMMENDED_UNIT("recommended_quantity_unit", Kind.CODE), ACTUAL_UNIT("actual_quantity_unit", Kind.CODE),
    PRODUCT_CODE("product_code", Kind.CODE), PACKAGE_SKU("package_sku", Kind.CODE), IRRIGATION("irrigation_source", Kind.CODE),
    INPUT_NAME("input_name", Kind.TEXT), NOTES("notes", Kind.TEXT), REASON("dosage_variance_reason", Kind.TEXT),
    INPUT_RULE("input_rule_id", Kind.ID), PRODUCT("product_id", Kind.ID), PACKAGE("package_id", Kind.ID);
    enum class Kind { TYPE, DATE, DECIMAL, CODE, TEXT, ID }
}
internal sealed class DraftCell {
    object Null : DraftCell()
    class Text(val raw: String) : DraftCell() { override fun toString() = "DraftCell(REDACTED)" }
}
internal fun draftId(raw: String): Boolean = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(raw) &&
    try { UUID.fromString(raw).toString() == raw } catch (_: IllegalArgumentException) { false }
internal fun draftCode(raw: String): Boolean = raw.isNotEmpty() && raw.length <= 50 && raw.all {
    it.code in 1..127 && it !in 'a'..'z' && it != ' '
} && raw.first() !in "\t\n\r\u000b\u000c\u001c\u001d\u001e\u001f" && raw.last() !in "\t\n\r\u000b\u000c\u001c\u001d\u001e\u001f"
internal class ActivityDraftModel private constructor(private val cells: Map<DraftField, DraftCell>) {
    constructor() : this(DraftField.values().associateWith { DraftCell.Null })
    fun cell(field: DraftField): DraftCell = cells.getValue(field)
    fun edit(field: DraftField, value: DraftCell): ActivityDraftModel {
        val copy = cells + (field to value)
        if (copy.any { (_, c) -> c is DraftCell.Text && c.raw.toByteArray(Charsets.UTF_8).size > 262144 }) throw ActivityDraftRejected()
        if (copy.entries.sumOf { (f, c) -> f.wire.length.toLong() + if (c is DraftCell.Text) c.raw.toByteArray(Charsets.UTF_8).size else 0 } > 1048576L) throw ActivityDraftRejected()
        return ActivityDraftModel(copy)
    }
    fun fields(): Map<String, String?> = cells.mapKeys { it.key.wire }.mapValues { (_, c) -> (c as? DraftCell.Text)?.raw }
    fun checked(): Map<String, String?> {
        val fields = fields()
        for ((f, c) in cells) {
            val s = (c as? DraftCell.Text)?.raw
            if (s == null) { if (f in setOf(DraftField.TYPE, DraftField.DATE)) throw ActivityDraftRejected(); continue }
            if (s.any { it.code !in 1..127 }) throw ActivityDraftRejected()
            when (f.kind) {
                DraftField.Kind.ID -> if (!draftId(s)) throw ActivityDraftRejected()
                DraftField.Kind.DECIMAL -> if (s.length > 1024 || !Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?").matches(s) || Regex("-0(?:\\.0+)?").matches(s)) throw ActivityDraftRejected()
                DraftField.Kind.DATE -> if (!Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(s)) throw ActivityDraftRejected()
                DraftField.Kind.TYPE -> if (s !in setOf("FERTILIZER", "PESTICIDE", "IRRIGATION", "LABOR", "MACHINERY", "HARVEST", "SEED", "OTHER")) throw ActivityDraftRejected()
                else -> Unit // Closed preparation owns canonicalization, calendar and numeric bounds.
            }
        }
        return fields
    }
    override fun toString() = "ActivityDraftModel(REDACTED)"
}
internal class DraftStageOption(val instance: String, val cycle: String, val cycleStatus: String,
    val stageStatus: String, val code: String) { override fun toString() = "DraftStageOption(REDACTED)" }
/** Explicit synthetic provenance only. Cannot turn ordinary cached/production DTOs into authority. */
internal class DraftStageBatch private constructor(private val dao: AuthDao, private val coordinator: SessionExpiryCoordinator,
    private val original: QueueDispatchLease, val cycle: String, val expectedFarmer: String?, options: List<DraftStageOption>) {
    private val options = options.toList()
    private val provenance = Any()
    class Selection internal constructor(internal val batch: Any, internal val option: DraftStageOption) {
        override fun toString() = "DraftSelection(REDACTED)"
    }
    fun choose(instance: String, origin: QueueDispatchLease): Selection {
        valid(origin); return Selection(provenance, options.singleOrNull { it.instance == instance } ?: throw ActivityDraftRejected())
    }
    fun selected(selection: Selection, origin: QueueDispatchLease): DraftStageOption {
        valid(origin)
        if (selection.batch !== provenance || options.none { it === selection.option }) throw ActivityDraftRejected()
        return selection.option
    }
    fun instances(origin: QueueDispatchLease): List<String> { valid(origin); return options.map { it.instance } }
    private fun valid(origin: QueueDispatchLease) {
        if (!coordinator.owns(dao) || origin.coordinator !== coordinator || original.coordinator !== coordinator ||
            origin.selected.state != original.selected.state || origin.selected.epoch != original.selected.epoch ||
            coordinator.sessionEpoch.value != original.selected.epoch || original.selected.state.role != "FARMER" ||
            !draftId(cycle) || (expectedFarmer != null && !draftId(expectedFarmer)) || options.isEmpty() ||
            options.map { it.instance }.distinct().size != options.size || options.any {
                !draftId(it.instance) || it.cycle != cycle || it.cycleStatus != "ACTIVE" || it.stageStatus != "ACTIVE" || !draftCode(it.code)
            }) throw ActivityDraftRejected()
    }
    companion object {
        fun synthetic(dao: AuthDao, coordinator: SessionExpiryCoordinator, origin: QueueDispatchLease,
            cycle: String, farmer: String?, options: List<DraftStageOption>): DraftStageBatch =
            DraftStageBatch(dao, coordinator, origin, cycle, farmer, options).also { it.valid(origin) }
    }
    override fun toString() = "DraftStageBatch(REDACTED)"
}
'@
$sources['app/src/main/java/com/agrios/app/ui/activity/ActivityDraftHolder.kt'] = @'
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
'@
$sources['app/src/main/java/com/agrios/app/ui/activity/ActivityDraftScreen.kt'] = @'
package com.agrios.app.ui.activity

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Uninstalled surface. Caller retains holder and supplies actual instance choices; no app lookup. */
@Composable
internal fun ActivityDraftScreen(holder: ActivityDraftHolder) {
    val revision by holder.changes.collectAsState()
    @Suppress("UNUSED_VARIABLE") val observedRevision = revision
    val view = holder.view() // Rechecks current owner/epoch; never render a replayed raw draft snapshot.
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Isolated activity draft - synchronization disabled")
        Text(view.message.text)
        val model = view.model
        if (model != null) {
            Text("Currency: INR. Dependencies: none.")
            for (instance in view.instances) {
                Button(onClick = { holder.select(instance) }, enabled = view.editable) { Text("Select stage instance $instance") }
            }
            for (field in DraftField.values()) {
                val cell = model.cell(field)
                val text = (cell as? DraftCell.Text)?.raw
                Text(field.wire)
                if (text == null) {
                    Button(onClick = { holder.edit(field, DraftCell.Text("")) }, enabled = view.editable) { Text("Include") }
                } else {
                    OutlinedTextField(value = text, onValueChange = { holder.edit(field, DraftCell.Text(it)) },
                        enabled = view.editable, label = { Text(field.wire) }, modifier = Modifier.fillMaxWidth())
                    if (field !in setOf(DraftField.TYPE, DraftField.DATE)) {
                        TextButton(onClick = { holder.edit(field, DraftCell.Null) }, enabled = view.editable) { Text("Clear to null") }
                    }
                }
            }
            Button(onClick = { holder.save() }, enabled = view.editable && !view.working && view.selected) { Text("Save locally") }
            if (view.followUps.isNotEmpty() && !view.working) {
                Text("Follow-ups are requests only; the original operation must authorize them.")
                for (action in view.followUps) TextButton(onClick = { holder.follow(action) }) { Text(action.name) }
            }
        }
        TextButton(onClick = { holder.close() }) { Text("Close without deleting retained work") }
    }
}
'@
$sources['app/src/test/java/com/agrios/app/core/sync/ActivityDraftHolderTest.kt'] = @'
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
'@
$sources['app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityDraftFormRoomHostTest.kt'] = @'
package com.agrios.app.core.sync

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.local.entity.SyncQueueEntity
import com.agrios.app.data.remote.api.ActivityContextFakeHttp
import com.agrios.app.data.repository.*
import com.agrios.app.ui.activity.*
import com.google.gson.JsonParser
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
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
class ActivityDraftFormRoomHostTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun json() = """{"context_version":"crop_activity_context.v1","tenant_id":"${id(10)}","actor_id":"${id(11)}","role":"FARMER","relationship":"SELF","farmer_id":"${id(12)}","crop_cycle_id":"${id(13)}","cycle_status":"ACTIVE","stage_instance_id":"${id(18)}","stage_code":"NURSERY_STAGE","stage_status":"ACTIVE"}"""
    private inner class Fixture(val db: AppDatabase) {
        lateinit var origin: QueueDispatchLease
        lateinit var h: ActivityDraftHolder
        val requests = AtomicInteger(); val allocations = AtomicInteger()
        var response = json()
        var status = 200
        var phase: suspend (ActivitySavePhase, ActivitySaveAction) -> Unit = { _, _ -> }
        var holderPhase: suspend (DraftHolderPhase) -> Unit = {}
        suspend fun login(user: String = id(11)) {
            check(db.sessionExpiry.completeAuthentication(db.sessionExpiry.beginAuthentication(), AuthStateEntity(jwt = "synthetic-draft-room",
                deviceKey = null, userId = user, tenantId = id(10), role = "FARMER", mobileNumber = null, isAuthenticated = true)))
        }
        suspend fun open() {
            login(); origin = QueueDispatchLease(db.sessionExpiry, checkNotNull(db.sessionExpiry.requestLease()))
            db.syncQueueDao().enqueue(SyncQueueEntity(id(9000), "PARCEL", id(9001), "UPDATE", "{\"unrelated\":true}",
                syncStatus = "FAILED", retryCount = 2, createdAt = 1, originTenantId = id(10), originUserId = id(11)))
            val batch = DraftStageBatch.synthetic(db.authDao(), db.sessionExpiry, origin, id(13), id(12),
                listOf(DraftStageOption(id(18), id(13), "ACTIVE", "ACTIVE", "NURSERY_STAGE")))
            h = ActivityDraftHolder.syntheticRoom(db, origin, batch, ActivityContextFakeHttp { request ->
                requests.incrementAndGet()
                check(request.method == "GET" && request.url.encodedPath == "/api/v1/crop-cycles/${id(13)}/activity-context")
                check(request.header("Authorization") == "Bearer synthetic-draft-room" && request.header("X-Actor-ID") == id(11) && request.header("X-Tenant-ID") == id(10))
                val tag = checkNotNull(request.tag(QueueDispatchLease::class.java))
                check(tag.coordinator === db.sessionExpiry && tag.selected.state == origin.selected.state && tag.selected.epoch == origin.selected.epoch)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("synthetic").body(response.toResponseBody()).build()
            }, ids = { id(100 + allocations.incrementAndGet()) }, enginePhase = { p, a -> phase(p, a) }, phase = { holderPhase(it) })
            withTimeout(30000) { h.changes.first { h.view().model != null } }
        }
        fun fill() {
            check(h.edit(DraftField.TYPE, DraftCell.Text("OTHER")) && h.edit(DraftField.DATE, DraftCell.Text("2026-11-17")))
            check(h.select(id(18)))
        }
        suspend fun done(t: DraftSubmission?) { withTimeout(30000) { checkNotNull(t).await() } }
        suspend fun pair(): ActivityPair {
            val dao = db.queuedActivityIntentDao()
            return ActivityPair(dao.capturedQueues(id(10), id(11), id(101), id(102)).single(), dao.capturedIntents(id(10), id(11), id(101), id(102)).single())
        }
        suspend fun close() { h.close(); withContext(NonCancellable) { withTimeout(30000) { h.awaitOwnedWork() } } }
    }
    private fun exercise(block: suspend (Fixture) -> Unit) = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication(); check(app.javaClass == Application::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val f = Fixture(db)
        try { f.open(); try { block(f) } finally { f.close() } } finally { db.close() }
    }
    private suspend fun snapshot(db: AppDatabase, unaffected: Boolean = false): Map<String, List<String>> = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        val names = sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name").use { c ->
            buildList { while (c.moveToNext()) { val name = c.getString(0); if (!unaffected || name != "queued_activity_intents") add(name) } }
        }
        names.associateWith { table ->
            check(Regex("[A-Za-z_][A-Za-z_0-9]*").matches(table))
            val columns = sql.query("PRAGMA table_info(`$table`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            check(columns.all { Regex("[A-Za-z_][A-Za-z_0-9]*").matches(it) })
            val projection = columns.joinToString(",") { "typeof(`$it`),hex(CAST(`$it` AS BLOB))" }
            val where = if (unaffected && table == "sync_queue") " WHERE event_id='${id(9000)}'" else ""
            sql.query("SELECT $projection FROM `$table`$where").use { c -> buildList { while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "NULL" else c.getString(it) }) }.sorted() }
        }
    }
    private fun proof(pair: ActivityPair) {
        val i = pair.intent
        check(i.tenantId == id(10) && i.userId == id(11) && i.activityId == id(101) && i.eventId == id(102))
        check(i.farmerId == id(12) && i.cropCycleId == id(13) && i.requestedStageId == id(18) && i.requestedStageCode == "NURSERY_STAGE")
        val event = JsonParser.parseString(String(i.eventWireUtf8, Charsets.UTF_8)).asJsonObject
        check(event.getAsJsonArray("dependency_ids").size() == 0 && pair.queue.dependencyIds == null)
        val payload = event.getAsJsonObject("payload")
        for ((key, value) in mapOf("farmer_id" to id(12), "crop_cycle_id" to id(13), "requested_stage_id" to id(18), "requested_stage_code" to "NURSERY_STAGE", "cost_currency" to "INR")) check(payload.get(key).asString == value)
        check(JsonParser.parseString(pair.queue.payload) == payload && ActivityWirePreparation().verifier().verifies(pair.queue, i))
        val digest = MessageDigest.getInstance("SHA-256").digest(i.canonicalIntentText.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
        check(digest == i.intentSha256)
    }
    @Test fun noMountEditOrSelectionWritesAndUnrelatedQueueIsSeeded() = exercise { f ->
        val before = snapshot(f.db); check(before.getValue("sync_queue").size == 1)
        f.fill(); repeat(10) { f.h.view() }
        check(snapshot(f.db) == before && f.requests.get() == 0 && f.allocations.get() == 0)
    }
    @Test fun localSavePersistsExactPairAndNeverClaimsServerConfirmation() = exercise { f ->
        val unaffected = snapshot(f.db, true); f.fill(); f.done(f.h.save())
        val pair = f.pair(); proof(pair)
        check(pair.intent.disposition == "PENDING" && pair.queue.syncStatus == "PENDING" && !pair.queue.dispatchReserved)
        check(f.h.view().message == DraftMessage.SAVED && f.h.view().message.text.contains("Not confirmed by server"))
        check(snapshot(f.db, true) == unaffected && f.requests.get() == 1 && f.allocations.get() == 2)
    }
    @Test fun rawDecimalsAndNullEmptyWhitespaceSurviveUntilClosedNormalization() = exercise { f ->
        f.fill(); check(f.h.edit(DraftField.QUANTITY, DraftCell.Text("1.00")) && f.h.edit(DraftField.LAT, DraftCell.Text("-12.50")))
        check(f.h.edit(DraftField.NOTES, DraftCell.Text("  \n")) && f.h.edit(DraftField.INPUT_NAME, DraftCell.Text("")))
        f.done(f.h.save()); val pair = f.pair(); proof(pair)
        val payload = JsonParser.parseString(pair.queue.payload).asJsonObject
        check(payload.get("quantity").asString == "1" && payload.get("gps_lat").asString == "-12.5")
        check(payload.get("notes").asString == "  \n" && payload.get("input_name").asString == "" && payload.get("product_id").isJsonNull)
        check(f.h.view().model!!.fields()["quantity"] == "1.00")
    }
    @Test fun invalidLexicalSelectorsAndUnicodeProduceNoReadOrPair() = exercise { f ->
        val before = snapshot(f.db); f.fill(); f.h.edit(DraftField.QUANTITY, DraftCell.Text("1e2")); check(f.h.save() == null)
        check(f.h.view().model!!.fields()["quantity"] == "1e2")
        f.h.edit(DraftField.QUANTITY, DraftCell.Null); f.h.edit(DraftField.NOTES, DraftCell.Text("e\u0301")); check(f.h.save() == null)
        check(!f.h.select(id(19)) && snapshot(f.db) == before && f.requests.get() == 0 && f.allocations.get() == 0)
    }
    @Test fun contextMismatchCannotBecomeLocalSaveOrGenericFallback() = exercise { f ->
        val before = snapshot(f.db); f.fill(); f.response = json().replace(id(18), id(19)); f.done(f.h.save())
        check(snapshot(f.db) == before && f.requests.get() == 1 && f.allocations.get() == 0)
        check(f.h.view().message != DraftMessage.SAVED && f.h.view().message != DraftMessage.NOT_SAVED)
    }
    @Test fun duplicateTapsAndReattachmentNeverInsertAgain() = exercise { f ->
        f.fill(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.phase = { p, _ -> if (p == ActivitySavePhase.PROTECTED) { entered.complete(Unit); release.await() } }
        val t = checkNotNull(f.h.save())
        try {
            withTimeout(30000) { entered.await() }; repeat(10) { check(f.h.save() === t) }
            release.complete(Unit); f.done(t); val before = snapshot(f.db)
            repeat(10) { f.h.view(); f.done(t); check(f.h.save() === t) }
            check(snapshot(f.db) == before && f.requests.get() == 1 && f.allocations.get() == 2); proof(f.pair())
        } finally { release.complete(Unit) }
    }
    @Test fun accountReplacementBeforePreparationCreatesNoPairAndHidesDraft() = exercise { f ->
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); f.fill()
        f.phase = { p, _ -> if (p == ActivitySavePhase.BEFORE_ISSUE) { entered.complete(Unit); release.await() } }
        val t = f.h.save()
        try {
            withTimeout(30000) { entered.await() }; f.login(id(99)); release.complete(Unit); f.done(t)
            check(f.h.view().model == null && f.h.view().message == DraftMessage.DETACHED && f.allocations.get() == 0)
            check(f.db.queuedActivityIntentDao().scanIntents().isEmpty() && f.requests.get() == 0)
        } finally { release.complete(Unit) }
    }
    @Test fun completedTicketWaitsForGuardedPublicationEvenWithRealRoomReceipt() = exercise { f ->
        f.fill(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val completed = CompletableDeferred<Unit>()
        f.phase = { p, _ -> if (p == ActivitySavePhase.BEFORE_FEEDBACK) { entered.complete(Unit); release.await() } }
        f.holderPhase = { if (it == DraftHolderPhase.TICKET_COMPLETE) completed.complete(Unit) }
        val t = f.h.save()
        try {
            withTimeout(30000) { entered.await(); completed.await() }; proof(f.pair()); check(f.h.view().message == DraftMessage.WORKING)
            release.complete(Unit); f.done(t); check(f.h.view().message == DraftMessage.SAVED)
        } finally { release.complete(Unit) }
    }
    @Test fun verifierlessRecoveryPreservesProofAndDoesNotMakeFeedbackPending() = exercise { f ->
        val unaffected = snapshot(f.db, true); f.fill(); f.done(f.h.save()); val initial = f.pair(); proof(initial)
        QueueSingleFlight.applicationQueue.lockedActivity {
            f.db.sessionExpiry.quarantineActivityQueue(); f.db.syncQueueDao().recoverInterruptedSubmissions()
        }
        val held = f.pair(); proof(held)
        check(held.intent.disposition == "INTEGRITY_HELD" && held.intent.diagnosticCode == "ACTIVITY_INTEGRITY_HELD")
        check(held.queue.syncStatus == "PENDING" && held.queue.dispatchReserved && held.queue.lastError == "ACTIVITY_INTEGRITY_HELD")
        check(held.intent.dispatchClaimId == null && held.queue.dispatchClaimId == null)
        check(held.intent.canonicalIntentText == initial.intent.canonicalIntentText && held.intent.intentSha256 == initial.intent.intentSha256 && held.intent.eventWireUtf8.contentEquals(initial.intent.eventWireUtf8))
        check(f.h.view().message == DraftMessage.SAVED && !f.h.view().message.text.contains("pending", true))
        check(snapshot(f.db, true) == unaffected && f.requests.get() == 1 && f.allocations.get() == 2)
        val after = snapshot(f.db); f.done(f.h.save()); check(snapshot(f.db) == after)
    }
    @Test fun disposalAfterCommittedSaveKeepsPairAndNoReplacementAuthority() = exercise { f ->
        f.fill(); f.done(f.h.save()); val before = snapshot(f.db); proof(f.pair())
        f.h.close(); f.h.close(); withTimeout(30000) { f.h.awaitOwnedWork() }
        check(f.h.view().model == null && f.h.save() == null && f.h.follow(DraftFollow.RETRY) == null)
        check(snapshot(f.db) == before && f.allocations.get() == 2 && f.requests.get() == 1)
    }
    @Test fun retainedHeldAndSyncedDispositionsAreNotRearmedByDuplicateUiActions() = exercise { f ->
        f.fill(); val t = f.h.save(); f.done(t)
        for ((disposition, status) in listOf("UNCERTAIN_HELD" to "SYNCING", "INTEGRITY_HELD" to "PENDING", "SYNCED" to "SYNCED")) {
            val claim = if (disposition == "INTEGRITY_HELD") null else id(400)
            val diagnostic = if (disposition == "SYNCED") null else if (disposition == "INTEGRITY_HELD") "ACTIVITY_INTEGRITY_HELD" else "ACTIVITY_OUTCOME_UNCONFIRMED"
            f.db.withTransaction {
                f.db.openHelper.writableDatabase.execSQL("UPDATE queued_activity_intents SET disposition=?,dispatch_claim_id=?,diagnostic_code=?,accepted_outcome=? WHERE activity_id=? AND event_id=?",
                    arrayOf(disposition, claim, diagnostic, if (disposition == "SYNCED") "COMMITTED" else null, id(101), id(102)))
                f.db.openHelper.writableDatabase.execSQL("UPDATE sync_queue SET sync_status=?,dispatch_reserved=1,dispatch_claim_id=?,last_error=? WHERE event_id=? AND activity_intent_id=?",
                    arrayOf(status, claim, diagnostic, id(102), id(101)))
            }
            val established = f.pair(); proof(established)
            check(established.intent.disposition == disposition && established.queue.syncStatus == status && established.queue.dispatchReserved)
            check(established.intent.dispatchClaimId == claim && established.queue.dispatchClaimId == claim)
            check(established.intent.diagnosticCode == diagnostic && established.queue.lastError == diagnostic)
            val before = snapshot(f.db)
            check(f.h.save() === t); f.done(t)
            check(snapshot(f.db) == before && f.requests.get() == 1 && f.allocations.get() == 2)
        }
        // This is duplicate UI observation, not a recreated holder or proof of process-death reconciliation.
    }
}
'@

# Preflight the entire scope before any source target is written. No generator rerun.
$generatorTarget = 'tools/prepare-reviewed-activity-draft-ui-source.ps1'
foreach ($relative in @($sources.Keys) + @($generatorTarget)) {
    if (Test-Path -LiteralPath (Join-Path $root $relative)) { throw ('Target exists; do not rerun: ' + $relative) }
}
foreach ($p in $pins.Keys) { if ((Get-FileHash -LiteralPath (Join-Path $root $p) -Algorithm SHA256).Hash -ne $pins[$p]) { throw ('Input changed: ' + $p) } }
$utf8 = New-Object System.Text.UTF8Encoding($false, $true)
$backup = Join-Path $root ('app\build\activity-draft-source-backup-' + [guid]::NewGuid().ToString())
[void][System.IO.Directory]::CreateDirectory($backup)
$designPath = Join-Path $root $design
$oldDesign = [System.IO.File]::ReadAllBytes($designPath)
[System.IO.File]::WriteAllBytes((Join-Path $backup 'android-activity-isolated-form-design.md'), $oldDesign)
$methods = @{}
foreach ($relative in $sources.Keys) {
    $text = $sources[$relative].Replace("`r`n", "`n").TrimEnd() + "`n"
    $path = Join-Path $root $relative
    [void][System.IO.Directory]::CreateDirectory([System.IO.Path]::GetDirectoryName($path))
    $stream = New-Object System.IO.FileStream($path, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write)
    try { $bytes = $utf8.GetBytes($text); $stream.Write($bytes, 0, $bytes.Length) } finally { $stream.Dispose() }
    if ($relative -match 'Test\.kt$') { $methods[$relative] = [regex]::Matches($text, '@Test\s+fun\s+([A-Za-z_][A-Za-z_0-9]*)').Count }
}
$target = Join-Path $root $generatorTarget
[void][System.IO.Directory]::CreateDirectory([System.IO.Path]::GetDirectoryName($target))
$self = [System.IO.File]::ReadAllBytes($PSCommandPath)
$stream = New-Object System.IO.FileStream($target, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write)
try { $stream.Write($self, 0, $self.Length) } finally { $stream.Dispose() }
$note = @'

## Source-only implementation inventory - independent review pending

Generated against accepted design SHA-256
6F94FD0667B78749E7432A5FCEB488C62F214AF1D4FC17D8584D42F48EE5C587
and Android baseline 773b6260b0e3a63e57604944ff810f96b08727af.
The retained generator preserves that original design pin. Do not rerun it on existing
targets. Five Kotlin source additions, this design and the generator are the seven-file
review scope. No existing engine, facade, context, storage, coordinator, navigation,
manifest or build configuration was changed. The screen has no installed caller.

The holder retains one admission before authorization, keeps engine objects private,
waits for worker completion before guarded feedback, and withholds replacement authority
after unresolved holder observation. Pending cancellation after authority return does
not imply no engine follow-up. Private completion handles are read-only waiter boundaries.
The named synthetic constructors always require terminal HTTP and explicit synthetic
persistence or a supplied in-memory Room fixture. No real-client injection is exposed.

Stage batches carry exact coordinator/DAO/lease provenance, explicit ACTIVE cycle/stage
values, unique instance identities and cycle binding. They are synthetic selector data,
not a production context issuer or permission attestation. Closed fresh-context checks
still authorize preparation. Raw lexical draft values are not filtered or coerced.

Host and Room method inventories are printed by the source-only generator. They are
authored assertions, NOT executed passes. Independent source review must confirm coverage
and identities before proposing a separate exact-class host runner. Actual Compose
rendering, semantics and device/lifecycle verification remain unestablished and separately
gated. No test or compilation ran while authoring/generating this tranche.

Production enablement, operation recreation, multi-window behavior, production context
origin/deployment, recovery policy and outbound synchronization remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.
'@
if ((Get-FileHash -LiteralPath $designPath -Algorithm SHA256).Hash -ne $designPin) { throw 'Design changed; preserve partial source and stop.' }
$newDesign = ($utf8.GetString($oldDesign).TrimEnd() + "`n" + $note + "`n").Replace("`r`n", "`n")
[System.IO.File]::WriteAllBytes($designPath, $utf8.GetBytes($newDesign))
foreach ($relative in @($sources.Keys) + @($design, $generatorTarget)) {
    Write-Output ($relative + ' sha256=' + (Get-FileHash -LiteralPath (Join-Path $root $relative) -Algorithm SHA256).Hash)
}
foreach ($relative in $methods.Keys) { Write-Output ('authored_methods=' + $methods[$relative] + ' source=' + $relative) }
Write-Output 'ACTIVITY_DRAFT_SOURCE_WRITTEN_REQUIRES_INDEPENDENT_REVIEW'
Write-Output ('backup_directory=' + $backup)
Write-Output 'review_scope=7 source_targets=5 builds=0 tests=0 database_opens=0 network_calls=0 git_mutations=0'
Write-Output 'Do not rerun this generator. Preserve partial results and stop on failure.'
