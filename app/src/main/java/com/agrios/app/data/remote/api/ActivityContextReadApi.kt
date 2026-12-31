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
