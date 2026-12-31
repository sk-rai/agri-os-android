[CmdletBinding()]
param([switch]$Approved)
$ErrorActionPreference = 'Stop'
if (!$Approved) { throw 'SOURCE_ONLY_APPROVAL_REQUIRED' }
$root = 'C:\Users\SANTOSH\Documents\FarmInt'
Set-Location -LiteralPath $root
function Git-Read([string[]]$Arguments) {
    $old = $ErrorActionPreference
    try { $ErrorActionPreference = 'Continue'; $out = @(& git @Arguments); $code = $LASTEXITCODE }
    finally { $ErrorActionPreference = $old }
    if ($code -ne 0) { throw 'GIT_READ_FAILED' }
    return $out
}
if ((Git-Read @('rev-parse','HEAD')) -cne 'd7b248425fad8858d2bd2049622298a06ef3a65d') { throw 'BASELINE_MISMATCH' }
$doc = 'docs/android-activity-context-admission-design.md'
$pins = @{
    $doc = '03C09A9F5724A946C95DE68F025971E3C9270BCB72706AA26BC1D2247F47F372'
    'app/src/main/java/com/agrios/app/data/repository/ActivityLocalSave.kt' = '0F6ABC2B51E4B2A0110A03BF2E096E0476AC2029257AFDAB5AD613AA6CAAF98D'
    'app/src/main/java/com/agrios/app/core/auth/SessionExpiryCoordinator.kt' = 'A795DCEA6ED0D3E810EE27914764790BADE876384A046748C0C7FF7C5D5D815A'
    'app/src/main/java/com/agrios/app/core/sync/ActivityWirePreparation.kt' = '4A26F0804B9D94FA6E068D4D544D1EA4850043C771E5BCBD84D058E142E64F6D'
}
foreach ($p in $pins.Keys) {
    if ((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -cne $pins[$p]) { throw 'INPUT_IDENTITY_MISMATCH' }
}
$sources = [ordered]@{}
$sources['app/src/main/java/com/agrios/app/data/remote/api/ActivityContextReadApi.kt'] = @'
package com.agrios.app.data.remote.api

import com.agrios.app.core.auth.SessionExpiryCoordinator
import com.agrios.app.core.network.ApiConfig
import com.agrios.app.core.network.AuthInterceptor
import com.agrios.app.core.sync.QueueDispatchLease
import com.agrios.app.data.local.dao.AuthDao
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response as HttpResponse
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Streaming
import retrofit2.http.Tag

/** Declaration only. No production client, singleton, worker or caller is installed. */
internal interface ActivityContextReadApi {
    @Streaming
    @GET("crop-cycles/{cycle_id}/activity-context")
    suspend fun get(@Path("cycle_id") cycle: String, @Tag origin: QueueDispatchLease): Response<ResponseBody>
}

/** Mandatory terminal fake responder: this factory has NO socket/proceed path. */
internal fun interface ActivityContextFakeHttp { fun respond(request: Request): HttpResponse }
internal class ActivityContextFakeClient private constructor(private val client: OkHttpClient) : java.io.Closeable {
    // No entry point accepts an arbitrary OkHttpClient. Retrofit construction is private.
    val api: ActivityContextReadApi = Retrofit.Builder().baseUrl(ApiConfig.BASE_URL)
        .client(client).build().create(ActivityContextReadApi::class.java)
    val followRedirects get() = client.followRedirects
    val followSslRedirects get() = client.followSslRedirects
    val retryOnConnectionFailure get() = client.retryOnConnectionFailure
    val callTimeoutMillis get() = client.callTimeoutMillis
    override fun close() { client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll() }
    companion object {
        fun create(dao: AuthDao, coordinator: SessionExpiryCoordinator, fake: ActivityContextFakeHttp): ActivityContextFakeClient {
            require(coordinator.owns(dao)) { "ACTIVITY_CONTEXT_ORIGIN" }
            val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .retryOnConnectionFailure(false).callTimeout(15, TimeUnit.SECONDS)
                .connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    // Outermost response guard: AuthInterceptor handles protected 401 FIRST.
                    // Retrofit buffers non-2xx bodies even with @Streaming. Discard every
                    // non-200 body without reading it BEFORE Retrofit receives that response.
                    val response = chain.proceed(chain.request())
                    if (response.code == 200) response else {
                        response.body?.close()
                        response.newBuilder().removeHeader("Content-Length").removeHeader("Content-Encoding")
                            .body(ByteArray(0).toResponseBody()).build()
                    }
                }
                .addInterceptor(AuthInterceptor(dao, coordinator))
                .addInterceptor { chain -> fake.respond(chain.request()) }.build()
            return ActivityContextFakeClient(client)
        }
    }
}
'@
$sources['app/src/main/java/com/agrios/app/data/repository/ActivityContextResponseBoundary.kt'] = @'
package com.agrios.app.data.repository

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import okhttp3.ResponseBody

internal enum class ActivityContextFailure { INVALID, BODY_LIMIT, STRING_LIMIT, DEPTH_LIMIT, NODE_LIMIT, NUMBER_LIMIT }
internal class ActivityContextRejected(val category: ActivityContextFailure = ActivityContextFailure.INVALID) :
    IllegalArgumentException("ACTIVITY_CONTEXT_${category.name}")

/** Independent bounded grammar; no changes to closed wire or settlement readers. */
internal object ActivityContextResponseBoundary {
    const val BODY = 1048576
    const val STRING = 262144
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    fun canonicalId(value: String) = uuid.matches(value)
    fun canonicalCode(value: String): Boolean = value.isNotEmpty() && value.length <= 50 &&
        value.all { it.code in 1..127 } && value.none { it in 'a'..'z' || it == ' ' } &&
        value.first().code !in whitespace && value.last().code !in whitespace
    // Python ASCII str.strip includes U+001C..U+001F as well as conventional whitespace.
    private val whitespace = setOf(9, 10, 11, 12, 13, 28, 29, 30, 31, 32)
    internal class Facts(val tenant: String, val actor: String, val farmer: String,
        val cycle: String, val stage: String, val code: String) {
        override fun toString() = "ActivityContextFacts(REDACTED)"
    }
    private fun need(ok: Boolean) { if (!ok) throw ActivityContextRejected() }
    private fun limit(ok: Boolean, kind: ActivityContextFailure) { if (!ok) throw ActivityContextRejected(kind) }
    // Streaming cap applies even when declared length is -1. Caller owns/ closes body.
    fun decode(body: ResponseBody): Facts {
        limit(body.contentLength() <= BODY, ActivityContextFailure.BODY_LIMIT)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        val input = body.byteStream()
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) throw ActivityContextRejected()
            limit(out.size().toLong() + n <= BODY, ActivityContextFailure.BODY_LIMIT)
            out.write(buffer, 0, n)
        }
        return decode(out.toByteArray())
    }
    private sealed class V {
        class Obj(val fields: Map<String, V>) : V()
        class Text(val text: String) : V()
        object Other : V()
        final override fun toString() = "ContextJson(REDACTED)"
    }
    private fun read(bytes: ByteArray): V {
        try {
            limit(bytes.size <= BODY, ActivityContextFailure.BODY_LIMIT)
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            need(!text.startsWith('\ufeff'))
            return Reader(text).document()
        } catch (e: ActivityContextRejected) { throw e }
        catch (_: Exception) { throw ActivityContextRejected() }
    }
    // Grammar-only seam: cannot issue facts/capabilities. Distinct fixed limit categories.
    internal fun inspectJson(bytes: ByteArray) { read(bytes) }
    fun decode(bytes: ByteArray): Facts {
        val m = (read(bytes) as? V.Obj)?.fields ?: throw ActivityContextRejected()
        need(m.keys == setOf("context_version", "tenant_id", "actor_id", "role", "relationship", "farmer_id",
            "crop_cycle_id", "cycle_status", "stage_instance_id", "stage_code", "stage_status"))
        fun text(k: String) = (m[k] as? V.Text)?.text ?: throw ActivityContextRejected()
        need(text("context_version") == "crop_activity_context.v1" && text("role") == "FARMER" &&
            text("relationship") == "SELF" && text("cycle_status") == "ACTIVE" && text("stage_status") == "ACTIVE")
        for (k in listOf("tenant_id", "actor_id", "farmer_id", "crop_cycle_id", "stage_instance_id")) need(canonicalId(text(k)))
        need(canonicalCode(text("stage_code")))
        return Facts(text("tenant_id"), text("actor_id"), text("farmer_id"), text("crop_cycle_id"),
            text("stage_instance_id"), text("stage_code"))
    }
    private class Reader(private val s: String) {
        private var p = 0
        private var nodes = 0
        private fun node() { limit(++nodes <= 32768, ActivityContextFailure.NODE_LIMIT) }
        private fun ws() { while (p < s.length && s[p] in " \t\r\n") p++ }
        private fun take(c: Char): Boolean = if (p < s.length && s[p] == c) { p++; true } else false
        private fun expect(c: Char) { need(take(c)) }
        fun document(): V { ws(); val v = value(1); ws(); need(p == s.length); return v }
        private fun string(): String {
            expect('"'); val out = StringBuilder(); var bytes = 0; var high: Char? = null
            fun append(c: Char) {
                if (c.isHighSurrogate()) { need(high == null); high = c; return }
                val pending = high
                val width = if (c.isLowSurrogate()) { need(pending != null); 4 }
                    else { need(pending == null); if (c.code <= 127) 1 else if (c.code <= 2047) 2 else 3 }
                limit(bytes + width <= STRING, ActivityContextFailure.STRING_LIMIT); bytes += width
                if (pending != null) { out.append(pending); high = null }; out.append(c)
            }
            while (p < s.length) {
                val c = s[p++]
                if (c == '"') { need(high == null); return out.toString() }
                need(c.code >= 32)
                if (c != '\\') append(c) else {
                    need(p < s.length)
                    when (val e = s[p++]) {
                        '"', '\\', '/' -> append(e)
                        'b' -> append('\b')
                        'f' -> append('\u000c')
                        'n' -> append('\n')
                        'r' -> append('\r')
                        't' -> append('\t')
                        'u' -> { need(p + 4 <= s.length); val h = s.substring(p, p + 4)
                            need(h.all { it in "0123456789abcdefABCDEF" }); append(h.toInt(16).toChar()); p += 4 }
                        else -> throw ActivityContextRejected()
                    }
                }
            }
            throw ActivityContextRejected()
        }
        private fun value(depth: Int): V {
            node(); limit(depth <= 32, ActivityContextFailure.DEPTH_LIMIT); ws(); need(p < s.length)
            return when (s[p]) {
                '"' -> V.Text(string())
                '{' -> { p++; ws(); val m = linkedMapOf<String, V>()
                    if (!take('}')) while (true) {
                        ws(); node(); val k = string(); need(k !in m); ws(); expect(':'); m[k] = value(depth + 1)
                        ws(); if (take('}')) break; expect(',')
                    }; V.Obj(m) }
                '[' -> { p++; ws(); if (!take(']')) while (true) {
                    value(depth + 1); ws(); if (take(']')) break; expect(',')
                }; V.Other }
                'n', 't', 'f' -> { val word = when (s[p]) { 'n' -> "null"; 't' -> "true"; else -> "false" }
                    need(s.startsWith(word, p)); p += word.length; V.Other }
                '-', in '0'..'9' -> {
                    val start = p
                    fun digit() = p < s.length && s[p] in '0'..'9'
                    fun advance() { p++; limit(p - start <= 1024, ActivityContextFailure.NUMBER_LIMIT) }
                    if (s[p] == '-') advance()
                    need(digit())
                    if (s[p] == '0') advance() else while (digit()) advance()
                    if (p < s.length && s[p] == '.') { advance(); need(digit()); while (digit()) advance() }
                    if (p < s.length && s[p] in "eE") {
                        advance(); if (p < s.length && s[p] in "+-") advance()
                        need(digit()); while (digit()) advance()
                    }; V.Other
                }
                else -> throw ActivityContextRejected()
            }
        }
    }
}
'@
$sources['app/src/main/java/com/agrios/app/data/repository/ActivityContextIssuer.kt'] = @'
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
'@
$sources['app/src/test/java/com/agrios/app/core/sync/ActivityContextIssuerTest.kt'] = @'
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
'@
$sources['app/src/ownershipRoomHost/java/com/agrios/app/core/sync/ActivityContextAdmissionRoomHostTest.kt'] = @'
package com.agrios.app.core.sync

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import com.google.gson.JsonParser
import com.agrios.app.core.database.AppDatabase
import com.agrios.app.data.local.entity.AuthStateEntity
import com.agrios.app.data.remote.api.ActivityContextReadApi
import com.agrios.app.data.repository.*
import kotlinx.coroutines.*
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class ActivityContextAdmissionRoomHostTest {
    private fun id(n: Int) = "00000000-0000-0000-0000-${n.toString().padStart(12, '0')}"
    private fun json(stage: String = id(18), actor: String = id(11)) = """{"context_version":"crop_activity_context.v1","tenant_id":"${id(10)}","actor_id":"$actor","role":"FARMER","relationship":"SELF","farmer_id":"${id(12)}","crop_cycle_id":"${id(13)}","cycle_status":"ACTIVE","stage_instance_id":"$stage","stage_code":"NURSERY_STAGE","stage_status":"ACTIVE"}"""
    private inner class Fixture(val db: AppDatabase) {
        val c = db.sessionExpiry
        var now = 100L
        var requests = 0
        var allocated = 0
        var notices = 0
        var answer: suspend () -> Response<ResponseBody> = { Response.success(json().toResponseBody()) }
        val api = object : ActivityContextReadApi {
            override suspend fun get(cycle: String, origin: QueueDispatchLease): Response<ResponseBody> { requests++; return answer() }
        }
        val issuer = ActivityContextIssuer(db.authDao(), c, api) { now }
        val store = QueuedActivityStore(db, ActivityWirePreparation().verifier())
        suspend fun login(user: String = id(11)) {
            check(c.completeAuthentication(c.beginAuthentication(), AuthStateEntity(jwt = "synthetic-context-room",
                deviceKey = null, userId = user, tenantId = id(10), role = "FARMER", mobileNumber = null, isAuthenticated = true)))
        }
        suspend fun grant() = checkNotNull(issuer.issue(id(13), id(18), id(12)).grant)
        suspend fun prepare(g: ActivityContextGrant, context: ActivityLocalContext = g.context) = ActivityLocalSave.prepare(
            c, g.origin, context, mapOf("activity_type" to "OTHER", "activity_date" to "2026-11-17", "quantity" to "1"),
            g.admission, ActivityLocalRoomPersistence(store), ActivityLocalNotification { _, _ -> notices++ },
            newId = { id(100 + ++allocated) }, clock = { 1234L })
        suspend fun retained(command: ActivityLocalSave): ActivityPair {
            val i = command.snapshot().intent; val dao = db.queuedActivityIntentDao()
            return ActivityPair(dao.capturedQueues(i.tenantId, i.userId, i.activityId, i.eventId).single(),
                dao.capturedIntents(i.tenantId, i.userId, i.activityId, i.eventId).single())
        }
    }
    private fun exercise(block: suspend (Fixture) -> Unit) = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication(); check(app.javaClass == Application::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try { val f = Fixture(db); f.login(); block(f) } finally { db.close() }
    }
    private suspend fun snapshot(db: AppDatabase): List<List<String>> = db.withTransaction {
        val sql = db.openHelper.writableDatabase
        val tables = sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        tables.map { table ->
            check(Regex("[A-Za-z_][A-Za-z_0-9]*").matches(table))
            val cols = sql.query("PRAGMA table_info(`$table`)").use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
            check(cols.all { Regex("[A-Za-z_][A-Za-z_0-9]*").matches(it) })
            val projection = cols.joinToString(",") { "typeof(`$it`),hex(CAST(`$it` AS BLOB))" }
            sql.query("SELECT $projection FROM `$table`").use { c -> buildList {
                while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { if (c.isNull(it)) "NULL" else c.getString(it) })
            }.sorted() }
        }
    }
    private fun exactTuple(p: ActivityPair) {
        val i = p.intent
        check(i.farmerId == id(12) && i.cropCycleId == id(13) && i.requestedStageId == id(18) &&
            i.requestedStageCode == "NURSERY_STAGE" && p.queue.dependencyIds == null)
        // Independent test decoder, not the production proof verifier or substring matching.
        val payload = JsonParser.parseString(p.queue.payload).asJsonObject
        for ((key, expected) in mapOf("farmer_id" to id(12), "crop_cycle_id" to id(13),
            "requested_stage_id" to id(18), "requested_stage_code" to "NURSERY_STAGE")) {
            val actual = payload.get(key)
            check(actual.isJsonPrimitive && actual.asJsonPrimitive.isString && actual.asString == expected)
        }
        val event = JsonParser.parseString(String(i.eventWireUtf8, Charsets.UTF_8)).asJsonObject
        check(event.getAsJsonArray("dependency_ids").size() == 0)
        check(event.getAsJsonObject("payload") == payload)
        val canonical = JsonParser.parseString(i.canonicalIntentText).asJsonObject
        check(canonical.getAsJsonArray("dependency_ids").size() == 0)
    }
    private fun samePair(actual: ActivityPair, expected: ActivityPair) {
        check(actual.queue == expected.queue && actual.intent.sameSnapshot(expected.intent))
    }
    private suspend fun rejects(block: suspend () -> Unit) {
        var denied = false
        try { block() } catch (e: ActivityLocalRejected) { denied = e.category == ActivityLocalRejection.CONTEXT || e.category == ActivityLocalRejection.ORIGIN }
        check(denied) { "EXPECTED_CONTEXT_ADMISSION_DENIAL" }
    }
    @Test fun admittedTuplePersistsOnlyThroughClosedLocalSave() = exercise { f ->
        val before = snapshot(f.db); val g = f.grant(); check(snapshot(f.db) == before && f.notices == 0)
        val command = f.prepare(g); check(snapshot(f.db) == before)
        val p = command.snapshot()
        check(p.intent.tenantId == id(10) && p.intent.userId == id(11))
        exactTuple(p)
        check(g.context.dependencies.isEmpty() && ActivityWirePreparation().verifier().verifies(p.queue, p.intent))
        check(command.save().state == ActivityLocalState.SAVED_LOCALLY)
        val retained = f.retained(command); exactTuple(retained)
        samePair(retained, command.snapshot()); check(f.notices == 1 && f.requests == 1 && f.allocated == 2)
    }
    @Test fun failedIssueCannotWriteBusinessRowsOrNotify() = exercise { f ->
        val before = snapshot(f.db)
        for (status in listOf(401, 403, 404, 422, 500)) {
            // Fake service does not run AuthInterceptor; protected-401 behavior is tested separately.
            f.answer = { Response.error(status, "{}".toResponseBody()) }
            check(f.issuer.issue(id(13), id(18)).grant == null)
        }
        f.answer = { Response.success(json(stage = id(77)).toResponseBody()) }
        check(f.issuer.issue(id(13), id(18)).grant == null)
        check(snapshot(f.db) == before && f.allocated == 0 && f.notices == 0)
    }
    @Test fun expiredOrDismissedCapabilityAllocatesNoIds() = exercise { f ->
        for (expired in listOf(false, true)) {
            val g = f.grant(); val before = snapshot(f.db)
            if (expired) f.now += 60001 else f.issuer.invalidate()
            rejects { f.prepare(g) }
            check(snapshot(f.db) == before && f.allocated == 0 && f.notices == 0)
        }
    }
    @Test fun epochOrAccountReplacementCannotPrepareOrPersist() = exercise { f ->
        for (user in listOf(id(11), id(99))) {
            val g = f.grant(); f.login(user); val before = snapshot(f.db)
            rejects { f.prepare(g) }; check(snapshot(f.db) == before && f.allocated == 0 && f.notices == 0)
            f.login()
        }
    }
    @Test fun concurrentPrepareConsumesOneCapabilityOnce() = exercise { f -> coroutineScope {
        val g = f.grant()
        val commands = withTimeout(30000) { (1..8).map { async {
            try { f.prepare(g) } catch (e: ActivityLocalRejected) { check(e.category == ActivityLocalRejection.CONTEXT); null }
        } }.awaitAll().filterNotNull() }
        check(commands.size == 1 && f.allocated == 2)
        check(commands.single().save().state == ActivityLocalState.SAVED_LOCALLY)
        samePair(f.retained(commands.single()), commands.single().snapshot()); check(f.notices == 1)
    } }
    @Test fun copiedTupleWorksButTamperedStageAndDependenciesDoNot() = exercise { f ->
        val g = f.grant(); val before = snapshot(f.db)
        for (c in listOf(ActivityLocalContext(g.origin, id(12), id(13), id(77), "NURSERY_STAGE", emptyList()),
            ActivityLocalContext(g.origin, id(12), id(13), id(18), "NURSERY_STAGE", listOf(id(16))))) rejects { f.prepare(g, c) }
        check(snapshot(f.db) == before && f.allocated == 0)
        val command = f.prepare(g, g.context.snapshot()); check(command.save().state == ActivityLocalState.SAVED_LOCALLY)
        samePair(f.retained(command), command.snapshot())
    }
    @Test fun freshnessLimitsConsumptionNotLaterPersistence() = exercise { f ->
        val command = f.prepare(f.grant()); f.now += 120000; f.issuer.invalidate()
        check(command.save().state == ActivityLocalState.SAVED_LOCALLY && f.requests == 1 && f.allocated == 2)
        samePair(f.retained(command), command.snapshot())
    }
    @Test fun repeatedCommandSaveDoesNotReadAgainOrReplaceIdentity() = exercise { f ->
        val command = f.prepare(f.grant()); val frozen = command.snapshot()
        val first = command.save(); check(first.state == ActivityLocalState.SAVED_LOCALLY)
        val before = snapshot(f.db); val second = command.save()
        check(first.receipt === second.receipt && f.requests == 1 && f.allocated == 2 && f.notices == 1)
        check(snapshot(f.db) == before); samePair(f.retained(command), frozen)
    }
    @Test fun readRevocationDoesNotPretendToBeOfflineCommitAuthority() = exercise { f ->
        val command = f.prepare(f.grant())
        f.answer = { Response.error(404, "{}".toResponseBody()) }
        check(f.issuer.issue(id(13), id(18)).grant == null)
        // Already-prepared command remains the same immutable operation, not a server permission.
        check(command.save().state == ActivityLocalState.SAVED_LOCALLY && f.allocated == 2)
        samePair(f.retained(command), command.snapshot())
    }
    @Test fun accountFirstAndResultFirstBothDenyStaleConsumption() = exercise { f -> coroutineScope {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.answer = { entered.complete(Unit); release.await(); Response.success(json().toResponseBody()) }
        val waiting = async { f.issuer.issue(id(13), id(18)) }
        try {
            withTimeout(30000) { entered.await() }; f.login(id(99)); val before = snapshot(f.db)
            release.complete(Unit); check(withTimeout(30000) { waiting.await() }.grant == null)
            check(snapshot(f.db) == before && f.allocated == 0)
        } finally { release.complete(Unit); waiting.cancelAndJoin() }
        f.login(); f.answer = { Response.success(json().toResponseBody()) }
        val g = f.grant(); f.login(id(99)); val before = snapshot(f.db)
        rejects { f.prepare(g) }; check(snapshot(f.db) == before && f.allocated == 0)
    } }
}
'@
$append = @'

## Backend prerequisite complete and source-only issuer checkpoint

This section supersedes historical pending-contract and preferred-cycle-detail wording.
Backend authority is f2554b6378624a6a7cf7ad7626e72f6d582d213f on
codex/backend-reviewed-recovery-20261114. The supplied WSL handoff reports independent
acceptance of HTTP-contract and disposable PostgreSQL evidence and verified push.
Backend merge, deployment and live interoperability remain unestablished here.

The sole declared read is GET crop-cycles/{cycle_id}/activity-context. Its successful
v1 response has exactly eleven mandatory non-null string members: context_version,
tenant_id, actor_id, role, relationship, farmer_id, crop_cycle_id, cycle_status,
stage_instance_id, stage_code, stage_status. Require crop_activity_context.v1,
FARMER, SELF, ACTIVE cycle and ACTIVE stage; all five identities are canonical UUIDs.
The backend independently establishes direct self ownership and exactly one ACTIVE
candidate before additional lifecycle filtering. Android never reconstructs that
projection from general cycle detail, caches or assignment visibility.

The issuer checks original lease owner, selected cycle and actual stage-instance UUID,
optional expected farmer, canonical ASCII instance code and empty dependencies.
Every non-200 (including 304) and malformed success denies issuance. Existing protected
401 invalidation/departure behavior remains unchanged; stale 401 cannot adopt or clear
a replacement session. No issuer-created business rows, cache authority or scheduling.

New code is UNWIRED. The dedicated Retrofit declaration has a required lease tag.
The only supplied client factory REQUIRES a terminal fake responder; it never calls
proceed and cannot create a socket. It retains the existing AuthInterceptor and origin,
disables redirects and connection retries and bounds calls at 15 seconds. No production
factory, composition, worker, UI action or automatic request is installed.

Per-form request generation invalidates prior grants on every issue, including invalid
selectors, and on explicit dismissal. Publication and single-use consumption take the
session guard before the issuer monitor; no locks span HTTP/parsing or full local-save
preparation. Consumption compares the frozen tuple after context.snapshot copying.
The 60000ms monotonic window is inclusive, starts before the request and applies only
at issuance/consumption, not later persistence. Backward elapsed time/overflow rejects.
No identity allocation, persistent capability, permission token or implicit retry.

### Source-review corrections before any execution

Fake Retrofit construction now has a private constructor and accepts the DAO,
coordinator and terminal responder together. No overload accepts an arbitrary client.
The outer response interceptor receives the result after unchanged protected-401
handling, discards every non-200 body without reading it and supplies an empty body
before Retrofit's unsuccessful-response buffering. Success streaming limits remain
unchanged. Declared oversized and unknown-length error streams are tested through
the actual fake HTTP/Retrofit boundary with zero-read and closed-source witnesses.

An authentication-storage read failure must deny issuance without transport fallback,
capability publication or issuer-created writes. The successful Room regression
independently checks exact persisted intent columns, JSON payload, frozen wire and
empty dependencies rather than substring presence or proof-verifier agreement alone.
There are now 22 issuer/parser and 10 Room methods authored; none executed here.
The independent response reader caps body bytes at 1048576 for declared and unknown
length streams, depth at 32, nodes at 32768 (values AND member names), decoded strings
at 262144 UTF-8 bytes and number tokens at 1024 characters. Strict UTF-8/scalars,
no BOM, duplicate decoded keys or trailing document. Limits are checked before appending
complete decoded scalars. Because schema-valid fields cannot reach the structural or
string ceilings, isolated reader tests require distinct fixed rejection categories.
Body-cap tests use an otherwise-valid response padded with JSON whitespace.

Seven-file review scope remains the five new Kotlin sources, this design and retained
source generator. Closed local-save, Room schema/storage, wire, dispatch, coordinator,
interceptor and generic workers remain unchanged. Source methods are authored evidence
only; no compilation, test execution, generated mapping or runtime result is claimed.
The Room fixture is in-memory and uses plain android.app.Application. Fake service
responses do not independently establish backend authorization or live interoperability.

Next gate: independent read-only WSL source review, then separately approved exact-class
host execution if accepted. Do not run the generator twice or include build/evidence
outputs in commit scope. Keep original design pin in this historical generator even
after future evidence closeout updates this document.

Production issuer installation, networking, scheduling, activity UI submission,
automatic retransmission and stage-transition rollout remain blocked.
PRODUCTION_RECOVERY_LIVE_NOT_APPROVED remains closed.
'@
foreach ($p in $sources.Keys) {
    if (Test-Path -LiteralPath $p) { throw 'TARGET_EXISTS_DO_NOT_RERUN' }
}
$utf8 = New-Object System.Text.UTF8Encoding($false, $true)
$original = $utf8.GetString([IO.File]::ReadAllBytes((Join-Path $root $doc)))
$backup = Join-Path $root ('app\build\context-source-backup-' + [guid]::NewGuid())
[IO.Directory]::CreateDirectory($backup) | Out-Null
[IO.File]::Copy((Join-Path $root $doc), (Join-Path $backup 'android-activity-context-admission-design.md'), $false)
# Validate every source body before the first write. No execution or Git mutation.
foreach ($p in $sources.Keys) {
    $text = $sources[$p].Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n"
    if ($text.Contains("`r") -or $text -match '(?m)[ \t]+$') { throw 'SOURCE_FORMAT_INVALID' }
    $null = $utf8.GetBytes($text)
}
foreach ($p in $sources.Keys) {
    $absolute = Join-Path $root $p
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($absolute)) | Out-Null
    $bytes = $utf8.GetBytes(($sources[$p].Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n"))
    # CreateNew prevents accidental replacement if a target appeared after preflight.
    $stream = [IO.File]::Open($absolute, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
    try { $stream.Write($bytes, 0, $bytes.Length) } finally { $stream.Dispose() }
}
if ((Get-FileHash -LiteralPath $doc -Algorithm SHA256).Hash -cne $pins[$doc]) { throw 'DOCUMENT_CHANGED_DURING_AUTHORING' }
[IO.File]::WriteAllText((Join-Path $root $doc), $original.Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n" + $append.Replace("`r`n", "`n").TrimEnd("`r", "`n") + "`n", $utf8)
foreach ($p in $pins.Keys) {
    if ($p -cne $doc -and (Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash -cne $pins[$p]) { throw 'CLOSED_INPUT_CHANGED' }
}
foreach ($p in @($sources.Keys) + @($doc, 'tools/prepare-reviewed-activity-context-source.ps1')) {
    "$p sha256=$((Get-FileHash -LiteralPath $p -Algorithm SHA256).Hash)"
}
'ACTIVITY_CONTEXT_SOURCE_WRITTEN_REQUIRES_INDEPENDENT_REVIEW'
"backup_directory=$backup"
'review_scope=7 source_targets=5 builds=0 tests=0 database_opens=0 git_mutations=0'
'Do not rerun this generator. Preserve partial results on failure; stop for review.'
