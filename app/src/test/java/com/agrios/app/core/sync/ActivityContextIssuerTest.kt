package com.agrios.app.core.sync

import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.data.local.dao.AuthDao
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.remote.api.*
import com.agrios.app.data.repository.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Response as HttpResponse
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import org.junit.Test
import retrofit2.Response

class ActivityContextIssuerTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private class Accounts : AuthDao {
        val row = MutableStateFlow<AuthStateEntity?>(null)
        var writes = 0
        var readFailure: Exception? = null
        override fun observeAuthState() = row
        override suspend fun getAuthState(): AuthStateEntity? { readFailure?.let { throw it }; return row.value }
        override suspend fun saveAuthState(state: AuthStateEntity) { writes++; row.value = state }
        override suspend fun clearAuth() { writes++; row.value = null }
    }
    private fun facts() = linkedMapOf("context_version" to "crop_activity_context.v1", "tenant_id" to id(10),
        "actor_id" to id(11), "role" to "FARMER", "relationship" to "SELF", "farmer_id" to id(12),
        "crop_cycle_id" to id(13), "cycle_status" to "ACTIVE", "stage_instance_id" to id(18),
        "stage_code" to "NURSERY_STAGE", "stage_status" to "ACTIVE")
    private fun json(m: Map<String, String> = facts()) = m.entries.joinToString(",", "{", "}") { "\"${it.key}\":\"${it.value}\"" }
    private inner class Fixture {
        val accounts = Accounts().also { it.row.value = AuthStateEntity(jwt = "synthetic-context-session", deviceKey = null,
            userId = id(11), tenantId = id(10), role = "FARMER", mobileNumber = null, isAuthenticated = true) }
        val c = SessionExpiryCoordinator(accounts)
        var now = 100L
        var calls = 0
        var answer: suspend (String, QueueDispatchLease) -> Response<ResponseBody> = { _, _ -> Response.success(json().toResponseBody()) }
        val api = object : ActivityContextReadApi {
            override suspend fun get(cycle: String, origin: QueueDispatchLease): Response<ResponseBody> {
                calls++; return answer(cycle, origin)
            }
        }
        val issuer = ActivityContextIssuer(accounts, c, api) { now }
        suspend fun grant(issuer: ActivityContextIssuer = this.issuer) = checkNotNull(issuer.issue(id(13), id(18), id(12)).grant)
        suspend fun replace(user: String = id(11), tenant: String = id(10)) {
            check(c.completeAuthentication(c.beginAuthentication(), accounts.row.value!!.copy(userId = user, tenantId = tenant)))
        }
    }
    private fun rejected(kind: ActivityContextFailure = ActivityContextFailure.INVALID, body: () -> Unit) {
        var actual: ActivityContextFailure? = null
        try { body() } catch (e: ActivityContextRejected) { actual = e.category; check(e.cause == null) }
        check(actual == kind) { "EXPECTED_CONTEXT_REJECTION" }
    }
    private fun denied(result: ActivityContextIssueResult) { check(result.grant == null && result.result != ActivityContextIssue.ISSUED) }
    private class TrackedBody(bytes: ByteArray, private val declared: Long = bytes.size.toLong()) : ResponseBody() {
        private val buffer = Buffer().write(bytes)
        var closed = false
        override fun contentType(): MediaType? = null
        override fun contentLength() = declared
        override fun source(): BufferedSource = buffer
        override fun close() { closed = true; super.close() }
    }
    @Test fun explicitIssueOnlyAndExactCopiedContextConsumption() = runBlocking {
        val f = Fixture(); check(f.calls == 0)
        val g = f.grant(); check(f.calls == 1 && f.accounts.writes == 0)
        check(g.context.farmerId == id(12) && g.context.stageId == id(18) && g.context.dependencies.isEmpty())
        check(g.admission.admits(g.origin, g.context.snapshot()))
        check(!g.admission.admits(g.origin, g.context.snapshot()))
    }
    @Test fun allElevenFieldsAreMandatoryTypedAndClosed() {
        for (key in facts().keys) {
            val m = facts(); m.remove(key); rejected { ActivityContextResponseBoundary.decode(json(m).toByteArray()) }
            for (replacement in listOf("null", "true", "1", "[]", "{}")) {
                val bad = json().replace("\"$key\":\"${facts()[key]}\"", "\"$key\":$replacement")
                rejected { ActivityContextResponseBoundary.decode(bad.toByteArray()) }
            }
        }
        rejected { ActivityContextResponseBoundary.decode(json(facts() + ("permission" to "true")).toByteArray()) }
        ActivityContextResponseBoundary.decode(json(facts().entries.reversed().associate { it.toPair() }).toByteArray())
    }
    @Test fun canonicalIdentitiesStatusesAndAsciiCodesOnly() {
        for (k in listOf("tenant_id", "actor_id", "farmer_id", "crop_cycle_id", "stage_instance_id")) {
            for (v in listOf("00000000-0000-0000-0000-0000000000AF", "{${id(10)}}", id(10).replace("-", ""), " ${id(10)}"))
                rejected { ActivityContextResponseBoundary.decode(json(facts() + (k to v)).toByteArray()) }
        }
        for ((k, v) in listOf("role" to "ADMIN", "relationship" to "ASSIGNED", "cycle_status" to "PLANNED",
            "stage_status" to "IN_PROGRESS", "context_version" to "crop_activity_context.v2", "stage_code" to "nursery",
            "stage_code" to " A", "stage_code" to "A B", "stage_code" to "X".repeat(51), "stage_code" to "\u00c9"))
            rejected { ActivityContextResponseBoundary.decode(json(facts() + (k to v)).toByteArray()) }
    }
    @Test fun selectorOwnerRoleAndTemplateMismatchDenyBeforeAuthority() = runBlocking {
        val f = Fixture()
        denied(f.issuer.issue("bad", id(18))); denied(f.issuer.issue(id(13), "bad")); check(f.calls == 0)
        for ((k, v) in listOf("tenant_id" to id(99), "actor_id" to id(99), "farmer_id" to id(99),
            "crop_cycle_id" to id(99), "stage_instance_id" to id(77))) {
            f.answer = { _, _ -> Response.success(json(facts() + (k to v)).toResponseBody()) }
            denied(f.issuer.issue(id(13), id(18), id(12)))
        }
        f.accounts.row.value = f.accounts.row.value!!.copy(role = "farmer")
        val before = f.calls; denied(f.issuer.issue(id(13), id(18))); check(f.calls == before)
        val wrong = ActivityContextIssuer(Accounts(), f.c, f.api)
        denied(wrong.issue(id(13), id(18))); check(f.calls == before)
    }
    @Test fun accountTenantAndEpochReplacementInvalidateOutstandingGrants() = runBlocking {
        for (variant in 0..2) {
            val f = Fixture(); val g = f.grant()
            when (variant) { 0 -> f.replace(user = id(99)); 1 -> f.replace(tenant = id(99)); else -> f.replace() }
            check(!g.admission.admits(g.origin, g.context))
        }
    }
    @Test fun replacementDuringReadCannotPublish() = runBlocking {
        val f = Fixture()
        f.answer = { _, _ -> f.replace(); Response.success(json().toResponseBody()) }
        denied(f.issuer.issue(id(13), id(18)))
    }
    @Test fun newGenerationAndDismissalInvalidateCapabilities() = runBlocking {
        val f = Fixture(); val first = f.grant(); val second = f.grant()
        check(!first.admission.admits(first.origin, first.context))
        f.issuer.invalidate(); check(!second.admission.admits(second.origin, second.context))
        val third = f.grant(); denied(f.issuer.issue("bad", id(18)))
        check(!third.admission.admits(third.origin, third.context))
    }
    @Test fun reverseDeliveryAndDismissedReadCannotPublish() = runBlocking {
        val f = Fixture(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.answer = { _, _ -> if (f.calls == 1) { entered.complete(Unit); release.await() }; Response.success(json().toResponseBody()) }
        val old = async { f.issuer.issue(id(13), id(18)) }
        try {
            withTimeout(5000) { entered.await() }; val current = f.grant(); release.complete(Unit)
            denied(withTimeout(5000) { old.await() }); check(current.admission.admits(current.origin, current.context))
        } finally { release.complete(Unit); old.cancelAndJoin() }
        f.answer = { _, _ -> f.issuer.invalidate(); Response.success(json().toResponseBody()) }
        denied(f.issuer.issue(id(13), id(18)))
    }
    @Test fun freshnessAtSixtySecondsBackwardClockAndReadDuration() = runBlocking {
        for ((elapsed, allowed) in listOf(60000L to true, 60001L to false, -1L to false, Long.MAX_VALUE to false)) {
            val f = Fixture(); val g = f.grant(); f.now = if (elapsed == Long.MAX_VALUE) Long.MIN_VALUE else 100L + elapsed
            check(g.admission.admits(g.origin, g.context) == allowed)
        }
        val f = Fixture(); f.answer = { _, _ -> f.now += 60001; Response.success(json().toResponseBody()) }
        denied(f.issuer.issue(id(13), id(18)))
    }
    @Test fun simultaneousConsumptionGrantsExactlyOnce() = runBlocking {
        val f = Fixture(); val g = f.grant()
        val results = (1..20).map { async(Dispatchers.Default) { g.admission.admits(g.origin, g.context.snapshot()) } }.awaitAll()
        check(results.count { it } == 1)
    }
    @Test fun tupleTamperingAndCrossOriginCannotConsume() = runBlocking {
        val f = Fixture(); val g = f.grant(); val h = Fixture(); val foreign = h.grant()
        check(!g.admission.admits(foreign.origin, foreign.context))
        for (c in listOf(ActivityLocalContext(g.origin, id(99), id(13), id(18), "NURSERY_STAGE", emptyList()),
            ActivityLocalContext(g.origin, id(12), id(99), id(18), "NURSERY_STAGE", emptyList()),
            ActivityLocalContext(g.origin, id(12), id(13), id(77), "NURSERY_STAGE", emptyList()),
            ActivityLocalContext(g.origin, id(12), id(13), id(18), "OTHER", emptyList()),
            ActivityLocalContext(g.origin, id(12), id(13), id(18), "NURSERY_STAGE", listOf(id(16)))))
            check(!g.admission.admits(g.origin, c))
        check(g.admission.admits(g.origin, g.context))
    }
    @Test fun everyNon200AndRequestExceptionDeniesAndCloses() = runBlocking {
        val f = Fixture()
        for (status in listOf(201, 204, 400, 401, 403, 404, 422, 500)) {
            val body = TrackedBody(json().toByteArray())
            f.answer = { _, _ -> if (status in 200..299) Response.success(status, body) else Response.error(status, body) }
            denied(f.issuer.issue(id(13), id(18))); check(body.closed)
        }
        f.answer = { _, _ -> throw IOException("synthetic") }; denied(f.issuer.issue(id(13), id(18)))
        check(f.accounts.writes == 0)
    }
    @Test fun cancellationPropagatesAndInvalidBodyCloses() = runBlocking {
        val f = Fixture(); var propagated = false
        f.answer = { _, _ -> throw CancellationException("synthetic") }
        try { f.issuer.issue(id(13), id(18)) } catch (_: CancellationException) { propagated = true }
        check(propagated)
        val body = TrackedBody("{}".toByteArray()); f.answer = { _, _ -> Response.success(body) }
        denied(f.issuer.issue(id(13), id(18))); check(body.closed)
    }
    @Test fun strictEncodingDuplicateDecodedKeysAndTrailingDocument() {
        for (bytes in listOf(byteArrayOf(0xc3.toByte(), 0x28), ("\ufeff" + json()).toByteArray(),
            (json() + "{}").toByteArray(), "{\"x\":1,\"\\u0078\":2}".toByteArray(),
            "\"\\ud800\"".toByteArray(), "[01]".toByteArray(), "[1.]".toByteArray(), "[true,]".toByteArray()))
            rejected { ActivityContextResponseBoundary.inspectJson(bytes) }
        ActivityContextResponseBoundary.inspectJson("\"\\ud83d\\ude00\"".toByteArray())
    }
    @Test fun declaredAndUnknownLengthBodyLimitsAreIndependentOfSchema() {
        val base = json(); val exact = (base + " ".repeat(ActivityContextResponseBoundary.BODY - base.length)).toByteArray()
        for (declared in listOf(-1L, exact.size.toLong())) {
            val body = TrackedBody(exact, declared)
            body.use { ActivityContextResponseBoundary.decode(it) }; check(body.closed)
        }
        for (body in listOf(TrackedBody(exact + byteArrayOf(32), -1L), TrackedBody(base.toByteArray(), exact.size + 1L)))
            body.use { rejected(ActivityContextFailure.BODY_LIMIT) { ActivityContextResponseBoundary.decode(it) } }
    }
    @Test fun decodedStringScalarLimitsHaveObservableCategories() {
        // Schema cannot admit a 262144-byte field. Test the identical reader directly.
        fun quoted(s: String) = ("\"" + s + "\"").toByteArray()
        ActivityContextResponseBoundary.inspectJson(quoted("a".repeat(262144)))
        rejected(ActivityContextFailure.STRING_LIMIT) { ActivityContextResponseBoundary.inspectJson(quoted("a".repeat(262145))) }
        ActivityContextResponseBoundary.inspectJson(quoted("\ud83d\ude00".repeat(65536)))
        rejected(ActivityContextFailure.STRING_LIMIT) { ActivityContextResponseBoundary.inspectJson(quoted("\ud83d\ude00".repeat(65536) + "a")) }
    }
    @Test fun depthNodeAndNumberLimitsUseReaderNotSchemaRejection() {
        ActivityContextResponseBoundary.inspectJson(("[".repeat(31) + "0" + "]".repeat(31)).toByteArray())
        rejected(ActivityContextFailure.DEPTH_LIMIT) { ActivityContextResponseBoundary.inspectJson(("[".repeat(32) + "0" + "]".repeat(32)).toByteArray()) }
        fun members(n: Int) = (0 until n).joinToString(",", "{", "}") { "\"K$it\":0" }.toByteArray()
        ActivityContextResponseBoundary.inspectJson(members(16383)) // root + 2 nodes/member
        rejected(ActivityContextFailure.NODE_LIMIT) { ActivityContextResponseBoundary.inspectJson(members(16384)) }
        ActivityContextResponseBoundary.inspectJson("1".repeat(1024).toByteArray())
        rejected(ActivityContextFailure.NUMBER_LIMIT) { ActivityContextResponseBoundary.inspectJson("1".repeat(1025).toByteArray()) }
    }
    @Test fun fakeHttpUsesExactRouteTagHeadersAndNoRetries() = runBlocking {
        val f = Fixture(); var calls = 0
        val fake = ActivityContextFakeClient.create(f.accounts, f.c) { request ->
            calls++; check(request.method == "GET" && request.url.encodedPath == "/api/v1/crop-cycles/${id(13)}/activity-context")
            val origin = checkNotNull(request.tag(QueueDispatchLease::class.java))
            check(origin.coordinator === f.c && request.header("X-Tenant-ID") == id(10) && request.header("X-Actor-ID") == id(11))
            check(request.header("Authorization") == "Bearer synthetic-context-session" && request.body == null)
            HttpResponse.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("synthetic")
                .body(json().toResponseBody()).build()
        }
        check(!fake.followRedirects && !fake.followSslRedirects && !fake.retryOnConnectionFailure && fake.callTimeoutMillis == 15000)
        val issuer = ActivityContextIssuer(f.accounts, f.c, fake.api) { f.now }
        check(issuer.issue(id(13), id(18)).grant != null && calls == 1)
        val lease = QueueDispatchLease(f.c, checkNotNull(f.c.requestLease())); f.replace()
        val response = fake.api.get(id(13), lease)
        response.errorBody()?.close(); response.body()?.close(); check(response.code() == 409 && calls == 1)
        fake.close()
    }
    @Test fun current401InvalidatesButStale401PreservesReplacement() = runBlocking {
        for (replace in listOf(false, true)) {
            val f = Fixture()
            val fake = ActivityContextFakeClient.create(f.accounts, f.c) { request ->
                if (replace) runBlocking { f.replace(user = id(99)) }
                HttpResponse.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("synthetic")
                    .body("{}".toResponseBody()).build()
            }
            val issuer = ActivityContextIssuer(f.accounts, f.c, fake.api) { f.now }
            denied(issuer.issue(id(13), id(18)))
            if (replace) check(f.accounts.row.value!!.userId == id(99) && f.accounts.row.value!!.isAuthenticated)
            else check(f.accounts.row.value!!.reauthRequired && !f.accounts.row.value!!.isAuthenticated)
            fake.close()
        }
    }
    @Test fun application304NeverIssuesOrRetries() = runBlocking {
        val f = Fixture(); var requests = 0
        val fake = ActivityContextFakeClient.create(f.accounts, f.c) { request ->
            requests++
            HttpResponse.Builder().request(request).protocol(Protocol.HTTP_1_1).code(304).message("synthetic")
                .body("".toResponseBody()).build()
        }
        try {
            val issuer = ActivityContextIssuer(f.accounts, f.c, fake.api) { f.now }
            denied(issuer.issue(id(13), id(18))); check(requests == 1)
        } finally { fake.close() }
    }
    @Test fun authStorageReadFailureDeniesWithoutTransportOrPublication() = runBlocking {
        val f = Fixture()
        val old = f.grant()
        val before = f.calls
        f.accounts.readFailure = IOException("synthetic-storage-read-failure")
        val result = f.issuer.issue(id(13), id(18))
        denied(result)
        check(result.result == ActivityContextIssue.SESSION_CHANGED && f.calls == before && f.accounts.writes == 0)
        // The failed new issue also invalidates the previously published capability.
        f.accounts.readFailure = null
        check(!old.admission.admits(old.origin, old.context))
    }
    @Test fun oversizedErrorBodiesAreDiscardedBeforeRetrofitCanBuffer() = runBlocking {
        class UnreadBody(private val declared: Long) : ResponseBody() {
            var reads = 0
            var closed = false
            private var remaining = 1048577L
            private val source = object : okio.Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    reads++
                    if (remaining == 0L) return -1
                    val count = minOf(byteCount, remaining, 8192L).toInt()
                    sink.write(ByteArray(count)); remaining -= count
                    return count.toLong()
                }
                override fun timeout() = okio.Timeout.NONE
                override fun close() { closed = true }
            }.buffer()
            override fun contentType(): MediaType? = null
            override fun contentLength() = declared
            override fun source(): BufferedSource = source
        }
        for (status in listOf(401, 404, 500)) for (length in listOf(-1L, 1048577L)) {
            val f = Fixture(); val body = UnreadBody(length); var requests = 0
            val fake = ActivityContextFakeClient.create(f.accounts, f.c) { request ->
                requests++
                HttpResponse.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("synthetic")
                    .body(body).build()
            }
            try {
                val issuer = ActivityContextIssuer(f.accounts, f.c, fake.api) { f.now }
                val result = issuer.issue(id(13), id(18))
                denied(result)
                check(result.result == ActivityContextIssue.UNAVAILABLE && requests == 1 && body.closed && body.reads == 0)
                if (status == 401) check(f.accounts.row.value!!.reauthRequired && !f.accounts.row.value!!.isAuthenticated)
                else check(f.accounts.writes == 0)
            } finally { fake.close() }
        }
    }
}
