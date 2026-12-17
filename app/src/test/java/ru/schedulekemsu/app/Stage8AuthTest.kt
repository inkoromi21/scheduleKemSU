package ru.schedulekemsu.app

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

class Stage8AuthTest {
    @Test
    fun firstLoginAndRestoredSessionUseSavedCredentials() = runBlocking {
        val server = Fixture { request ->
            when (request.url.encodedPath) {
                "/api/auth" -> request.reply(200, TOKENS)
                "/api/security/users" -> request.reply(200, PROFILE)
                "/private" -> {
                    assertEquals("stage8-access", request.header("x-access-token"))
                    request.reply(200, "{}")
                }
                else -> error("Unexpected route")
            }
        }
        val session = checkNotNull(server.manager.login("fixture-login", "fixture-password"))
        assertSame(session, server.saved.single())
        assertEquals("fixture-password", session.password)
        val restored = server.newManager()
        restored.session = session
        restored.restoreSession()
        restored.read("/private", emptyMap())
        assertEquals(listOf("/api/auth", "/api/security/users", "/private"), server.paths)
        assertEquals(EiosAuthPhase.READY, restored.authorization.value.phase)
    }

    @Test
    fun expiredTokenRefreshesOrWaitsForUserBeforeUsingSavedPassword() = runBlocking {
        for (refreshAccepted in listOf(true, false)) {
            val server = Fixture { request ->
                when (request.url.encodedPath) {
                    "/api/refresh-token" -> if (refreshAccepted) request.reply(200, TOKENS)
                        else request.reply(403, "{}")
                    "/api/auth" -> request.reply(200, TOKENS)
                    "/api/security/users" -> request.reply(200, PROFILE)
                    "/private" -> request.reply(200, "{}")
                    else -> error("Unexpected route")
                }
            }
            server.manager.session = staleSession()
            if (refreshAccepted) server.manager.restoreSession()
            else {
                assertTrue(runCatching { server.manager.restoreSession() }.exceptionOrNull() is EiosRecoveryCodeRequired)
                assertEquals(listOf("/api/refresh-token"), server.paths)
                assertEquals(EiosAuthPhase.RECOVERY_REQUIRED, server.manager.authorization.value.phase)
                assertNotNull(server.manager.requestRecoveryCode())
            }
            server.manager.read("/private", emptyMap())
            assertEquals("/api/refresh-token", server.paths.first())
            assertEquals(if (refreshAccepted) 0 else 1, server.paths.count { it == "/api/auth" })
            assertEquals("stage8-access", server.saved.last().access)
            assertEquals(EiosAuthPhase.READY, server.manager.authorization.value.phase)
        }
    }

    @Test
    fun firstLoginWithCodeReportsWrongAndExpiredThenAllowsResend() = runBlocking {
        val responses = ArrayDeque(listOf(
            401 to """{"message":"invalid code"}""",
            410 to """{"message":"code expired"}""",
            200 to TOKENS
        ))
        val server = Fixture { request ->
            when (request.url.encodedPath) {
                "/api/auth" -> request.reply(200, CODE_REQUIRED)
                "/api/auth-by-code" -> responses.removeFirst().let { (status, body) -> request.reply(status, body) }
                "/api/security/users" -> request.reply(200, PROFILE)
                else -> error("Unexpected route")
            }
        }
        assertNull(server.manager.login("fixture-login", "fixture-password"))
        assertNull(server.manager.session)
        assertEquals(EiosAuthPhase.CODE_REQUIRED, server.manager.authorization.value.phase)
        assertTrue(server.saved.isEmpty())
        for (problem in listOf(EiosAuthProblem.CODE_REJECTED, EiosAuthProblem.CODE_EXPIRED)) {
            val failure = runCatching { server.manager.confirm("fixture-login", "000000", "fixture-password") }
                .exceptionOrNull() as EiosAuthFailure
            assertEquals(problem, failure.problem)
            assertEquals(problem, server.manager.authorization.value.problem)
            assertTrue(server.saved.isEmpty())
        }
        assertNull(server.manager.login("fixture-login", "fixture-password"))
        assertEquals("stage8-access", server.manager.confirm("fixture-login", "123456", "fixture-password").access)
        assertEquals(1, server.saved.size)
    }

    @Test
    fun postponedRecoveryPausesProtectedCallsUntilCodeIsConfirmed() = runBlocking {
        val server = Fixture { request ->
            when (request.url.encodedPath) {
                "/api/refresh-token" -> request.reply(403, "{}")
                "/api/auth" -> request.reply(200, CODE_REQUIRED)
                "/api/auth-by-code" -> request.reply(200, TOKENS)
                "/api/security/users" -> request.reply(200, PROFILE)
                "/private" -> request.reply(200, "{}")
                else -> error("Unexpected route")
            }
        }
        val saved = staleSession()
        server.manager.session = saved
        assertTrue(runCatching { server.manager.restoreSession() }.exceptionOrNull() is EiosRecoveryCodeRequired)
        assertTrue(runCatching { server.manager.read("/private", emptyMap()) }.exceptionOrNull() is EiosRecoveryCodeRequired)
        assertEquals(EiosAuthPhase.RECOVERY_REQUIRED, server.manager.authorization.value.phase)
        assertEquals(listOf("/api/refresh-token"), server.paths)
        assertEquals(0L, server.manager.authorization.value.resendSecondsRemaining)
        assertNull(server.manager.requestRecoveryCode())
        assertEquals(EiosAuthPhase.CODE_REQUIRED, server.manager.authorization.value.phase)
        assertEquals(listOf("/api/refresh-token", "/api/auth"), server.paths)
        assertSame(saved, server.manager.session)
        assertTrue(server.saved.isEmpty())
        server.manager.confirmRecovery("123456")
        server.manager.read("/private", emptyMap())
        assertEquals("/private", server.paths.last())
        assertEquals(EiosAuthPhase.READY, server.manager.authorization.value.phase)
    }

    @Test
    fun recoveryResendWaitsFiveMinutesAndRestartsCooldown() = runBlocking {
        val clock = TestTimeSource()
        val server = Fixture(clock = clock) { request ->
            when (request.url.encodedPath) {
                "/api/refresh-token" -> request.reply(403, "{}")
                "/api/auth" -> request.reply(200, CODE_REQUIRED)
                else -> error("Unexpected route")
            }
        }
        val manager = server.manager
        manager.session = staleSession()
        assertTrue(runCatching { manager.restoreSession() }.exceptionOrNull() is EiosRecoveryCodeRequired)
        assertNull(manager.requestRecoveryCode())
        assertEquals(300L, manager.authorization.value.resendSecondsRemaining)
        clock += 4.minutes
        assertEquals(60L, manager.authorization.value.resendSecondsRemaining)
        assertNull(manager.requestRecoveryCode())
        assertEquals(1, server.paths.count { it == "/api/auth" })
        clock += 1.minutes
        assertEquals(0L, manager.authorization.value.resendSecondsRemaining)
        assertNull(manager.requestRecoveryCode())
        assertEquals(2, server.paths.count { it == "/api/auth" })
        assertEquals(300L, manager.authorization.value.resendSecondsRemaining)
    }

    @Test
    fun rejectedPasswordStopsAutomaticAttemptsAcrossRestartsAndReplacementCanRequireCode() = runBlocking {
        var first = true
        val server = Fixture { request ->
            when (request.url.encodedPath) {
                "/api/refresh-token" -> request.reply(403, "{}")
                "/api/auth" -> if (first) request.reply(401, """{"message":"invalid password"}""")
                    else request.reply(200, CODE_REQUIRED)
                "/api/auth-by-code" -> request.reply(200, TOKENS)
                "/api/security/users" -> request.reply(200, PROFILE)
                else -> error("Unexpected route")
            }
        }
        server.manager.session = staleSession()
        assertTrue(runCatching { server.manager.restoreSession() }.exceptionOrNull() is EiosRecoveryCodeRequired)
        val failure = runCatching { server.manager.requestRecoveryCode() }.exceptionOrNull() as EiosAuthFailure
        assertEquals(EiosAuthProblem.PASSWORD_REJECTED, failure.problem)
        val persisted = server.saved.single()
        assertTrue(persisted.passwordRejected)
        val restored = server.newManager()
        restored.session = persisted
        assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, restored.authorization.value.phase)
        repeat(2) { assertTrue(runCatching { restored.restoreSession() }.exceptionOrNull() is EiosAuthFailure) }
        assertEquals(listOf("/api/refresh-token", "/api/auth"), server.paths)
        first = false
        assertNull(restored.replacePassword("replacement-password"))
        val renewed = restored.confirmRecovery("123456")
        assertEquals("replacement-password", renewed.password)
        assertFalse(renewed.passwordRejected)
        assertEquals(EiosAuthPhase.READY, restored.authorization.value.phase)
    }

    @Test
    fun passwordRequiredSessionBlocksProtectedRequestsAndRepeatedRenewal() = runBlocking {
        val server = Fixture { request ->
            when (request.url.encodedPath) {
                "/api/refresh-token" -> request.reply(403, "{}")
                "/api/auth" -> request.reply(401, """{"message":"invalid password"}""")
                else -> error("Protected request must not be sent")
            }
        }
        server.manager.session = staleSession()
        assertTrue(runCatching { server.manager.restoreSession() }.exceptionOrNull() is EiosRecoveryCodeRequired)
        assertTrue(runCatching { server.manager.requestRecoveryCode() }.exceptionOrNull() is EiosAuthFailure)

        val passwordRequired = server.saved.single()
        assertTrue(passwordRequired.passwordRejected)
        assertNotNull(passwordRequired.access)
        assertNotNull(passwordRequired.refresh)
        val restored = server.newManager().apply { session = passwordRequired }
        assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, restored.authorization.value.phase)

        repeat(2) {
            val failure = runCatching { restored.read("/private", emptyMap()) }.exceptionOrNull() as EiosAuthFailure
            assertEquals(EiosAuthProblem.PASSWORD_REJECTED, failure.problem)
            assertTrue(runCatching { restored.restoreSession() }.exceptionOrNull() is EiosAuthFailure)
        }

        assertEquals(listOf("/api/refresh-token", "/api/auth"), server.paths)
        assertEquals(passwordRequired.access, restored.session?.access)
        assertEquals(passwordRequired.refresh, restored.session?.refresh)
        assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, restored.authorization.value.phase)
    }

    @Test
    fun offlineAndServerFailureDuringFallbackKeepOriginalSession() = runBlocking {
        for (offline in listOf(true, false)) {
            val server = Fixture(offline = offline) { request ->
                if (request.url.encodedPath == "/api/refresh-token") request.reply(403, "{}")
                else if (offline) throw IOException("nonpublic fixture details")
                else request.reply(503, "{}")
            }
            val saved = staleSession()
            server.manager.session = saved
            assertTrue(runCatching { server.manager.restoreSession() }.exceptionOrNull() is EiosRecoveryCodeRequired)
            val failure = runCatching { server.manager.requestRecoveryCode() }.exceptionOrNull() as EiosAuthFailure
            assertEquals(if (offline) EiosAuthProblem.OFFLINE else EiosAuthProblem.SERVICE_UNAVAILABLE, failure.problem)
            assertSame(saved, server.manager.session)
            assertTrue(server.saved.isEmpty())
        }
    }

    @Test
    fun lateProtectedReplyCannotRestoreLoggedOutAccount() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = Fixture { request ->
            check(request.url.encodedPath == "/private")
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            request.reply(200, "{}")
        }
        server.manager.session = Session("fixture-login", "old", null, null, "fixture-password", AccountType.STUDENT)
        val inFlight = async(kotlinx.coroutines.Dispatchers.Default) {
            runCatching { server.manager.read("/private", emptyMap()) }
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            server.manager.logout {
                assertNull(server.manager.session)
                assertEquals(EiosAuthPhase.SIGNED_OUT, server.manager.authorization.value.phase)
            }
        } finally {
            release.countDown()
        }
        assertTrue(inFlight.await().isFailure)
        assertNull(server.manager.session)
        assertTrue(server.saved.isEmpty())
    }

    private class Fixture(
        offline: Boolean = false,
        private val clock: TimeSource = TimeSource.Monotonic,
        reply: (Request) -> Response
    ) {
        val paths = CopyOnWriteArrayList<String>()
        val saved = CopyOnWriteArrayList<Session>()
        private val api = EiosApi(
            "15", "test", "https://stage8.example.test/".toHttpUrl(),
            EiosApi.clientBuilder().addInterceptor { chain ->
                val request = chain.request()
                paths += request.url.encodedPath
                reply(request)
            }.build(),
            isOffline = { offline }
        )
        val manager = newManager()
        fun newManager() = EiosSessionManager(api, clock) { saved += it }
    }

    private companion object {
        const val TOKENS = """{"accessToken":"stage8-access","refreshToken":"stage8-refresh"}"""
        const val PROFILE = """{"userType":"обучающийся"}"""
        const val CODE_REQUIRED = """{"twoFactorAuthEnabled":true}"""

        fun staleSession() = Session(
            "fixture-login", "e30.eyJleHAiOjF9.signature", "old-refresh", null, "fixture-password", AccountType.STUDENT
        )

        fun Request.reply(status: Int, body: String) = Response.Builder()
            .request(this).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }
}
