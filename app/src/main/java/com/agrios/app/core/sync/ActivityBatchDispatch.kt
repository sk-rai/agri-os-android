package com.agrios.app.core.sync

import com.agrios.app.data.repository.ActivityPair
import com.agrios.app.data.repository.QueuedActivityStore
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Injected fake-only boundary. No Retrofit adapter, scheduler or production caller is installed. */
internal fun interface ActivityBatchTransport {
    suspend fun send(frozenBatch: ByteArray, origin: QueueDispatchLease): ActivityBatchReply
}
internal class ActivityBatchReply(val status: Int, body: ByteArray) {
    private val retained = body.copyOf()
    fun bytes() = retained.copyOf()
    override fun toString() = "ActivityBatchReply(REDACTED)"
}
internal enum class ActivityDispatchPhase { BEFORE_RESERVATION, RESERVING, RESERVED, BEFORE_TRANSPORT, RESPONSE, BEFORE_SETTLEMENT, SETTLING, SETTLED }
internal enum class ActivityDispatchCode { STALE, EMPTY, VERIFIED, HELD }
internal enum class ActivityDispatchFailure { ADMISSION, PREPARATION, RESERVATION, TRANSPORT, RESPONSE, SETTLEMENT }
internal class ActivityDispatchResult(val code: ActivityDispatchCode, val accepted: Int = 0, val held: Int = 0) {
    override fun toString() = "ActivityDispatchResult(code=$code, accepted=$accepted, held=$held)"
}
internal class ActivityDispatchRejected(val category: ActivityDispatchFailure) : IllegalStateException("ACTIVITY_DISPATCH_${category.name}")

/** One batch, shared queue mutex, original lease; no retries and no follow-up drain. */
internal class ActivityBatchDispatch(
    private val store: QueuedActivityStore,
    private val transport: ActivityBatchTransport,
    private val lock: QueueSingleFlight = QueueSingleFlight.applicationQueue,
    private val clock: () -> Long = System::currentTimeMillis,
    private val claim: () -> String = { UUID.randomUUID().toString() },
    private val phase: suspend (ActivityDispatchPhase) -> Unit = {},
) {
    suspend fun dispatch(origin: QueueDispatchLease): ActivityDispatchResult = lock.lockedActivity {
        currentCoroutineContext().ensureActive()
        var captured: List<ActivityPair>? = null
        var category = ActivityDispatchFailure.ADMISSION
        try {
            if (!store.admitsDispatch(origin)) return@lockedActivity ActivityDispatchResult(ActivityDispatchCode.STALE)
            category = ActivityDispatchFailure.PREPARATION
            val selected = store.select(origin, clock(), 20)
            if (selected.isEmpty()) return@lockedActivity ActivityDispatchResult(ActivityDispatchCode.EMPTY)
            val body = frozenBatch(selected) // Includes duplicate-ID and aggregate ingress preflight before any reservation.
            phase(ActivityDispatchPhase.BEFORE_RESERVATION)
            currentCoroutineContext().ensureActive()
            category = ActivityDispatchFailure.RESERVATION
            withContext(NonCancellable) {
                // Assignment occurs before leaving this context: cancellation cannot lose a committed attempt.
                captured = store.reserve(origin, selected, claim(), clock()) { phase(ActivityDispatchPhase.RESERVING) }
                phase(ActivityDispatchPhase.RESERVED)
            }
            currentCoroutineContext().ensureActive()
            check(store.admitsDispatch(origin)) { "ACTIVITY_DISPATCH_STALE" }
            phase(ActivityDispatchPhase.BEFORE_TRANSPORT)
            currentCoroutineContext().ensureActive()
            check(store.admitsDispatch(origin)) { "ACTIVITY_DISPATCH_STALE" }
            category = ActivityDispatchFailure.TRANSPORT
            val reply = transport.send(body.copyOf(), origin)
            category = ActivityDispatchFailure.RESPONSE
            phase(ActivityDispatchPhase.RESPONSE)
            currentCoroutineContext().ensureActive()
            check(reply.status == 200) { "ACTIVITY_DISPATCH_HTTP" }
            val attempt = checkNotNull(captured)
            val outcomes = ActivityResponseBoundary.decode(reply.bytes(), attempt)
            phase(ActivityDispatchPhase.BEFORE_SETTLEMENT)
            currentCoroutineContext().ensureActive()
            category = ActivityDispatchFailure.SETTLEMENT
            store.settleDispatch(origin, attempt, outcomes.accepted, outcomes.held) { phase(ActivityDispatchPhase.SETTLING) }
            phase(ActivityDispatchPhase.SETTLED)
            currentCoroutineContext().ensureActive()
            ActivityDispatchResult(if (outcomes.held.isEmpty()) ActivityDispatchCode.VERIFIED else ActivityDispatchCode.HELD,
                outcomes.accepted.size, outcomes.held.size)
        } catch (failure: Exception) {
            val primary = if (failure is CancellationException) failure else ActivityDispatchRejected(category)
            captured?.let { attempt ->
                try { withContext(NonCancellable) { store.protectDispatch(attempt) } }
                catch (_: Exception) { primary.addSuppressed(IllegalStateException("ACTIVITY_CAPTURE_HOLD_FAILED")) }
            }
            throw primary
        }
    }
    internal companion object {
        fun frozenBatch(rows: List<ActivityPair>): ByteArray {
            check(rows.size in 1..20 && rows.map { it.queue.eventId }.toSet().size == rows.size) { "ACTIVITY_BATCH_INVALID" }
            val wires = rows.map { it.intent.eventWireUtf8 }
            val total = wires.sumOf { it.size.toLong() } + rows.size - 1 + 13
            check(total <= ActivityWireJson.BODY_BYTES) { "ACTIVITY_BATCH_LIMIT" }
            val out = ByteArrayOutputStream(total.toInt())
            out.write("{\"events\":[".toByteArray(Charsets.US_ASCII))
            wires.forEachIndexed { index, bytes -> if (index != 0) out.write(','.code); out.write(bytes) }
            out.write("]}".toByteArray(Charsets.US_ASCII))
            val body = out.toByteArray()
            // Structural validation only; never render or replace the retained bytes.
            val parsed = ActivityWireJson.parse(body) as? ActivityJson.Obj ?: error("ACTIVITY_BATCH_INVALID")
            check(parsed.members.keys == setOf("events") &&
                (parsed.members["events"] as? ActivityJson.Seq)?.values?.size == rows.size) { "ACTIVITY_BATCH_INVALID" }
            return body
        }
    }
}
