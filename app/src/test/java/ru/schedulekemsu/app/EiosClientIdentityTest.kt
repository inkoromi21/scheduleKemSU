package ru.schedulekemsu.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

internal class EiosClientIdentityTest {
    private val fallback = "KemsuSchedule/1.2.3 (Android 16)"

    @Test
    fun everyRequestAndRedirectUsesOneConfiguredIdentity() = checkRequests(fallback)

    @Test
    fun systemValueIsReadOnceBeforeSendingAndUsedAcrossEndpoints() {
        var calls = 0
        checkRequests("SystemAgent/fixture", provider = {
            calls++
            "SystemAgent/fixture"
        }, afterInit = { assertEquals(1, calls) })
        assertEquals(1, calls)
    }

    @Test
    fun unavailableProviderUsesSameFallbackForEveryRequest() {
        var calls = 0
        checkRequests(fallback, provider = {
            calls++
            throw UnsupportedOperationException()
        })
        assertEquals(1, calls)
    }

    @Test
    fun missingOrUnsafeValuesAndBrokenProviderFallBack() {
        for (value in listOf(null, "", "  ", "bad\r\nExtra: value", "bad\u0000", "bad\u007f", "не ASCII")) {
            assertEquals(fallback, EiosClientIdentity("16", "1.2.3") { value }.userAgent)
        }
        assertEquals(fallback, EiosClientIdentity("16", "1.2.3") { throw UnsatisfiedLinkError() }.userAgent)
    }

    @Test
    fun providerCancellationIsPropagated() {
        assertThrows(CancellationException::class.java) {
            EiosClientIdentity("16", "1.2.3") { throw CancellationException() }
        }
    }

    private fun checkRequests(
        expected: String,
        provider: (() -> String?)? = null,
        afterInit: () -> Unit = {}
    ) = runBlocking {
        val posts = listOf(EiosApi.loginPath, "/api/auth-by-code", "/api/refresh-token")
        val reads = listOf(
            "/api/security/users", "/api/personal-office/integration/userInfo",
            "/api/schedule/integration/teacherList", "/api/schedule/integration/getGroupSheduleTable"
        )
        val seen = mutableListOf<String>()
        val client = HttpClient(MockEngine) {
            configureEiosHttp()
            engine {
                addHandler { request ->
                    val path = request.url.encodedPath
                    seen += path
                    assertEquals(
                        listOf(expected),
                        request.headers.getAll(HttpHeaders.UserAgent)
                    )
                    when (path) {
                        "/photo" -> respond(byteArrayOf(1), headers = headersOf(HttpHeaders.ContentType, "image/png"))
                        "/redirect" -> respond("", HttpStatusCode.SeeOther, headersOf(HttpHeaders.Location, "/target"))
                        else -> respond("{}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
                    }
                }
            }
        }
        val api = EiosApi(
            "16", "1.2.3", "https://example.test/".toHttpUrl(), client,
            photoLog = {}, systemUserAgent = provider
        )
        try {
            afterInit()
            val transport = api.SessionTransport()
            for (path in posts) transport.send(path, body = buildJsonObject {})
            for (path in reads) transport.send(path, token = "test")
            transport.send("/redirect", body = buildJsonObject {})
            api.photo("/photo", "test", sameOriginOnly = true)
            assertEquals(posts + reads + listOf("/redirect", "/target", "/photo"), seen)
        } finally {
            api.close()
        }
    }
}
