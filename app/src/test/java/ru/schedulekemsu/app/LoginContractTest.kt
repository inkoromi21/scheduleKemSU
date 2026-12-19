package ru.schedulekemsu.app

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

internal class LoginContractTest : EiosApiTestSupport() {
    // Independent wire expectation, not derived from the production constant.
    private val endpoint = "/api/security/auth/auth"

    @Test
    fun passwordLoginKeepsRequestAndAcceptsJsonTokensAndSecureCookies() = runBlocking {
        val paths = mutableListOf<String>()
        val api = testApi(browser = true) { request ->
            paths += request.url.encodedPath
            when (request.url.encodedPath) {
                endpoint -> {
                    assertEquals("POST", request.method)
                    assertEquals("application/json", request.header("Content-Type")?.substringBefore(';'))
                    assertTrue(request.url.encodedQuery.isEmpty())
                    assertNull(request.header("Cookie"))
                    assertNull(request.header("x-access-token"))
                    val payload = Json.parseToJsonElement(checkNotNull(request.body).decodeToString()).jsonObject
                    assertEquals(setOf("login", "password", "lifetime"), payload.keys)
                    assertEquals(JsonPrimitive("3m"), payload["lifetime"])
                    request.reply(200,
                        """{"success":true,"userInfo":{"userType":"обучающийся"},"accessToken":"fixture-a","refreshToken":"fixture-r"}""",
                        setCookies = listOf(
                            "accessToken=fixture-a; Path=/; Secure; HttpOnly; SameSite=Strict",
                            "refreshToken=fixture-r; Path=/; Secure; HttpOnly; SameSite=Strict"
                        )
                    )
                }
                "/api/person-area-user-info" -> {
                    assertEquals("GET", request.method)
                    assertNull(request.header("x-access-token"))
                    assertEquals(setOf("accessToken=fixture-a", "refreshToken=fixture-r"),
                        request.header("Cookie")?.split("; ")?.toSet())
                    request.reply(200, "{}")
                }
                else -> error("Unexpected request")
            }
        }
        val saved = mutableListOf<Session>()
        val manager = EiosSessionManager(api) { saved += it }
        val session = checkNotNull(manager.login("fixture", "fixture"))
        assertSame(session, saved.single())
        assertEquals(AccountType.STUDENT, session.role)
        assertEquals("fixture-a", session.access)
        assertEquals("fixture-r", session.refresh)
        assertEquals(2, session.cookies.size)
        assertTrue(session.cookies.all {
            it.contains("secure", true) && it.contains("httponly", true) && it.contains("samesite=strict", true)
        })
        api.SessionTransport(session.cookies).send("/api/person-area-user-info", token = session.access)
        assertEquals(listOf(endpoint, "/api/person-area-user-info", "/api/person-area-user-info"), paths)
    }

    @Test
    fun browserLoginAndRecoveryUseThreeMinuteLifetime() = runBlocking {
        val requests = mutableListOf<Request>()
        val api = testApi(browser = true) {
            requests += it
            it.reply(200, """{"twoFactorAuthEnabled":true}""")
        }
        val manager = EiosSessionManager(api) { fail("Unexpected session") }
        assertNull(manager.login("fixture", "fixture"))
        manager.cancelLogin()
        manager.session = Session("fixture", null, null, null, passwordRejected = true)
        assertNull(manager.replacePassword("fixture"))

        assertEquals(listOf(endpoint, endpoint), requests.map { it.url.encodedPath })
        assertEquals(listOf("POST", "POST"), requests.map { it.method })
        val lifetimes = requests.map {
            Json.parseToJsonElement(checkNotNull(it.body).decodeToString()).jsonObject["lifetime"]
        }
        assertEquals(listOf(JsonPrimitive("3m"), JsonPrimitive("3m")), lifetimes)
    }

    @Test
    fun refusedLoginDoesNotFallBackOrStartProfileRead() = runBlocking {
        val paths = mutableListOf<String>()
        val manager = EiosSessionManager(testApi(browser = true) {
            paths += it.url.encodedPath
            Response(403, "", contentType = "text/plain")
        }) { fail("Unexpected session") }
        val error = runCatching { manager.login("fixture", "fixture") }.exceptionOrNull()
        assertEquals(403, (error as EiosError).http?.status)
        assertEquals(listOf(endpoint), paths)
        assertNull(manager.session)
    }

    @Test
    fun negativeSuccessCannotCreateSessionEvenWithTokenFields() = runBlocking {
        val paths = mutableListOf<String>()
        val manager = EiosSessionManager(testApi(browser = true) {
            paths += it.url.encodedPath
            it.reply(200, """{"success":false,"userInfo":{},"accessToken":"fixture-a","refreshToken":"fixture-r"}""")
        }) { fail("Unexpected session") }
        assertTrue(runCatching { manager.login("fixture", "fixture") }.exceptionOrNull() is EiosError)
        assertEquals(listOf(endpoint), paths)
        assertNull(manager.session)
    }
}
