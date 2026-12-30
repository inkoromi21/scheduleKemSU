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
import io.ktor.http.HeadersBuilder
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
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ProtocolException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class EiosReply(val http: NetworkHttpInfo, val body: JsonObject?) {
    val status get() = http.status
    val retryAfter get() = http.retryAfter
}

private fun HttpResponse.httpInfo() = NetworkHttpInfo(
    status.value, headers[HttpHeaders.RetryAfter], headers[HttpHeaders.Date]
)

internal class EiosApi(
    androidVersion: String,
    version: String,
    private val baseUrl: HttpUrl,
    client: HttpClient? = null,
    photoLog: (String) -> Unit = { ProfileDiagnostics.log("photo_download", it) },
    private val coordinator: NetworkCoordinator = NetworkCoordinator(),
    systemUserAgent: (() -> String?)? = null,
    val browser: Boolean = false,
    private val diagnosticLog: (String, String) -> Unit = ::androidEiosLog,
  private val diagnosticSafariReference: Boolean = false,
  acceptLanguage: () -> ResolvedAcceptLanguage = { EiosAcceptLanguage.resolve() },
    private val isOffline: () -> Boolean = { false }
) {
  constructor(
    androidVersion: String,
    version: String,
    baseUrl: String,
    client: HttpClient? = null,
    photoLog: (String) -> Unit = { ProfileDiagnostics.log("photo_download", it) },
    coordinator: NetworkCoordinator = NetworkCoordinator(),
    systemUserAgent: (() -> String?)? = null,
    browser: Boolean = false,
    diagnosticLog: (String, String) -> Unit = ::androidEiosLog,
    diagnosticSafariReference: Boolean = false,
    acceptLanguage: () -> ResolvedAcceptLanguage = { EiosAcceptLanguage.resolve() },
    isOffline: () -> Boolean = { false },
  ) : this(
    androidVersion = androidVersion,
    version = version,
    baseUrl = baseUrl.toHttpUrl(),
    client = client,
    photoLog = photoLog,
    coordinator = coordinator,
    systemUserAgent = systemUserAgent,
    browser = browser,
    diagnosticLog = diagnosticLog,
    diagnosticSafariReference = diagnosticSafariReference,
    acceptLanguage = acceptLanguage,
    isOffline = isOffline,
  )
    private val photoLogger = photoLog
    private fun photoLog(event: String) = safelyLogEios { photoLogger(event) }

    fun paused() = coordinator.paused()

  private val identity = EiosClientIdentity(
    androidVersion = androidVersion,
    appVersion = version,
    systemUserAgent = systemUserAgent,
    acceptLanguageProvider = acceptLanguage,
  )
    private val client = client ?: clientBuilder(identity)
    private val lifecycleLock = Any()
    private var closed = false
    private val closeCompleted = CompletableDeferred<Unit>()
    private val transports = mutableSetOf<SessionTransport>()
    private val activePhotos = mutableSetOf<Job>()

    // Checked under lifecycleLock both at registration and after admission to the network.
    private class TransportLifetime : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<TransportLifetime>
        var closed = false
        @Volatile var denied: NetworkHttpInfo? = null
      set(value) {
        field = value
        if (BuildConfig.DEBUG && value != null) {
          safelyLogEios { androidEiosLog("KemsuCheck", "TRANSPORT denied") }
        }
      }
    }

    inner class SessionTransport(saved: List<String> = emptyList()) {
        private val cookies = EiosCookies(baseUrl, saved)
        private val requests = mutableSetOf<Job>()
        private val lifetime = TransportLifetime()
        private val idle = CompletableDeferred<Unit>()

        init {
            synchronized(lifecycleLock) {
                check(!closed) { "EiosApi is closed" }
                transports += this
            }
        }

        val denial get() = lifetime.denied
        val missingBrowserAccess get() = browser && cookie(OWN_SCHEDULE, "accessToken") == null
        fun cookie(path: String, name: String) = cookies.loadForRequest(checkNotNull(baseUrl.resolve(path)))
            .firstOrNull { it.name == name }?.value?.takeIf { it.isNotBlank() }

        fun snapshotCookies() = cookies.snapshot()

        internal fun invalidate() {
            val activeRequests = synchronized(lifecycleLock) {
                if (lifetime.closed) return
                lifetime.closed = true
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

        private suspend fun <T> withRequest(block: suspend () -> T): T = withContext(lifetime) {
            // Cancellation belongs to this request, never to the caller's entire job.
            val job = checkNotNull(coroutineContext[Job])
            synchronized(lifecycleLock) {
                if (lifetime.closed || closed) throw CancellationException("Session transport is closed")
                requests += job
            }
            job.invokeOnCompletion {
                val drained = synchronized(lifecycleLock) {
                    requests -= job
                    lifetime.closed && requests.isEmpty()
                }
                if (drained) release()
            }
            ensureActive()
            block()
        }

        suspend fun photo(url: String, token: String, sameOriginOnly: Boolean): ByteArray =
            withRequest { this@EiosApi.photo(url, token, sameOriginOnly, cookies.snapshot()) }

        suspend fun send(
            path: String,
            query: Map<String, Int> = emptyMap(),
            body: JsonObject? = null,
            token: String? = null,
            allowRetry: Boolean = true
        ): EiosReply = try {
            withRequest { this@EiosApi.send(cookies, path, query, body, token, allowRetry) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: EiosSessionUnavailable) {
            throw error
        } catch (error: EiosConnectionSecurityFailure) {
            throw error
        } catch (error: EiosInvalidResponse) {
            throw error
        } catch (error: SerializationException) {
            throw EiosInvalidResponse().also { it.initCause(error) }
        } catch (error: Exception) {
            val invalid = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<EiosInvalidResponse>().firstOrNull()
            if (invalid != null) {
                throw EiosInvalidResponse(invalid.http).also { it.initCause(error) }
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
    suspend fun photo(url: String, token: String, sameOriginOnly: Boolean, saved: List<String> = emptyList()): ByteArray = withContext(Dispatchers.IO) {
        val job = coroutineContext.job
        synchronized(lifecycleLock) {
            if (closed) throw CancellationException("EiosApi is closed")
            activePhotos += job
        }
        job.invokeOnCompletion { synchronized(lifecycleLock) { activePhotos -= job } }

        photoLog("start")
        val target = baseUrl.resolve(url) ?: run {
            photoLog("invalid_address")
            throw InvalidPhoto()
        }
    val allowed = isAllowedPhotoTarget(url, target, sameOriginOnly)
    if (!allowed) photoLog("address_rejected")
    require(allowed)
    val address = target.newBuilder().removeAllQueryParameters("accessToken").build()
    try {
            // The block overload streams the response and cancels unread content on exit.
            val request = client.prepareGet(address.toString()) {
                headers {
                    append(HttpHeaders.Accept, "image/*")
                    if (browser) {
                        val matched = EiosCookies(baseUrl, saved).loadForRequest(address)
                        if (matched.isNotEmpty()) append(HttpHeaders.Cookie, matched.joinToString("; ") { "${it.name}=${it.value}" })
                    } else append("x-access-token", token)
          applyClientIdentity(this, address)
                }
            }
            val destination = if (address.host == baseUrl.host) NetworkTarget.API else NetworkTarget.PHOTO_HOST
            coordinated(NetworkOperation.PHOTO, destination, safeGet = true) { received ->
                request.execute { response ->
                    received(response.httpInfo())
                    photoLog("http=${response.status.value}")
                    if (!response.status.isSuccess()) throw PhotoHttpFailure(response.httpInfo())
                    val mime = try {
                        response.contentType()
                    } catch (_: BadContentTypeFormatException) {
                        null
                    }
          val expectedFormat = mimeToPhotoImageFormat(
            mime?.contentType,
            mime?.contentSubtype,
          )
          if (expectedFormat == null) {
                        photoLog("non_image_content_type")
                        throw InvalidPhoto()
                    }
                    if ((response.contentLength() ?: 0) > MAX_PHOTO_BYTES) photoTooLarge()
                    val input = response.body<ByteReadChannel?>() ?: run {
                        photoLog("missing_body")
                        throw InvalidPhoto()
                    }
          val bytes = try {
                        readPhoto(input)
                    } finally {
                        input.cancel()
                    }
          validateDownloadedPhoto(bytes, expectedFormat)
                }
            }
    } catch (paused: NetworkPaused) {
            throw IOException(paused)
    } catch (offline: EiosAuthFailure) {
      throw IOException(offline)
    } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            photoLog("error=${ProfileDiagnostics.failure(error)}")
            ProfileDiagnostics.logTlsFailure("photo_download", error)
            throw error
    }
    }

  private fun isAllowedPhotoTarget(
    rawUrl: String,
    target: HttpUrl,
    sameOriginOnly: Boolean,
  ): Boolean {
    if (containsUnsafePhotoUrlPattern(rawUrl) ||
      target.username.isNotEmpty() ||
      target.password.isNotEmpty() ||
      target.fragment != null ||
      !target.isHttps
    ) {
      return false
    }
    val originAllowed = if (sameOriginOnly) {
      target.hasSameOrigin(baseUrl)
    } else {
      target.hasSameOrigin(baseUrl) ||
        (target.port == HTTPS_PORT && target.host in ALLOWED_LEGACY_PHOTO_HOSTS)
    }
    if (!originAllowed) {
      return false
    }
    if (!browser) {
      return true
    }
    if (target.query != null || !target.encodedPath.startsWith(BROWSER_STORAGE_PREFIX)) {
      return false
    }
    return isSafeBrowserPhotoPath(target.encodedPath.removePrefix(BROWSER_STORAGE_PREFIX))
  }

  private fun validateDownloadedPhoto(
    bytes: ByteArray,
    expectedFormat: PhotoImageFormat,
  ): ByteArray {
    if (bytes.isEmpty()) {
      throw InvalidPhoto()
    }
    if (detectPhotoImageFormat(bytes) != expectedFormat) {
      photoLog("format_mismatch")
      throw InvalidPhoto()
    }
    return bytes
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
        throw InvalidPhoto()
    }

  private suspend fun <T> coordinated(
    operation: NetworkOperation,
    target: NetworkTarget,
    safeGet: Boolean,
    block: suspend ((NetworkHttpInfo) -> Unit) -> T,
  ): T = coordinator.exchange(operation, target, safeGet) { received ->
    val lifetime = currentCoroutineContext()[TransportLifetime]
    synchronized(lifecycleLock) {
      if (closed) throw CancellationException("EiosApi is closed")
      // Cancelling an active request can wake a waiter before invalidate() reaches its Job.
      if (lifetime?.closed == true) throw CancellationException("Session transport is closed")
    }
    lifetime?.denied?.let { throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it) }
    try {
      block { http ->
        if (browser && http.status == 403 && lifetime != null &&
          operation != NetworkOperation.TWO_FACTOR && operation != NetworkOperation.LOGIN
        ) {
          lifetime.denied = http
        }
        received(http)
      }
    } catch (error: IOException) {
      if (!error.isTlsOrProtocolFailure() &&
        error !is InvalidPhoto &&
        error !is PhotoHttpFailure &&
        isOffline()
      ) {
        throw EiosAuthFailure(EiosAuthProblem.OFFLINE)
      }
      throw error
    }
  }

  private fun Throwable.isTlsOrProtocolFailure(): Boolean =
    generateSequence(this) { it.cause }.any {
      it is SSLException ||
        it is CertificateException ||
        it is ProtocolException ||
        it is javax.net.ssl.SSLHandshakeException ||
        it is javax.net.ssl.SSLPeerUnverifiedException
    }

    private fun operation(path: String, work: NetworkWork?): NetworkOperation = when (path.substringAfterLast('/')) {
        "auth" -> NetworkOperation.LOGIN
        "auth-by-code" -> NetworkOperation.TWO_FACTOR
        "refresh-token" -> NetworkOperation.TOKEN_REFRESH
        "shedule" -> NetworkOperation.PERSONAL_SCHEDULE
        "person-area-user-info", "users", "empInfo", "userInfo" -> NetworkOperation.PROFILE
        "currentDayInfo", "weekList" -> NetworkOperation.CALENDAR
        Catalog.OWN.method -> NetworkOperation.OWN_GROUPS
        Catalog.GROUPS.method, Catalog.TEACHERS.method, Catalog.FACULTIES.method, Catalog.ROOMS.method ->
            NetworkOperation.DIRECTORY
        "getGroupSheduleTable" -> work?.schedule ?: NetworkOperation.GROUP_SCHEDULE
        "prepSheduleTable" -> work?.schedule ?: NetworkOperation.TEACHER_SCHEDULE
        "auditorSchedule" -> NetworkOperation.ROOM_SCHEDULE
        else -> NetworkOperation.OTHER
    }

    private suspend fun send(
        cookies: EiosCookies,
        path: String,
        query: Map<String, Int>,
        body: JsonObject?,
        token: String?,
        allowRetry: Boolean
    ): EiosReply {
        val url = checkNotNull(baseUrl.resolve(path)).newBuilder().apply {
            query.forEach { (name, value) -> addQueryParameter(name, value.toString()) }
            if (browser && path == "/api/schedule/integration/teacherList2" &&
                query.isEmpty()) {
                addQueryParameter("prepFio", "")
            }
        }.build()
        if (((browser && body != null) || token != null) && (!url.isHttps || !url.hasSameOrigin(baseUrl))) {
            throw EiosConnectionSecurityFailure(IOException())
        }
        val operation = operation(path, currentCoroutineContext()[NetworkWork])
        val diagnostic = ProfileDiagnostics.request(path)
        var method = if (body == null) HttpMethod.Get else HttpMethod.Post
        var requestUrl = url
        var requestBody = body?.toString()

        repeat(MAX_REDIRECTS + 1) { redirects ->
            val response = execute(cookies, requestUrl, method, requestBody, token, diagnostic, operation,
                safeGet = allowRetry && body == null && redirects == 0)
            if (browser || response.location == null ||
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
        diagnostic: ProfileRequest?,
        operation: NetworkOperation,
        safeGet: Boolean
    ): Received {
        var receivedHttp: NetworkHttpInfo? = null
        try {
            val response = coordinated(operation, NetworkTarget.API, safeGet) { received ->
                val cookieHeader = cookies.loadForRequest(url).takeIf { it.isNotEmpty() }
                    ?.joinToString("; ") { it.toString().substringBefore(';') }
                client.prepareRequest(url.toString()) {
                    this.method = method
                    headers {
            applyClientIdentity(this, url)
                        if (!browser) token?.let { append("x-access-token", it) }
                        append(HttpHeaders.Accept, "application/json, text/plain, */*")
                        cookieHeader?.let { append(HttpHeaders.Cookie, it) }
                    }
                    if (body != null) {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                }.execute { response ->
                    val http = response.httpInfo()
                    receivedHttp = http
                    received(http)
          RawResponse(
            http = http,
            text = response.readJsonText(diagnostic),
            location = response.headers[HttpHeaders.Location],
            setCookies = response.headers.getAll(HttpHeaders.SetCookie).orEmpty(),
          )
                }
            }
            val json = response.text?.let { parseJson(it, diagnostic) }

            if (BuildConfig.DEBUG) safelyLogEios { logResponse(url.encodedPath, json) }

      val canStoreCookies = if (browser) {
        response.http.status in 200..299 && json != null
      } else {
        response.http.status in 200..399
      }
      if (canStoreCookies && json?.flag("success") != false) {
        cookies.saveFromResponse(url, response.setCookies)
      }

            if (browser && method == HttpMethod.Get) {
                val message = json?.text("message")?.trim()
                if ((response.http.status == 401 && message != "jwt expired") ||
                    (json?.flag("success") == false && message.equals("Нет доступа", ignoreCase = true))
                ) currentCoroutineContext()[TransportLifetime]?.denied = response.http
            }
            return Received(EiosReply(response.http, json), response.location)
        } catch (cancelled: CancellationException) {
      if (BuildConfig.DEBUG) safelyLogEios { diagnosticLog("KemsuCheck", "REQUEST cancelled") }
      throw cancelled
    } catch (error: SerializationException) {
      if (BuildConfig.DEBUG) safelyLogEios { diagnosticLog("KemsuCheck", "FORMAT invalid_json") }
            diagnostic?.let { ProfileDiagnostics.log(it.label, "invalid_json") }
            throw EiosInvalidResponse(receivedHttp).also { it.initCause(error) }
        } catch (error: Exception) {
            diagnostic?.let {
                val event = if (receivedHttp != null && error is IOException) "body_read_error"
                    else "request_error=${ProfileDiagnostics.failure(error)}"
                ProfileDiagnostics.log(it.label, event)
                if (error is IOException) ProfileDiagnostics.logTlsFailure(it.label, error)
            }
            throw error
        }
    }

  private fun applyClientIdentity(headers: HeadersBuilder, url: HttpUrl) {
    identity.applyTo(headers)
    applyTemporaryDebugBrowserHeaders(headers, url)
  }

  /**
   * Preserves temporary Debug `Referer` compatibility header unchanged for `I.4.4` (`Origin` was
   * removed in `I.4.3`). The historical Safari `User-Agent` is retained strictly as an explicit
   * opt-in diagnostic baseline ([diagnosticSafariReference]) and is never used automatically or
   * as a fallback on failures.
   */
  private fun applyTemporaryDebugBrowserHeaders(headers: HeadersBuilder, url: HttpUrl) {
    if (!BuildConfig.DEBUG) return
    if (!browser || !url.isHttps || url.host != EIOS_API_HOST || url.port != HTTPS_PORT) return
    if (diagnosticSafariReference) {
      headers[HttpHeaders.UserAgent] = DIAGNOSTIC_SAFARI_USER_AGENT
    }
    headers["Referer"] = TEMP_DEBUG_REFERER
  }

    private fun logResponse(path: String, json: JsonObject?) {
        if (path == "/api/security/auth/refresh-token") {
            val message = (
                json?.text("message") ?: json?.text("error") ?: ""
            ).lowercase()

            val reason = when {
                message.contains("истек") ||
                    message.contains("expired") -> "expired"
                message.contains("cookie") -> "cookie"
                message.contains("токен") ||
                    message.contains("token") -> "token"
                message.contains("параметр") ||
                    message.contains("required") -> "parameter"
                message.contains("сесс") ||
                    message.contains("session") -> "session"
                message.contains("доступ") -> "access"
                message.isBlank() -> "empty"
                else -> "unknown"
            }

            diagnosticLog(
                "KemsuCheck",
                "REFRESH reason=$reason " +
                    "success=${json?.flag("success")} " +
                    diagnosticSummary(json)
            )
        }

        if (path == OWN_SCHEDULE || path == WEB_PROFILE) {
            val success = (
                json?.get("success")
                    as? kotlinx.serialization.json.JsonPrimitive
                )?.content

            diagnosticLog(
                "KemsuJsonShape",
                "ROUTE $path success=" +
                    when (success) {
                        "true" -> "true"
                        "false" -> "false"
                        else -> "unknown"
                    }
            )

            diagnosticShape(json).forEach {
                diagnosticLog("KemsuJsonShape", it)
            }
        }
    }

  private data class RawResponse(
    val http: NetworkHttpInfo,
    val text: String?,
    val location: String?,
    val setCookies: List<String>,
  )

    private suspend fun HttpResponse.readJsonText(diagnostic: ProfileRequest?): String? {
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
        return bodyAsText()
    }

    private fun parseJson(text: String, diagnostic: ProfileRequest?): JsonObject? {
        val raw = text.removePrefix("\uFEFF")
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
        const val loginPath = "/api/auth"
        const val WEB_AUTH = "/api/security/auth/"
        const val WEB_PROFILE = "/api/person-area-user-info"
        const val OWN_SCHEDULE = "/api/schedule/integration/shedule"

    private const val EIOS_API_HOST = "api-next.kemsu.ru"
    private const val HTTPS_PORT = 443
    private const val TEMP_DEBUG_REFERER = "https://eios.kemsu.ru/"
    private const val DIAGNOSTIC_SAFARI_USER_AGENT =
      "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 " +
        "(KHTML, like Gecko) Version/27.2 Safari/605.1.15"

        private val TEXT_JSON = ContentType("text", "json")
    private const val MAX_PHOTO_BYTES = MAX_PROFILE_PHOTO_BYTES
    private const val BROWSER_STORAGE_PREFIX = "/api/storage/"
    private val ALLOWED_LEGACY_PHOTO_HOSTS = setOf("api.kemsu.ru", "api-next.kemsu.ru")
        private const val MAX_REDIRECTS = 5
        private val GET_REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val POST_REDIRECTS = setOf(303)

        private fun clientBuilder(identity: EiosClientIdentity): HttpClient = HttpClient(OkHttp) {
            configureEiosHttp()
            engine {
                config { configureEiosTransport(identity) }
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

private val diagnosticFields = setOf(
    "success", "message", "error", "result", "data", "items", "groups", "lessons",
    "days", "weeks", "schedule", "shedule", "teacherList", "groupList", "profile",
    "table", "weekTypeList", "weekDayList", "coupleList", "coupleOdd", "coupleEven"
)

internal fun diagnosticSummary(json: kotlinx.serialization.json.JsonObject?): String {
    if (json == null) return "fields=missing"
    val known = diagnosticFields.filter(json::containsKey)
    return "fields=$known unknown=${json.size - known.size}"
}

internal fun diagnosticShape(json: kotlinx.serialization.json.JsonObject?): Set<String> {
    val fields = linkedSetOf<String>()

    fun scan(
        path: String,
        value: kotlinx.serialization.json.JsonElement?,
        depth: Int
    ) {
        if (depth > 10 || fields.size >= 150) return

        when (value) {
            is kotlinx.serialization.json.JsonObject -> {
                fields.add("$path: object ${diagnosticSummary(value)}")
                value.forEach { (key, item) ->
                    if (key in diagnosticFields) {
                        scan("$path.$key", item, depth + 1)
                    }
                }
            }
            is kotlinx.serialization.json.JsonArray -> {
                fields.add("$path: array")
                value.take(50).forEach {
                    scan("$path[]", it, depth + 1)
                }
            }
            null, kotlinx.serialization.json.JsonNull ->
                fields.add("$path: null")
            is kotlinx.serialization.json.JsonPrimitive ->
                fields.add("$path: primitive")
        }
    }

    scan("root", json, 0)
    return fields
}
