package ru.schedulekemsu.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

internal class EiosCookiesTest : EiosApiTestSupport() {
    private fun session(login: String = "alice", token: String = "access") =
        Session(login, token, "refresh", null, accountType = AccountType.STUDENT)

    @Test
    fun multipleSetCookiesRespectPathsAndDeletion() = runBlocking {
        val transport = testApi { request ->
            when (request.url.encodedPath) {
                "/start" -> request.reply(200, "{}", setCookies = listOf(
                    "sid=one; Path=/; Secure; HttpOnly", "local=two; Path=/api"
                ))
                "/api/read" -> {
                    assertEquals("local=two; sid=one", request.header("Cookie"))
                    request.reply(200, "{}", setCookies = listOf("sid=gone; Path=/; Max-Age=0"))
                }
                else -> {
                    assertNull(request.header("Cookie"))
                    request.reply(200, "{}")
                }
            }
        }.SessionTransport()
        transport.send("/start")
        transport.send("/api/read")
        transport.send("/outside")
        assertEquals(1, transport.snapshotCookies().size)
    }

    @Test
    fun savedSessionRestoresCookiesAfterSerialization() = runBlocking {
        val api = testApi {
            if (it.url.encodedPath == "/save") it.reply(200, "{}", setCookies = listOf("sid=saved; Path=/; Secure"))
            else {
                assertEquals("sid=saved", it.header("Cookie"))
                it.reply(200, "{}")
            }
        }
        val saved = mutableListOf<String>()
        val first = EiosSessionManager(api) { saved += Json.encodeToString(it) }
        first.session = session()
        first.read("/save", emptyMap())
        first.logout {}
        val restored = EiosSessionManager(api) {}
        restored.session = Json.decodeFromString<Session>(saved.single())
        restored.read("/restored", emptyMap())
        assertEquals("alice", restored.session?.login)
    }

    @Test
    fun parallelSessionsAndReplacementAccountHaveSeparateCookies() = runBlocking {
        val api = testApi {
            val id = it.header("x-access-token")
            if (it.url.encodedPath == "/set") {
                assertNull(it.header("Cookie"))
                it.reply(200, "{}", setCookies = listOf("sid=$id; Path=/"))
            } else {
                assertEquals("sid=$id", it.header("Cookie"))
                it.reply(200, "{}")
            }
        }
        val first = EiosSessionManager(api) {}
        val second = EiosSessionManager(api) {}
        first.session = session(token = "a")
        second.session = session("bob", "b")
        first.read("/set", emptyMap())
        second.read("/set", emptyMap())
        first.read("/verify", emptyMap())
        first.session = session("carol", "c")
        first.read("/set", emptyMap())
        second.read("/verify", emptyMap())
        first.read("/verify", emptyMap())
        assertEquals(1, first.session!!.cookies.size)
    }

    @Test
    fun refreshSendsStoredCookiesAndPersistsRotatedCookie() = runBlocking {
        val api = testApi {
            when (it.url.encodedPath) {
                "/api/refresh-token" -> {
                    assertEquals("sid=old; keep=yes", it.header("Cookie"))
                    it.reply(200, """{"accessToken":"new","refreshToken":"next"}""",
                        setCookies = listOf("sid=rotated; Path=/"))
                }
                "/private" -> {
                    assertEquals("new", it.header("x-access-token"))
                    assertEquals("sid=rotated; keep=yes", it.header("Cookie"))
                    it.reply(200, "{}")
                }
                else -> error("Unexpected request")
            }
        }
        val saved = mutableListOf<Session>()
        val manager = EiosSessionManager(api) { saved += it }
        manager.session = session(token = "e30.eyJleHAiOjF9.signature")
            .withCookies(listOf("sid=old; Path=/", "keep=yes; Path=/"))
        manager.read("/private", emptyMap())
        assertEquals(listOf("sid=rotated", "keep=yes"), saved.single().cookies.map { it.substringBefore(';') })
    }

    @Test
    fun publicRedirectCannotSendOrReplaceOriginCookies() = runBlocking {
        val hosts = mutableListOf<String>()
        val transport = testApi() {
            hosts += it.url.host
            when (it.url.encodedPath) {
                "/start" -> it.reply(302, "", "https://other.example.test/end",
                    listOf("sid=own; Domain=example.test; Path=/"))
                "/end" -> {
                    assertNull(it.header("Cookie"))
                    assertNull(it.header("x-access-token"))
                    it.reply(200, "{}", setCookies = listOf("sid=foreign; Domain=example.test; Path=/"))
                }
                else -> {
                    assertEquals("sid=own", it.header("Cookie"))
                    it.reply(200, "{}")
                }
            }
        }.SessionTransport()
        transport.send("/start")
        transport.send("/verify")
        assertEquals(listOf("example.test", "other.example.test", "example.test"), hosts)
    }

    @Test
    fun absoluteForeignUrlCannotReceiveAccessToken() = runBlocking {
        val requests = mutableListOf<Request>()
        val transport = testApi {
            requests += it
            it.reply(200, "{}")
        }.SessionTransport(listOf("sid=own; Path=/"))
        val failure = runCatching { transport.send("https://other.example/private", token = "secret") }.exceptionOrNull()
        assertTrue("Foreign request reached engine", requests.isEmpty())
        assertTrue(failure is EiosConnectionSecurityFailure)
    }

    @Test
    fun lateResponseAfterReplacementCannotChangeNewSession() = runBlocking {
        withTimeout(5000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val replied = CompletableDeferred<Unit>()
            val api = testApi {
                if (it.url.encodedPath == "/old") {
                    started.complete(Unit)
                    withContext(NonCancellable) {
                        release.await()
                        it.reply(200, "{}", setCookies = listOf("sid=late; Path=/")).also { replied.complete(Unit) }
                    }
                } else {
                    assertEquals("sid=current", it.header("Cookie"))
                    assertEquals("new", it.header("x-access-token"))
                    it.reply(200, "{}")
                }
            }
            val saved = mutableListOf<Session>()
            val manager = EiosSessionManager(api) { saved += it }
            manager.session = session()
            val old = async { runCatching { manager.read("/old", emptyMap()) }.exceptionOrNull() }
            try {
                started.await()
                manager.session = session("bob", "new").withCookies(listOf("sid=current; path=/"))
            } finally {
                release.complete(Unit)
            }
            replied.await()
            assertTrue(old.await() is CancellationException)
            manager.read("/new", emptyMap())
            assertEquals("bob", manager.session?.login)
            assertTrue(saved.none { s -> s.login != "bob" || s.cookies.any { it.startsWith("sid=late") } })
        }
    }

    @Test
    fun twoFactorChallengeSurvivesRejectedCodeAndPromotesSessionCookies() = runBlocking {
        var attempts = 0
        val api = testApi {
            when (it.url.encodedPath) {
                EiosApi.loginPath -> it.reply(200, """{"twoFactorAuthEnabled":true}""",
                    setCookies = listOf("sid=challenge; Path=/"))
                "/api/auth-by-code" -> {
                    assertEquals("sid=challenge", it.header("Cookie"))
          when (++attempts) {
            1 -> it.reply(401, """{"message":"invalid code"}""")

            2 -> it.reply(401, "{}")

            else -> it.reply(
              200,
              """{"accessToken":"access"}""",
              setCookies = listOf("sid=confirmed; Path=/"),
            )
          }
                }
                else -> {
                    assertEquals("sid=confirmed", it.header("Cookie"))
                    it.reply(200, "{}")
                }
            }
        }
        val manager = EiosSessionManager(api) {}
        assertNull(manager.login("alice", "pw"))
    val rejected = runCatching { manager.confirm("alice", "000000") }.exceptionOrNull()
        assertEquals(EiosAuthProblem.CODE_REJECTED, (rejected as EiosAuthFailure).problem)
    val unknown = runCatching { manager.confirm("alice", "111111") }.exceptionOrNull()
    assertTrue(unknown is EiosError && unknown !is EiosAuthFailure)
    assertEquals(401, (unknown as EiosError).http?.status)
    val signedIn = manager.confirm("alice", "123456")
        manager.read("/private", emptyMap())
        assertEquals("sid=confirmed", signedIn.cookies.single().substringBefore(';'))
    }

  @Test
  fun failedOrCorruptedResponsesDoNotPoisonCookieJar() = runBlocking {
    val clock = FakeNetworkClock()
    val transport = testApi(coordinator = NetworkCoordinator(clock = clock)) { request ->
      when (request.url.encodedPath) {
        "/seed" -> request.reply(
          200,
          """{"success":true}""",
          setCookies = listOf("sid=good; Path=/"),
        )

        "/error-503" -> request.reply(503, "{}", setCookies = listOf("sid=bad503; Path=/"))

        "/error-401" -> request.reply(
          401,
          """{"message":"jwt expired"}""",
          setCookies = listOf("sid=bad401; Path=/"),
        )

        "/corrupt" -> request.reply(200, "{not-json", setCookies = listOf("sid=badjson; Path=/"))

        "/denied-flag" -> request.reply(
          200,
          """{"success":false,"message":"denied"}""",
          setCookies = listOf("sid=badflag; Path=/"),
        )

        "/verify" -> {
          assertEquals("sid=good", request.header("Cookie"))
          request.reply(200, """{"success":true}""")
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }.SessionTransport()
    transport.send("/seed")
    assertEquals(401, transport.send("/error-401").status)
    assertTrue(runCatching { transport.send("/corrupt") }.isFailure)
    assertEquals(200, transport.send("/denied-flag").status)
    assertEquals(503, transport.send("/error-503").status)
    clock.advanceBy(kotlin.time.Duration.parse("5m"))
    transport.send("/verify")
    assertEquals(listOf("sid=good"), transport.snapshotCookies().map { it.substringBefore(';') })
  }

  @Test
  fun emptyBrowserResponseCannotReplaceExistingCookies() = runBlocking {
    val api = testApi(browser = true) { request ->
      request.reply(200, "", setCookies = listOf("sid=unexpected; Path=/"))
    }
    val transport = api.SessionTransport(listOf("sid=original; Path=/"))
    val before = transport.snapshotCookies()
    assertNull(transport.send("/empty").body)
    assertTrue(before == transport.snapshotCookies())
  }

  @Test
  fun browserReplySynchronizesDeletedCookieIntoSessionWithoutResurrectingIt() = runBlocking {
    val paths = mutableListOf<String>()
    val api = testApi(browser = true) { request ->
      paths += request.url.encodedPath
      when (request.url.encodedPath) {
        "/drop-access" -> request.reply(
          200,
          """{"success":true}""",
          setCookies = listOf("accessToken=; Path=/; Max-Age=0"),
        )

        "/api/security/auth/refresh-token" -> {
          assertFalse(request.header("Cookie").orEmpty().contains("accessToken="))
          assertTrue(request.header("Cookie").orEmpty().contains("refreshToken=r"))
          request.reply(
            200,
            """{"success":true}""",
            setCookies = listOf(
              "accessToken=b; Path=/; Secure; HttpOnly",
              "refreshToken=s; Path=/; Secure; HttpOnly",
            ),
          )
        }

        "/after-drop" -> {
          assertTrue(request.header("Cookie").orEmpty().contains("accessToken=b"))
          request.reply(200, """{"success":true}""")
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val saved = mutableListOf<Session>()
    val manager = EiosSessionManager(api) { saved += it }
    manager.session = Session(
      login = "alice",
      access = "a",
      refresh = "r",
      teacherName = null,
      accountType = AccountType.STUDENT,
      cookies = listOf(
        "accessToken=a; Path=/; Secure; HttpOnly",
        "refreshToken=r; Path=/; Secure; HttpOnly",
      ),
    )
    manager.read("/drop-access", emptyMap())
    assertNull(manager.session?.access)
    assertNull(saved.first().access)
    assertTrue(saved.first().cookies.none { it.startsWith("accessToken=") })

    manager.read("/after-drop", emptyMap())
    assertEquals("b", manager.session?.access)
    assertEquals(
      listOf("/drop-access", "/api/security/auth/refresh-token", "/after-drop"),
      paths,
    )
  }
}
