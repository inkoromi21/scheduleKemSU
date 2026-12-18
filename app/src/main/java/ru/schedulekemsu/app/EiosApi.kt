package ru.schedulekemsu.app

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.headers
import io.ktor.client.request.prepareGet
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.Protocol
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ProtocolException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

internal data class EiosReply(val status: Int, val body: JsonObject?, val retryAfter: String? = null)

internal class EiosApi(
    androidVersion: String,
    version: String,
    private val baseUrl: HttpUrl,
    private val client: HttpClient = clientBuilder(),
    private val photoLog: (String) -> Unit = { ProfileDiagnostics.log("photo_download", it) },
    private val isOffline: () -> Boolean = { false }
) {
    // This is the legacy protocol header used by the reference build.
    private val userAgent = "Android $androidVersion / Dart 3.10.8 / Build version $version / kemsuMobile"
    private val lifecycleLock = Any()
    private var closed = false
    private val closeCompleted = CompletableDeferred<Unit>()
    private val transports = mutableSetOf<SessionTransport>()
    private val activePhotos = mutableSetOf<Job>()

    inner class SessionTransport(saved: List<String> = emptyList()) {
        private val cookies = EiosCookies(baseUrl, saved)
        private val requests = mutableSetOf<Job>()
        private var transportClosed = false
        private val idle = CompletableDeferred<Unit>()

        init {
            synchronized(lifecycleLock) {
                check(!closed) { "EiosApi is closed" }
                transports += this
            }
        }

        fun snapshotCookies() = cookies.snapshot()

        internal fun invalidate() {
            val activeRequests = synchronized(lifecycleLock) {
                if (transportClosed) return
                transportClosed = true
                requests.toList()
            }
            if (activeRequests.isEmpty()) release() else activeRequests.forEach { it.cancel() }
        }

        // Keep invalidated transports visible to close() until the last request finishes.
        private fun release() {
            synchronized(lifecycleLock) { transports.remove(this) }
            idle.complete(Unit)
        }

        internal suspend fun closeAndJoin() {
            invalidate()
            idle.await()
        }

        private suspend fun <T> withRequest(block: suspend () -> T): T = coroutineScope {
            // Cancellation belongs to this request, never to the caller's entire job.
            val job = checkNotNull(coroutineContext[Job])
            synchronized(lifecycleLock) {
                if (transportClosed || closed) throw CancellationException("Session transport is closed")
                requests += job
            }
            job.invokeOnCompletion {
                val drained = synchronized(lifecycleLock) {
                    requests -= job
                    transportClosed && requests.isEmpty()
                }
                if (drained) release()
            }
            ensureActive()
            block()
        }

        suspend fun send(
            path: String,
            query: Map<String, Int> = emptyMap(),
            body: JsonObject? = null,
            token: String? = null
        ): EiosReply = try {
            withRequest { this@EiosApi.send(cookies, path, query, body, token) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: EiosConnectionSecurityFailure) {
            throw error
        } catch (error: EiosTransientFailure) {
            throw error
        } catch (error: EiosInvalidResponse) {
            throw error
        } catch (error: SerializationException) {
            throw EiosInvalidResponse().also { it.initCause(error) }
        } catch (error: Exception) {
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
    suspend fun photo(url: String, token: String, sameOriginOnly: Boolean): ByteArray = withContext(Dispatchers.IO) {
        val job = coroutineContext.job
        synchronized(lifecycleLock) {
            if (closed) throw CancellationException("EiosApi is closed")
            activePhotos += job
        }
        job.invokeOnCompletion { synchronized(lifecycleLock) { activePhotos -= job } }

        photoLog("start")
        val target = baseUrl.resolve(url) ?: run {
            photoLog("invalid_address")
            throw IOException()
        }
        val allowed = target.isHttps && if (sameOriginOnly) target.hasSameOrigin(baseUrl)
            else target.host in setOf("api.kemsu.ru", "api-next.kemsu.ru")
        if (!allowed) photoLog("address_rejected")
        require(allowed)
        val address = target.newBuilder().removeAllQueryParameters("accessToken").build()
        try {
            // The block overload streams the response and cancels unread content on exit.
            client.prepareGet(address.toString()) {
                headers {
                    append("x-access-token", token)
                    append(HttpHeaders.UserAgent, userAgent)
                }
            }.execute { response ->
                photoLog("http=${response.status.value}")
                if (!response.status.isSuccess()) throw IOException()
                val mime = try {
                    response.contentType()
                } catch (_: BadContentTypeFormatException) {
                    null
                }
                if (mime?.match(ContentType.Image.Any) != true) {
                    photoLog("non_image_content_type")
                    throw IOException()
                }
                if ((response.contentLength() ?: 0) > MAX_PHOTO_BYTES) photoTooLarge()
                val input = response.body<ByteReadChannel?>() ?: run {
                    photoLog("missing_body")
                    throw IOException()
                }
                try {
                    readPhoto(input)
                } finally {
                    input.cancel()
                }
            }
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            photoLog("error=${ProfileDiagnostics.failure(error)}")
            ProfileDiagnostics.logTlsFailure("photo_download", error)
            throw error
        }
    }

    private suspend fun readPhoto(input: ByteReadChannel): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val remaining = MAX_PHOTO_BYTES - output.size()
            val count = input.readAvailable(buffer, 0, minOf(buffer.size, remaining + 1))
            if (count < 0) break
            if (count > remaining) photoTooLarge()
            output.write(buffer, 0, count)
        }
        input.closedCause?.let { throw it }
        photoLog(if (output.size() == 0) "empty_body" else "bytes_received")
        return output.toByteArray()
    }

    private fun photoTooLarge(): Nothing {
        photoLog("size_limit")
        throw IOException()
    }

    private suspend fun send(
        cookies: EiosCookies,
        path: String,
        query: Map<String, Int>,
        body: JsonObject?,
        token: String?
    ): EiosReply {
        val url = checkNotNull(baseUrl.resolve(path)).newBuilder().apply {
            query.forEach { (name, value) -> addQueryParameter(name, value.toString()) }
        }.build()
        if (token != null && (!url.isHttps || !url.hasSameOrigin(baseUrl))) {
            throw EiosConnectionSecurityFailure(IOException())
        }
        val diagnostic = ProfileDiagnostics.request(path)
        var method = if (body == null) HttpMethod.Get else HttpMethod.Post
        var requestUrl = url
        var requestBody = body?.toString()

        repeat(MAX_REDIRECTS + 1) { redirects ->
            val response = execute(cookies, requestUrl, method, requestBody, token, diagnostic)
            if (response.location == null ||
                response.reply.status !in if (method == HttpMethod.Post) POST_REDIRECTS else GET_REDIRECTS
            ) {
                return response.reply
            }

            val nextUrl = requestUrl.resolve(response.location) ?: run {
                diagnostic?.let { ProfileDiagnostics.log(it.label, "invalid_redirect") }
                throw EiosConnectionSecurityFailure(IOException(), "ЭИОС перенаправила запрос на небезопасный адрес.")
            }
            if (redirects == MAX_REDIRECTS || !nextUrl.isHttps ||
                (token != null && !nextUrl.hasSameOrigin(url))
            ) {
                diagnostic?.let { ProfileDiagnostics.log(it.label, "redirect_rejected") }
                throw EiosConnectionSecurityFailure(IOException(), "ЭИОС перенаправила запрос на небезопасный адрес.")
            }
            requestUrl = nextUrl
            method = HttpMethod.Get
            requestBody = null
        }
        error("Unreachable")
    }

    private suspend fun execute(
        cookies: EiosCookies,
        url: HttpUrl,
        method: HttpMethod,
        body: String?,
        token: String?,
        diagnostic: ProfileRequest?
    ): Received {
        val cookieHeader = cookies.loadForRequest(url).takeIf { it.isNotEmpty() }
            ?.joinToString("; ") { it.toString().substringBefore(';') }
        var receivedHeaders = false
        try {
            return client.prepareRequest(url.toString()) {
                this.method = method
                headers {
                    append(HttpHeaders.UserAgent, userAgent)
                    token?.let { append("x-access-token", it) }
                    cookieHeader?.let { append(HttpHeaders.Cookie, it) }
                }
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            }.execute { response ->
                receivedHeaders = true
                cookies.saveFromResponse(url, response.headers.getAll(HttpHeaders.SetCookie).orEmpty())
                val json = response.readJson(diagnostic)
                Received(
                    EiosReply(response.status.value, json, response.headers[HttpHeaders.RetryAfter]),
                    response.headers[HttpHeaders.Location]
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SerializationException) {
            diagnostic?.let { ProfileDiagnostics.log(it.label, "invalid_json") }
            throw EiosInvalidResponse().also { it.initCause(error) }
        } catch (error: Exception) {
            diagnostic?.let {
                val event = if (receivedHeaders && error is IOException) "body_read_error"
                    else "request_error=${ProfileDiagnostics.failure(error)}"
                ProfileDiagnostics.log(it.label, event)
                if (error is IOException) ProfileDiagnostics.logTlsFailure(it.label, error)
            }
            throw error
        }
    }

    private suspend fun HttpResponse.readJson(diagnostic: ProfileRequest?): JsonObject? {
        val type = try {
            contentType()
        } catch (_: BadContentTypeFormatException) {
            null
        }
        val isJson = type != null && (
            type.match(ContentType.Application.Json) || type.match(TEXT_JSON) ||
                type.contentSubtype.endsWith("+json", ignoreCase = true)
            )
        diagnostic?.let { ProfileDiagnostics.log(it.label, "http=${status.value} json_content_type=$isJson") }
        // Preserve the status and headers without buffering an unrelated error page.
        if (!isJson) return null
        val raw = bodyAsText().removePrefix("\uFEFF")
        if (raw.isEmpty()) {
            diagnostic?.let { ProfileDiagnostics.log(it.label, "empty_json_body") }
            return null
        }
        return when (val parsed = Json.parseToJsonElement(raw)) {
            is JsonObject -> parsed
            is JsonArray -> JsonObject(mapOf("result" to parsed))
            else -> {
                diagnostic?.let { ProfileDiagnostics.log(it.label, "invalid_json_root") }
                null
            }
        }
    }

    private data class Received(val reply: EiosReply, val location: String?)

    suspend fun close() = withContext(NonCancellable) {
        val (remaining, photos) = synchronized(lifecycleLock) {
            if (closed) null else {
                closed = true
                transports.toList() to activePhotos.toList()
            }
        } ?: return@withContext closeCompleted.await()

        try {
            // Cancel all requests before waiting for any one of them.
            photos.forEach { it.cancel() }
            remaining.forEach { it.invalidate() }
            remaining.forEach { it.closeAndJoin() }
            photos.joinAll()
            client.close()
            client.coroutineContext[Job]?.join()
            closeCompleted.complete(Unit)
            Unit
        } catch (error: Throwable) {
            closeCompleted.completeExceptionally(error)
            throw error
        }
    }

    companion object {
        private val TEXT_JSON = ContentType("text", "json")
        private const val MAX_PHOTO_BYTES = 5_000_000
        private const val MAX_REDIRECTS = 5
        private val GET_REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val POST_REDIRECTS = setOf(303)

        fun clientBuilder(): HttpClient = HttpClient(OkHttp) {
            configureEiosHttp()
            engine {
                config {
                    protocols(listOf(Protocol.HTTP_1_1))
                    connectTimeout(15, TimeUnit.SECONDS)
                    readTimeout(20, TimeUnit.SECONDS)
                    writeTimeout(0, TimeUnit.SECONDS)
                    retryOnConnectionFailure(false)
                    followRedirects(false)
                    followSslRedirects(false)
                }
            }
        }
    }
}

// Only send() may follow redirects, after checking the next origin and method.
internal fun HttpClientConfig<*>.configureEiosHttp() {
    expectSuccess = false
    followRedirects = false
}

private fun HttpUrl.hasSameOrigin(other: HttpUrl) =
    scheme == other.scheme && host == other.host && port == other.port

private class EiosCookies(private val origin: HttpUrl, saved: List<String>) {
    private val cookies = linkedMapOf<Triple<String, String, String>, Cookie>()

    init {
        update(saved.mapNotNull { Cookie.parse(origin, it) })
    }

    @Synchronized
    fun saveFromResponse(url: HttpUrl, setCookies: List<String>) {
        if (url.hasSameOrigin(origin)) {
            update(setCookies.mapNotNull { Cookie.parse(url, it) })
        }
    }

    @Synchronized
    fun loadForRequest(url: HttpUrl): List<Cookie> {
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
