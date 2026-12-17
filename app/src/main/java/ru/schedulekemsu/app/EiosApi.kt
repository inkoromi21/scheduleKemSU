package ru.schedulekemsu.app

import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import java.net.ProtocolException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class EiosReply(val status: Int, val body: JsonObject?, val retryAfter: String? = null)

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
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: EiosTransientFailure) {
            throw error
        } catch (error: EiosInvalidResponse) {
            throw error
        } catch (error: SerializationException) {
            throw EiosInvalidResponse().also { it.initCause(error) }
        } catch (error: IOException) {
            if (generateSequence(error as Throwable?) { it.cause }.any { it is EiosInvalidResponse }) {
                throw EiosInvalidResponse().also { it.initCause(error) }
            }
            if (generateSequence(error as Throwable?) { it.cause }.any {
                    it is SSLException || it is CertificateException || it is ProtocolException ||
                        it is javax.net.ssl.SSLHandshakeException || it is javax.net.ssl.SSLPeerUnverifiedException
                }
            ) throw EiosConnectionSecurityFailure(error)
            if (isOffline()) throw EiosAuthFailure(EiosAuthProblem.OFFLINE)
            throw EiosTransientFailure().also { it.initCause(error) }
        }
    }

    // Only university HTTPS origins may receive the access token. Never follow image redirects.
    suspend fun photo(url: String, token: String, sameOriginOnly: Boolean): ByteArray = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        ProfileDiagnostics.log("photo_download", "start")
        val target = baseUrl.resolve(url) ?: run {
            ProfileDiagnostics.log("photo_download", "invalid_address")
            throw IOException()
        }
        val allowed = target.isHttps && if (sameOriginOnly) target.hasSameOrigin(baseUrl)
            else target.host in setOf("api.kemsu.ru", "api-next.kemsu.ru")
        if (!allowed) ProfileDiagnostics.log("photo_download", "address_rejected")
        require(allowed)
        val request = Request.Builder().url(target.newBuilder().removeAllQueryParameters("accessToken").build())
            .header("x-access-token", token).header("User-Agent", userAgent).build()
        val call = client.newCall(request)
        val cancellation = currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { response ->
                ProfileDiagnostics.log("photo_download", "http=${response.code}")
                if (!response.isSuccessful) throw IOException()
                val body = response.body ?: run {
                    ProfileDiagnostics.log("photo_download", "missing_body")
                    throw IOException()
                }
                if (body.contentType()?.type != "image") {
                    ProfileDiagnostics.log("photo_download", "non_image_content_type")
                    throw IOException()
                }
                if (body.contentLength() > 5_000_000) {
                    ProfileDiagnostics.log("photo_download", "size_limit")
                    throw IOException()
                }
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                body.byteStream().use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > 5_000_000) {
                            ProfileDiagnostics.log("photo_download", "size_limit")
                            throw IOException()
                        }
                        output.write(buffer, 0, count)
                    }
                }
                ProfileDiagnostics.log("photo_download", if (output.size() == 0) "empty_body" else "bytes_received")
                output.toByteArray()
            }
        } catch (error: IOException) {
            ProfileDiagnostics.log("photo_download", "error=${ProfileDiagnostics.failure(error)}")
            ProfileDiagnostics.logTlsFailure("photo_download", error)
            throw error
        } finally { cancellation?.dispose() }
    }

    private suspend fun send(
        http: OkHttpClient,
        path: String,
        query: Map<String, Int>,
        body: JsonObject?,
        token: String?
    ): EiosReply {
        val url = checkNotNull(baseUrl.resolve(path)).newBuilder().apply {
            query.forEach { (name, value) -> addQueryParameter(name, value.toString()) }
        }.build()
        var request = Request.Builder().url(url).header("User-Agent", userAgent).apply {
            token?.let { header("x-access-token", it) }
            body?.let { post(it.toString().encodeToByteArray().toRequestBody(JSON)) }
        }.build()
        val diagnostic = ProfileDiagnostics.request(path)

        repeat(MAX_REDIRECTS + 1) { redirects ->
            val response = execute(http, request, diagnostic)
            if (response.location == null ||
                response.reply.status !in if (request.method == "POST") POST_REDIRECTS else GET_REDIRECTS
            ) {
                return response.reply
            }

            val nextUrl = request.url.resolve(response.location) ?: run {
                diagnostic?.let { ProfileDiagnostics.log(it.label, "invalid_redirect") }
                throw EiosConnectionSecurityFailure(IOException(), "ЭИОС перенаправила запрос на небезопасный адрес.")
            }
            if (redirects == MAX_REDIRECTS || !nextUrl.isHttps ||
                (token != null && !nextUrl.hasSameOrigin(url))
            ) {
                diagnostic?.let { ProfileDiagnostics.log(it.label, "redirect_rejected") }
                throw EiosConnectionSecurityFailure(IOException(), "ЭИОС перенаправила запрос на небезопасный адрес.")
            }
            request = request.newBuilder().url(nextUrl).get().build()
        }
        error("Unreachable")
    }

    private suspend fun execute(
        client: OkHttpClient, request: Request, diagnostic: ProfileRequest?
    ): Received = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                diagnostic?.let {
                    ProfileDiagnostics.log(it.label, "request_error=${ProfileDiagnostics.failure(e)}")
                    ProfileDiagnostics.logTlsFailure(it.label, e)
                }
                continuation.resumeWithException(e)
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
                        diagnostic?.let { request ->
                            ProfileDiagnostics.log(request.label, "http=${it.code} json_content_type=$isJson")
                        }
                        val json = if (isJson) {
                            val raw = body?.string().orEmpty()
                            if (raw.isEmpty()) {
                                diagnostic?.let { ProfileDiagnostics.log(it.label, "empty_json_body") }
                                null
                            } else when (val parsed = Json.parseToJsonElement(raw)) {
                                is JsonObject -> parsed
                                is JsonArray -> JsonObject(mapOf("result" to parsed))
                                else -> {
                                    diagnostic?.let { ProfileDiagnostics.log(it.label, "invalid_json_root") }
                                    null
                                }
                            }
                        } else null
                        Received(EiosReply(it.code, json, it.header("Retry-After")), it.header("Location"))
                    }
                    continuation.resume(received)
                } catch (error: IOException) {
                    diagnostic?.let { ProfileDiagnostics.log(it.label, "body_read_error") }
                    continuation.resumeWithException(error)
                } catch (error: SerializationException) {
                    diagnostic?.let { ProfileDiagnostics.log(it.label, "invalid_json") }
                    continuation.resumeWithException(EiosInvalidResponse().also { it.initCause(error) })
                }
            }
        })
    }

    private data class Received(val reply: EiosReply, val location: String?)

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
