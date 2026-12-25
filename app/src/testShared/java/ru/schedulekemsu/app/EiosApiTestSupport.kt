package ru.schedulekemsu.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headers
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After

internal data class Request(
    val url: Url,
    val method: String,
    val headers: Headers,
    val body: ByteArray?
) {
    fun header(name: String): String? = headers.entries()
        .firstOrNull { it.key.equals(name, ignoreCase = true) }
        ?.value?.firstOrNull()
}

internal data class Response(
    val code: Int,
    val body: String,
    val location: String? = null,
    val setCookies: List<String> = emptyList(),
    val contentType: String = "application/json",
    val retryAfter: String? = null,
    val channel: ByteReadChannel? = null,
    val date: String? = null
)

internal abstract class EiosApiTestSupport {
    private val apis = mutableListOf<EiosApi>()

    protected fun testApi(
        origin: String = "https://example.test/",
        version: String = "3.0.0",
        offline: Boolean = false,
        browser: Boolean = false,
        coordinator: NetworkCoordinator = NetworkCoordinator(),
        diagnosticLog: (String, String) -> Unit = ::androidEiosLog,
        responder: suspend (Request) -> Response
    ): EiosApi {
        val base = origin.toHttpUrl()
        val client = HttpClient(MockEngine) {
            configureEiosHttp()
            engine {
                addHandler { data: HttpRequestData ->
                    val body = data.body.takeUnless { it is OutgoingContent.NoContent }?.toByteArray()
                    val requestHeaders = headers {
                        appendAll(data.headers)
                        data.body.contentType?.let { set(HttpHeaders.ContentType, it.toString()) }
                    }
                    val response = responder(Request(data.url, data.method.value, requestHeaders, body))
                    val responseHeaders = headers {
                        append(HttpHeaders.ContentType, response.contentType)
                        response.date?.let { append(HttpHeaders.Date, it) }
                        response.retryAfter?.let { append(HttpHeaders.RetryAfter, it) }
                        response.location?.let { append(HttpHeaders.Location, it) }
                        response.setCookies.forEach { append(HttpHeaders.SetCookie, it) }
                    }
                    val status = HttpStatusCode.fromValue(response.code)
                    val content = response.channel ?: ByteReadChannel(response.body.encodeToByteArray())
                    respond(content, status, responseHeaders)
                }
            }
        }
        return EiosApi("15", version, base, client, photoLog = {}, coordinator = coordinator,
            browser = browser, diagnosticLog = diagnosticLog) { offline }
            .also { apis += it }
    }

    @After
    fun closeApis() = runBlocking {
        apis.forEach { it.close() }
    }
}

internal fun Request.reply(
    status: Int,
    body: String,
    location: String? = null,
    setCookies: List<String> = emptyList()
) = Response(status, body, location, setCookies)
