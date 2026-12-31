package com.agrios.app.data.repository

import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.core.sync.QueueDispatchLease
import com.agrios.app.data.local.dao.AuthDao
import com.agrios.app.data.remote.api.ActivityContextReadApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class ActivityContextIssue { ISSUED, INVALID_SELECTOR, SESSION_CHANGED, UNAVAILABLE, INVALID_RESPONSE, REQUEST_FAILED }
internal class ActivityContextGrant internal constructor(val origin: QueueDispatchLease,
    val context: ActivityLocalContext, val admission: ActivityLocalContextAdmission) {
    override fun toString() = "ActivityContextGrant(REDACTED)"
}
internal class ActivityContextIssueResult(val result: ActivityContextIssue, val grant: ActivityContextGrant? = null) {
    override fun toString() = "ActivityContextIssueResult(${result.name})"
}

/** Per-form runtime only. No production composition, scheduler, storage or automatic read. */
internal class ActivityContextIssuer(private val dao: AuthDao, private val coordinator: SessionExpiryCoordinator,
    private val api: ActivityContextReadApi, private val monotonicMillis: () -> Long = { System.nanoTime() / 1000000 }) {
    private val stateLock = Any() // Never acquire session guard while holding this monitor.
    private var generation = 0L
    private var exhausted = false
    fun invalidate() = synchronized(stateLock) {
        if (generation == Long.MAX_VALUE) exhausted = true else generation++
    }
    private fun fresh(start: Long): Boolean = try {
        Math.subtractExact(monotonicMillis(), start) in 0L..60000L
    } catch (_: Exception) { false }
    private fun validGeneration(g: Long) = !exhausted && generation == g
    suspend fun issue(cycle: String, selectedStage: String, expectedFarmer: String? = null): ActivityContextIssueResult =
        try { issueCaptured(cycle, selectedStage, expectedFarmer) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { ActivityContextIssueResult(ActivityContextIssue.REQUEST_FAILED) }
    private suspend fun issueCaptured(cycle: String, selectedStage: String, expectedFarmer: String?): ActivityContextIssueResult {
        val g = synchronized(stateLock) {
            if (generation == Long.MAX_VALUE) exhausted = true else generation++
            generation
        }
        currentCoroutineContext().ensureActive()
        fun failed(kind: ActivityContextIssue) = ActivityContextIssueResult(kind)
        if (!ActivityContextResponseBoundary.canonicalId(cycle) || !ActivityContextResponseBoundary.canonicalId(selectedStage) ||
            (expectedFarmer != null && !ActivityContextResponseBoundary.canonicalId(expectedFarmer))) return failed(ActivityContextIssue.INVALID_SELECTOR)
        if (!coordinator.owns(dao)) return failed(ActivityContextIssue.SESSION_CHANGED)
        val selected = coordinator.requestLease() ?: return failed(ActivityContextIssue.SESSION_CHANGED)
        val origin = QueueDispatchLease(coordinator, selected)
        if (selected.state.role != "FARMER" || !ActivityContextResponseBoundary.canonicalId(selected.state.tenantId.orEmpty()) ||
            !ActivityContextResponseBoundary.canonicalId(selected.state.userId.orEmpty())) return failed(ActivityContextIssue.SESSION_CHANGED)
        val start = try { monotonicMillis() } catch (_: Exception) { return failed(ActivityContextIssue.REQUEST_FAILED) }
        if (!synchronized(stateLock) { validGeneration(g) } || !coordinator.isCurrentLease(selected) ||
            !synchronized(stateLock) { validGeneration(g) }) return failed(ActivityContextIssue.SESSION_CHANGED)
        val facts = try {
            val response = api.get(cycle, origin)
            try {
                response.body().use { body ->
                    if (response.code() != 200) return failed(ActivityContextIssue.UNAVAILABLE)
                    if (body == null) return failed(ActivityContextIssue.INVALID_RESPONSE)
                    withContext(Dispatchers.IO) { ActivityContextResponseBoundary.decode(body) }
                }
            } finally { response.errorBody()?.close() }
        } catch (e: CancellationException) { throw e }
        catch (_: ActivityContextRejected) { return failed(ActivityContextIssue.INVALID_RESPONSE) }
        catch (_: Exception) { return failed(ActivityContextIssue.REQUEST_FAILED) }
        currentCoroutineContext().ensureActive()
        if (facts.tenant != selected.state.tenantId || facts.actor != selected.state.userId || facts.cycle != cycle ||
            facts.stage != selectedStage || (expectedFarmer != null && facts.farmer != expectedFarmer)) return failed(ActivityContextIssue.INVALID_RESPONSE)
        val published = coordinator.withCurrentLease(selected) {
            synchronized(stateLock) {
                if (!validGeneration(g) || !fresh(start)) null else {
                    val context = ActivityLocalContext(origin, facts.farmer, facts.cycle, facts.stage, facts.code, emptyList())
                    var consumed = false
                    val admission = ActivityLocalContextAdmission { requested, c ->
                        currentCoroutineContext().ensureActive()
                        if (requested.coordinator !== coordinator || requested.selected.epoch != selected.epoch ||
                            requested.selected.state != selected.state) false else coordinator.withCurrentLease(selected) {
                            synchronized(stateLock) {
                                val allowed = !consumed && validGeneration(g) && fresh(start) && c.boundTo(origin) &&
                                    c.farmerId == facts.farmer && c.cycleId == facts.cycle && c.stageId == facts.stage &&
                                    c.stageCode == facts.code && c.dependencies.isEmpty()
                                if (allowed) consumed = true
                                allowed
                            }
                        } == true
                    }
                    ActivityContextGrant(origin, context, admission)
                }
            }
        } ?: return failed(ActivityContextIssue.SESSION_CHANGED)
        return ActivityContextIssueResult(ActivityContextIssue.ISSUED, published)
    }
    override fun toString() = "ActivityContextIssuer(REDACTED)"
}
