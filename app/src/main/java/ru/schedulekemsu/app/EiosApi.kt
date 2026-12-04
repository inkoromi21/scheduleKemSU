package ru.schedulekemsu.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class EiosReply(val status: Int, val body: JsonObject?)

internal class EiosApi(
    androidVersion: String,
    version: String,
    private val baseUrl: HttpUrl,
    private val client: OkHttpClient = clientBuilder().build(),
    private val isOffline: () -> Boolean = { false }
) {
    // This is the legacy protocol header used by the reference build.
    private val userAgent = "Android $androidVersion / Dart 3.10.8 / Build version $version / kemsuMobile"
    inner class SessionTransport(saved: List<String> = emptyList()) {
        private val cookies = EiosCookies(baseUrl, saved)
        private val http = client.newBuilder().cookieJar(cookies).build()

        fun snapshotCookies() = cookies.snapshot()

        suspend fun send(
            path: String,
            query: Map<String, Int> = emptyMap(),
            body: JsonObject? = null,
            token: String? = null
        ): EiosReply = try {
            this@EiosApi.send(http, path, query, body, token)
        } catch (_: IOException) {
            if (isOffline()) throw EiosAuthFailure(EiosAuthProblem.OFFLINE)
            throw EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE)
        }
    }

    private suspend fun send(
        http: OkHttpClient,
        path: String,
        query: Map<String, Int>,
        body: JsonObject?,
        token: String?
    ): EiosReply {
        val wifi = currentCoroutineContext()[UniversityWifi]
        val routed = wifi?.bind(http) ?: http
        val url = checkNotNull(baseUrl.resolve(path)).newBuilder().apply {
            query.forEach { (name, value) -> addQueryParameter(name, value.toString()) }
        }.build()
        var request = Request.Builder().url(url).header("User-Agent", userAgent).apply {
            token?.let { header("x-access-token", it) }
            body?.let { post(it.toString().encodeToByteArray().toRequestBody(JSON)) }
        }.build()

        repeat(MAX_REDIRECTS + 1) { redirects ->
            wifi?.beforeRequest()
            val response = execute(routed, request)
            if (wifi != null && response.reply.status == 429) {
                throw SyncRateLimited(response.retryAfterMillis ?: 60_000L)
            }
            if (response.location == null ||
                response.reply.status !in if (request.method == "POST") POST_REDIRECTS else GET_REDIRECTS
            ) {
                return response.reply
            }

            val nextUrl = request.url.resolve(response.location) ?: throw IOException()
            if (redirects == MAX_REDIRECTS || !nextUrl.isHttps ||
                (token != null && !nextUrl.hasSameOrigin(url))
            ) throw IOException()
            request = request.newBuilder().url(nextUrl).get().build()
        }
        error("Unreachable")
    }

    private suspend fun execute(client: OkHttpClient, request: Request): Received = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(IOException())
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val received = response.use {
                        val body = it.body
                        val type = body?.contentType()
                        val isJson = type != null && (
                            (type.type == "application" && type.subtype == "json") ||
                                (type.type == "text" && type.subtype == "json") ||
                                type.subtype.endsWith("+json")
                            )
                        val json = if (isJson) {
                            val raw = body?.string().orEmpty()
                            if (raw.isEmpty()) null else Json.parseToJsonElement(raw) as? JsonObject
                        } else null
                        val retryAfter = it.header("Retry-After")?.toLongOrNull()
                            ?.coerceIn(1L, 86_400L)?.times(1_000L)
                        Received(EiosReply(it.code, json), it.header("Location"), retryAfter)
                    }
                    continuation.resume(received)
                } catch (_: IOException) {
                    continuation.resumeWithException(IOException())
                } catch (_: SerializationException) {
                    continuation.resumeWithException(IOException())
                }
            }
        })
    }

    private data class Received(val reply: EiosReply, val location: String?, val retryAfterMillis: Long?)

    companion object {
        private val JSON = "application/json".toMediaType()
        private const val MAX_REDIRECTS = 5
        private val GET_REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val POST_REDIRECTS = setOf(303)

        fun clientBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
    }
}

private fun HttpUrl.hasSameOrigin(other: HttpUrl) =
    scheme == other.scheme && host == other.host && port == other.port

private class EiosCookies(private val origin: HttpUrl, saved: List<String>) : CookieJar {
    private val cookies = linkedMapOf<Triple<String, String, String>, Cookie>()

    init {
        update(saved.mapNotNull { Cookie.parse(origin, it) })
    }

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (url.hasSameOrigin(origin)) update(cookies)
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        if (!url.hasSameOrigin(origin)) return emptyList()
        removeExpired()
        return cookies.values.filter { it.matches(url) }.sortedByDescending { it.path.length }
    }

    @Synchronized
    fun snapshot(): List<String> {
        removeExpired()
        return cookies.values.map(Cookie::toString)
    }

    private fun update(received: List<Cookie>) {
        for (cookie in received) {
            cookies[Triple(cookie.name, cookie.domain, cookie.path)] = cookie
        }
        removeExpired()
    }

    private fun removeExpired() {
        val now = System.currentTimeMillis()
        cookies.values.removeAll { it.expiresAt <= now }
    }
}
