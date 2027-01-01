package ru.schedulekemsu.app

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.domain.model.EiosAuthProblem

internal class EiosSessionLifecycleTest : EiosApiTestSupport() {
  @Test
  fun firstLoginAndRestoredSessionUseTokensOnly() = runBlocking {
    val server = Fixture { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, TOKENS)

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
    assertFalse("\"password\"" in kotlinx.serialization.json.Json.encodeToString(session))
    val restored = server.newManager()
    restored.session = session
    restored.ensureSessionReady()
    restored.read("/private", emptyMap())
    assertEquals(
      listOf(EiosApi.MOBILE_LOGIN_PATH, "/api/security/users", "/private"),
      server.paths
    )
    assertEquals(EiosAuthPhase.READY, restored.authorization.value.phase)
  }

  @Test
  fun expiredTokenRefreshesOrWaitsForExplicitPassword() = runBlocking {
    for (refreshAccepted in listOf(true, false)) {
      val server = Fixture { request ->
        when (request.url.encodedPath) {
          "/api/refresh-token" -> if (refreshAccepted) {
            request.reply(200, TOKENS)
          } else {
            request.reply(403, "{}")
          }

          EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, TOKENS)

          "/api/security/users" -> request.reply(200, PROFILE)

          "/private" -> request.reply(200, "{}")

          else -> error("Unexpected route")
        }
      }
      server.manager.session = staleSession()
      if (refreshAccepted) {
        server.manager.ensureSessionReady()
      } else {
        assertTrue(
          runCatching {
            server.manager.ensureSessionReady()
          }.exceptionOrNull() is EiosRecoveryCodeRequired
        )
        assertEquals(listOf("/api/refresh-token"), server.paths)
        assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, server.manager.authorization.value.phase)
        assertNotNull(server.manager.reauthenticateWithPassword("fixture-password"))
      }
      server.manager.read("/private", emptyMap())
      assertEquals("/api/refresh-token", server.paths.first())
      assertEquals(
        if (refreshAccepted) {
          0
        } else {
          1
        },
        server.paths.count {
          it ==
            EiosApi.MOBILE_LOGIN_PATH
        }
      )
      assertEquals("stage8-access", server.saved.last().access)
      assertEquals(EiosAuthPhase.READY, server.manager.authorization.value.phase)
    }
  }

  @Test
  fun firstLoginWithCodeReportsWrongAndExpiredThenAllowsResend() = runBlocking {
    val responses = ArrayDeque(
      listOf(
        401 to """{"message":"invalid code"}""",
        410 to """{"message":"code expired"}""",
        200 to TOKENS
      )
    )
    val server = Fixture { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, CODE_REQUIRED)

        "/api/auth-by-code" -> responses.removeFirst().let { (status, body) ->
          request.reply(status, body)
        }

        "/api/security/users" -> request.reply(200, PROFILE)

        else -> error("Unexpected route")
      }
    }
    assertNull(server.manager.login("fixture-login", "fixture-password"))
    assertNull(server.manager.session)
    assertEquals(EiosAuthPhase.CODE_REQUIRED, server.manager.authorization.value.phase)
    assertTrue(server.saved.isEmpty())
    for (problem in listOf(EiosAuthProblem.CODE_REJECTED, EiosAuthProblem.CODE_EXPIRED)) {
      val failure = runCatching { server.manager.confirm("fixture-login", "000000") }
        .exceptionOrNull() as EiosAuthFailure
      assertEquals(problem, failure.problem)
      assertEquals(problem, server.manager.authorization.value.problem)
      assertTrue(server.saved.isEmpty())
    }
    assertNull(server.manager.login("fixture-login", "fixture-password"))
    assertEquals("stage8-access", server.manager.confirm("fixture-login", "123456").access)
    assertEquals(1, server.saved.size)
  }

  @Test
  fun postponedRecoveryPausesProtectedCallsUntilCodeIsConfirmed() = runBlocking {
    val server = Fixture { request ->
      when (request.url.encodedPath) {
        "/api/refresh-token" -> request.reply(403, "{}")
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, CODE_REQUIRED)
        "/api/auth-by-code" -> request.reply(200, TOKENS)
        "/api/security/users" -> request.reply(200, PROFILE)
        "/private" -> request.reply(200, "{}")
        else -> error("Unexpected route")
      }
    }
    val saved = staleSession()
    server.manager.session = saved
    assertTrue(
      runCatching {
        server.manager.ensureSessionReady()
      }.exceptionOrNull() is EiosRecoveryCodeRequired
    )
    assertTrue(
      runCatching {
        server.manager.read("/private", emptyMap())
      }.exceptionOrNull() is EiosRecoveryCodeRequired
    )
    assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, server.manager.authorization.value.phase)
    assertEquals(listOf("/api/refresh-token"), server.paths)
    assertEquals(0L, server.manager.authorization.value.resendSecondsRemaining)
    assertNull(server.manager.reauthenticateWithPassword("fixture-password"))
    assertEquals(EiosAuthPhase.CODE_REQUIRED, server.manager.authorization.value.phase)
    assertEquals(listOf("/api/refresh-token", EiosApi.MOBILE_LOGIN_PATH), server.paths)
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
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, CODE_REQUIRED)
        else -> error("Unexpected route")
      }
    }
    val manager = server.manager
    manager.session = staleSession()
    assertTrue(
      runCatching {
        manager.ensureSessionReady()
      }.exceptionOrNull() is EiosRecoveryCodeRequired
    )
    assertNull(manager.reauthenticateWithPassword("fixture-password"))
    assertEquals(300L, manager.authorization.value.resendSecondsRemaining)
    clock += 4.minutes
    assertEquals(60L, manager.authorization.value.resendSecondsRemaining)
    assertNull(manager.reauthenticateWithPassword("fixture-password"))
    assertEquals(1, server.paths.count { it == EiosApi.MOBILE_LOGIN_PATH })
    clock += 1.minutes
    assertEquals(0L, manager.authorization.value.resendSecondsRemaining)
    assertNull(manager.reauthenticateWithPassword("fixture-password"))
    assertEquals(2, server.paths.count { it == EiosApi.MOBILE_LOGIN_PATH })
    assertEquals(300L, manager.authorization.value.resendSecondsRemaining)
  }

  @Test
  fun rejectedPasswordStopsAutomaticAttemptsAcrossRestartsAndReauthenticationCanRequireCode() =
    runBlocking {
      var first = true
      val server = Fixture { request ->
        when (request.url.encodedPath) {
          "/api/refresh-token" -> request.reply(403, "{}")

          EiosApi.MOBILE_LOGIN_PATH -> if (first) {
            request.reply(401, """{"message":"invalid password"}""")
          } else {
            request.reply(200, CODE_REQUIRED)
          }

          "/api/auth-by-code" -> request.reply(200, TOKENS)

          "/api/security/users" -> request.reply(200, PROFILE)

          else -> error("Unexpected route")
        }
      }
      server.manager.session = staleSession()
      assertTrue(
        runCatching {
          server.manager.ensureSessionReady()
        }.exceptionOrNull() is EiosRecoveryCodeRequired
      )
      val failure = runCatching {
        server.manager.reauthenticateWithPassword("fixture-password")
      }.exceptionOrNull() as EiosAuthFailure
      assertEquals(EiosAuthProblem.PASSWORD_REJECTED, failure.problem)
      val persisted = server.saved.single()
      assertTrue(persisted.passwordRejected)
      val restored = server.newManager()
      restored.session = persisted
      assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, restored.authorization.value.phase)
      repeat(2) {
        assertTrue(
          runCatching {
            restored.ensureSessionReady()
          }.exceptionOrNull() is EiosAuthFailure
        )
      }
      assertEquals(listOf("/api/refresh-token", EiosApi.MOBILE_LOGIN_PATH), server.paths)
      first = false
      assertNull(restored.reauthenticateWithPassword("replacement-password"))
      val renewed = restored.confirmRecovery("123456")
      assertFalse("\"password\"" in kotlinx.serialization.json.Json.encodeToString(renewed))
      assertFalse(renewed.passwordRejected)
      assertEquals(EiosAuthPhase.READY, restored.authorization.value.phase)
    }

  @Test
  fun passwordRequiredSessionBlocksProtectedRequestsAndRepeatedRenewal() = runBlocking {
    val server = Fixture { request ->
      when (request.url.encodedPath) {
        "/api/refresh-token" -> request.reply(403, "{}")

        EiosApi.MOBILE_LOGIN_PATH -> request.reply(
          401,
          """{"message":"invalid password"}"""
        )

        else -> error("Protected request must not be sent")
      }
    }
    server.manager.session = staleSession()
    assertTrue(
      runCatching {
        server.manager.ensureSessionReady()
      }.exceptionOrNull() is EiosRecoveryCodeRequired
    )
    val rejected = runCatching { server.manager.reauthenticateWithPassword("fixture-password") }
    assertTrue(rejected.exceptionOrNull() is EiosAuthFailure)

    val passwordRequired = server.saved.single()
    assertTrue(passwordRequired.passwordRejected)
    assertNotNull(passwordRequired.access)
    assertNotNull(passwordRequired.refresh)
    val restored = server.newManager().apply { session = passwordRequired }
    assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, restored.authorization.value.phase)

    repeat(2) {
      val failure = runCatching {
        restored.read("/private", emptyMap())
      }.exceptionOrNull() as EiosAuthFailure
      assertEquals(EiosAuthProblem.PASSWORD_REJECTED, failure.problem)
      assertTrue(
        runCatching {
          restored.ensureSessionReady()
        }.exceptionOrNull() is EiosAuthFailure
      )
    }

    assertEquals(listOf("/api/refresh-token", EiosApi.MOBILE_LOGIN_PATH), server.paths)
    assertEquals(passwordRequired.access, restored.session?.access)
    assertEquals(passwordRequired.refresh, restored.session?.refresh)
    assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, restored.authorization.value.phase)
  }

  @Test
  fun offlineAndServerFailureDuringFallbackKeepOriginalSession() = runBlocking {
    for (offline in listOf(true, false)) {
      val server = Fixture(offline = offline) { request ->
        if (request.url.encodedPath == "/api/refresh-token") {
          request.reply(403, "{}")
        } else if (offline) {
          throw IOException("nonpublic fixture details")
        } else {
          request.reply(503, "{}")
        }
      }
      val saved = staleSession()
      server.manager.session = saved
      assertTrue(
        runCatching {
          server.manager.ensureSessionReady()
        }.exceptionOrNull() is EiosRecoveryCodeRequired
      )
      val failure = runCatching {
        server.manager.reauthenticateWithPassword("fixture-password")
      }.exceptionOrNull() as EiosAuthFailure
      assertEquals(
        if (offline) {
          EiosAuthProblem.OFFLINE
        } else {
          EiosAuthProblem.SERVICE_UNAVAILABLE
        },
        failure.problem
      )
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
    server.manager.session = Session("fixture-login", "old", null, null, AccountType.STUDENT)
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

  @Test
  fun twoFactorConfirmAndResendEnforceChallengeOwnershipLoginBindingAndCooldown() = runBlocking {
    val clock = TestTimeSource()
    val server = Fixture(clock = clock) { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, CODE_REQUIRED)
        "/api/auth-by-code" -> request.reply(200, TOKENS)
        "/api/security/users" -> request.reply(200, PROFILE)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }

    // Confirm and resend without an active challenge fail locally with zero network requests.
    val missingConfirm = runCatching {
      server.manager.confirm("alice", "123456")
    }.exceptionOrNull()
    assertEquals(EiosAuthProblem.CHALLENGE_MISSING, (missingConfirm as EiosAuthFailure).problem)
    val missingResend = runCatching {
      server.manager.resendCode("alice", "pw")
    }.exceptionOrNull()
    assertEquals(EiosAuthProblem.CHALLENGE_MISSING, (missingResend as EiosAuthFailure).problem)
    assertTrue(server.paths.isEmpty())

    // Start challenge for "alice"; mismatched login "bob" must fail locally without hitting server.
    assertNull(server.manager.login("alice", "pw"))
    assertEquals(1, server.paths.size)
    val wrongLoginConfirm = runCatching {
      server.manager.confirm("bob", "123456")
    }.exceptionOrNull()
    assertEquals(EiosAuthProblem.CHALLENGE_MISSING, (wrongLoginConfirm as EiosAuthFailure).problem)
    val wrongLoginResend = runCatching {
      server.manager.resendCode("bob", "pw")
    }.exceptionOrNull()
    assertEquals(EiosAuthProblem.CHALLENGE_MISSING, (wrongLoginResend as EiosAuthFailure).problem)
    assertEquals(1, server.paths.size)

    // Resend within 5-minute cooldown is ignored by owner without network call.
    assertNull(server.manager.resendCode("alice", "pw"))
    assertEquals(1, server.paths.size)

    // After 5 minutes, resend sends a new login request and restarts cooldown.
    clock += 5.minutes
    assertNull(server.manager.resendCode("alice", "pw"))
    assertEquals(2, server.paths.count { it == EiosApi.MOBILE_LOGIN_PATH })
    assertEquals(300L, server.manager.authorization.value.resendSecondsRemaining)

    val confirmed = server.manager.confirm("alice", "123456")
    assertEquals("alice", confirmed.login)
  }

  @Test
  fun twoFactorErrorsSeparateForbiddenInvalidSchemaAndUnknown401FromCodeRejected() = runBlocking {
    val responses = ArrayDeque(
      listOf(
        403 to """{"message":"access denied"}""",
        200 to """{"success":true}""",
        401 to """{"message":"unrecognized"}""",
        200 to """{"twoFactorAuthEnabled":true}""",
      ),
    )
    val server = Fixture { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, CODE_REQUIRED)
        "/api/auth-by-code" -> responses.removeFirst().let { (s, b) -> request.reply(s, b) }
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    assertNull(server.manager.login("fixture-login", "pw"))

    val forbidden = runCatching {
      server.manager.confirm("fixture-login", "111111")
    }.exceptionOrNull()
    assertTrue(forbidden is EiosError && forbidden !is EiosAuthFailure)
    assertEquals(403, (forbidden as EiosError).http?.status)

    val missingToken = runCatching {
      server.manager.confirm("fixture-login", "222222")
    }.exceptionOrNull()
    assertTrue(
      "Missing accessToken must be EiosInvalidResponse",
      missingToken is EiosInvalidResponse,
    )

    val unknown401 = runCatching {
      server.manager.confirm("fixture-login", "333333")
    }.exceptionOrNull()
    assertTrue(unknown401 is EiosError && unknown401 !is EiosAuthFailure)
    assertEquals(401, (unknown401 as EiosError).http?.status)

    val nestedChallenge = runCatching {
      server.manager.confirm("fixture-login", "444444")
    }.exceptionOrNull()
    assertTrue(nestedChallenge is EiosInvalidResponse)
  }

  @Test
  fun recoveryKeepsSessionOnUnknown401RejectsConflictingUserIdAndAllowsCancellingChallenge() =
    runBlocking {
      var loginMode = 0
      val server = Fixture { request ->
        when (request.url.encodedPath) {
          "/api/refresh-token" -> request.reply(403, "{}")

          EiosApi.MOBILE_LOGIN_PATH -> when (loginMode) {
            0 -> request.reply(401, "{}")

            1 -> request.reply(200, CODE_REQUIRED)

            2 -> request.reply(
              200,
              """{"accessToken":"new-a","refreshToken":"new-r","userInfo":{"id":2002,"userType":"обучающийся"}}""",
            )

            else -> request.reply(
              200,
              """{"accessToken":"ok-a","refreshToken":"ok-r","userInfo":{"id":1001,"userType":"обучающийся"}}""",
            )
          }

          "/api/security/users" -> request.reply(200, PROFILE)

          else -> error("Unexpected route: ${request.url.encodedPath}")
        }
      }
      val stored = Session(
        login = "fixture-login",
        access = "e30.eyJleHAiOjF9.signature",
        refresh = "old-refresh",
        teacherName = null,
        accountType = AccountType.STUDENT,
        userId = 1001L,
      )
      server.manager.session = stored
      assertTrue(
        runCatching { server.manager.ensureSessionReady() }.exceptionOrNull()
          is EiosRecoveryCodeRequired,
      )

      // Unconfirmed 401 {} must NOT flip passwordRejected=true.
      val unknownFailure = runCatching {
        server.manager.reauthenticateWithPassword("fixture-password")
      }.exceptionOrNull()
      assertTrue(unknownFailure is EiosError && unknownFailure !is EiosAuthFailure)
      assertFalse(server.manager.session!!.passwordRejected)
      assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, server.manager.authorization.value.phase)
      assertTrue(server.saved.isEmpty())

      // Active RecoveryChallenge can be cancelled cleanly back to PASSWORD_REQUIRED.
      loginMode = 1
      assertNull(server.manager.reauthenticateWithPassword("fixture-password"))
      assertEquals(EiosAuthPhase.CODE_REQUIRED, server.manager.authorization.value.phase)
      server.manager.cancelRecoveryChallenge()
      assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, server.manager.authorization.value.phase)
      assertSame(stored, server.manager.session)

      // Conflicting confirmed server userId (1001 vs 2002) must block recovery merge.
      loginMode = 2
      val conflict = runCatching {
        server.manager.reauthenticateWithPassword("fixture-password")
      }.exceptionOrNull()
      assertTrue(conflict is EiosSessionUnavailable)
      assertEquals(1001L, server.manager.session?.userId)
      assertTrue(server.saved.isEmpty())

      // Matching userId (1001 == 1001) completes recovery cleanly.
      loginMode = 3
      val recovered = checkNotNull(server.manager.reauthenticateWithPassword("fixture-password"))
      assertEquals(1001L, recovered.userId)
      assertEquals("ok-a", recovered.access)
      assertEquals(EiosAuthPhase.READY, server.manager.authorization.value.phase)
    }

  private inner class Fixture(
    offline: Boolean = false,
    private val clock: TimeSource = TimeSource.Monotonic,
    reply: (Request) -> Response
  ) {
    val paths = CopyOnWriteArrayList<String>()
    val saved = CopyOnWriteArrayList<Session>()
    private val api = testApi("https://stage8.example.test/", "test", offline) { request ->
      paths += request.url.encodedPath
      reply(request)
    }
    val manager = newManager()

    fun newManager() = EiosSessionManager(api, clock) { saved += it }
  }

  private companion object {
    const val TOKENS = """{"accessToken":"stage8-access","refreshToken":"stage8-refresh"}"""
    const val PROFILE = """{"userType":"обучающийся"}"""
    const val CODE_REQUIRED = """{"twoFactorAuthEnabled":true}"""

    fun staleSession() = Session(
      "fixture-login",
      "e30.eyJleHAiOjF9.signature",
      "old-refresh",
      null,
      AccountType.STUDENT,
    )
  }
}
