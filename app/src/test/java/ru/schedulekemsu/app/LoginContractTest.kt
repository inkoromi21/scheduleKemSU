package ru.schedulekemsu.app

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.domain.model.EiosAuthProblem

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
          assertEquals(
            "application/json",
            request.header("Content-Type")?.substringBefore(';')
          )
          assertTrue(request.url.encodedQuery.isEmpty())
          assertNull(request.header("Cookie"))
          assertNull(request.header("x-access-token"))
          val payload = Json.parseToJsonElement(
            checkNotNull(request.body).decodeToString()
          ).jsonObject
          assertEquals(setOf("login", "password", "lifetime"), payload.keys)
          assertEquals(JsonPrimitive("3m"), payload["lifetime"])
          request.reply(
            200,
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
          assertEquals(
            setOf("accessToken=fixture-a", "refreshToken=fixture-r"),
            request.header("Cookie")?.split("; ")?.toSet()
          )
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
    assertTrue(
      session.cookies.all {
        it.contains("secure", true) && it.contains("httponly", true) &&
          it.contains("samesite=strict", true)
      }
    )
    api.SessionTransport(
      session.cookies
    ).send("/api/person-area-user-info", token = session.access)
    assertEquals(
      listOf(endpoint, "/api/person-area-user-info", "/api/person-area-user-info"),
      paths
    )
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
    assertNull(manager.reauthenticateWithPassword("fixture"))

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
    val manager = EiosSessionManager(
      testApi(browser = true) {
        paths += it.url.encodedPath
        Response(403, "", contentType = "text/plain")
      }
    ) { fail("Unexpected session") }
    val error = runCatching { manager.login("fixture", "fixture") }.exceptionOrNull()
    assertEquals(403, (error as EiosError).http?.status)
    assertEquals(listOf(endpoint), paths)
    assertNull(manager.session)
  }

  @Test
  fun negativeSuccessCannotCreateSessionEvenWithTokenFields() = runBlocking {
    val paths = mutableListOf<String>()
    val manager = EiosSessionManager(
      testApi(browser = true) {
        paths += it.url.encodedPath
        it.reply(
          200,
          """{"success":false,"userInfo":{},"accessToken":"fixture-a","refreshToken":"fixture-r"}"""
        )
      }
    ) { fail("Unexpected session") }
    assertTrue(
      runCatching {
        manager.login("fixture", "fixture")
      }.exceptionOrNull() is EiosError
    )
    assertEquals(listOf(endpoint), paths)
    assertNull(manager.session)
  }

  @Test
  fun classifiesConfirmedCredentialRejectionSeparatelyFromUnknown401And403() = runBlocking {
    val confirmedBody =
      """{"success":false,"message":"Некорректный логин/пароль пользователя!",""" +
        """"error":"Некорректный логин/пароль пользователя!"}"""
    val confirmedApi = testApi(browser = true) { it.reply(401, confirmedBody) }
    val confirmedFailure = runCatching {
      EiosSessionManager(confirmedApi) {}.login("fixture", "wrong")
    }.exceptionOrNull()
    assertTrue(confirmedFailure is EiosAuthFailure)
    assertEquals(EiosAuthProblem.PASSWORD_REJECTED, (confirmedFailure as EiosAuthFailure).problem)
    assertEquals(401, confirmedFailure.http?.status)
    assertFalse(confirmedFailure.message.orEmpty().contains("Некорректный логин/пароль"))

    for (unknownBody in listOf("{}", """{"message":"session locked"}""")) {
      val unknownApi = testApi(browser = true) { it.reply(401, unknownBody) }
      val error = runCatching {
        EiosSessionManager(unknownApi) {}.login("fixture", "wrong")
      }.exceptionOrNull()
      assertTrue("Expected non-password EiosError for $unknownBody", error is EiosError)
      assertFalse("Unknown 401 must not be PASSWORD_REJECTED", error is EiosAuthFailure)
      assertEquals(401, (error as EiosError).http?.status)
      val mapped = error.failureFor(FailedOperation.AUTH, cached = false, EiosAuthPhase.SIGNED_OUT)
      assertEquals(NetworkFailureKind.UNAUTHORIZED, mapped.category)
      assertEquals("ЭИОС не подтвердила авторизацию.", mapped.message)
    }

    val forbiddenApi = testApi(browser = true) {
      it.reply(403, """{"success":false,"message":"Некорректный логин/пароль пользователя!"}""")
    }
    val forbidden = runCatching {
      EiosSessionManager(forbiddenApi) {}.login("fixture", "wrong")
    }.exceptionOrNull()
    assertTrue(forbidden is EiosError && forbidden !is EiosAuthFailure)
    assertEquals(403, (forbidden as EiosError).http?.status)
  }

  @Test
  fun rejectsContradictoryMalformedAndIncompleteAuthEnvelopes() = runBlocking {
    val authCookies = listOf(
      "accessToken=fixture-a; Path=/; Secure; HttpOnly",
      "refreshToken=fixture-r; Path=/; Secure; HttpOnly",
    )
    // success=false with twoFactorAuthEnabled=true must reject, never open 2FA.
    val conflictFailure = runCatching {
      val manager = EiosSessionManager(
        testApi(browser = true) {
          it.reply(200, """{"success":false,"twoFactorAuthEnabled":true}""")
        },
      ) {}
      manager.login("fixture", "pw")
    }.exceptionOrNull()
    assertTrue(conflictFailure is EiosError)

    val invalidPayloads = listOf(
      """{"success":"true","accessToken":"fixture-a","refreshToken":"fixture-r"}""",
      """{"twoFactorAuthEnabled":"true"}""",
      """{"twoFactorAuthEnabled":true,"accessToken":"fixture-a"}""",
      """{"success":true,"userInfo":"broken","accessToken":"fixture-a","refreshToken":"fixture-r"}""",
      """{"success":true,"accessToken":123,"refreshToken":"fixture-r"}""",
      """{"success":true}""",
      """{"success":true,"accessToken":"fixture-a"}""",
    )
    for (payload in invalidPayloads) {
      val manager = EiosSessionManager(
        testApi(browser = true) { it.reply(200, payload, setCookies = authCookies) },
      ) {}
      val failure = runCatching { manager.login("fixture", "pw") }.exceptionOrNull()
      assertTrue(
        "Expected EiosInvalidResponse for $payload, got $failure",
        failure is EiosInvalidResponse,
      )
      assertNull(manager.session)
      assertEquals(EiosAuthPhase.SIGNED_OUT, manager.authorization.value.phase)
    }

    // Mismatched refreshToken cookie must reject login before any profile read.
    val mismatchApi = testApi(browser = true) {
      it.reply(
        200,
        """{"success":true,"accessToken":"fixture-a","refreshToken":"fixture-r"}""",
        setCookies = listOf(
          "accessToken=fixture-a; Path=/; Secure; HttpOnly",
          "refreshToken=other-r; Path=/; Secure; HttpOnly",
        ),
      )
    }
    assertTrue(
      runCatching {
        EiosSessionManager(mismatchApi) {}.login("fixture", "pw")
      }.exceptionOrNull() is EiosInvalidResponse,
    )
  }

  @Test
  fun loginSurvivesCorruptedOptionalProfileButPreservesProfile403Denial() = runBlocking {
    val authCookies = listOf(
      "accessToken=fixture-a; Path=/; Secure; HttpOnly",
      "refreshToken=fixture-r; Path=/; Secure; HttpOnly",
    )
    val confirmedAuth =
      """{"success":true,"userInfo":{"id":51234,"userType":"обучающийся"},""" +
        """"accessToken":"fixture-a","refreshToken":"fixture-r"}"""

    val corruptProfileApi = testApi(browser = true) { request ->
      when (request.url.encodedPath) {
        endpoint -> request.reply(200, confirmedAuth, setCookies = authCookies)
        "/api/person-area-user-info" -> Response(200, "not-json", contentType = "text/plain")
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val okManager = EiosSessionManager(corruptProfileApi) {}
    val signedIn = checkNotNull(okManager.login("fixture", "pw"))
    assertEquals(AccountType.STUDENT, signedIn.role)
    assertEquals(51_234L, signedIn.userId)
    assertEquals(EiosAuthPhase.READY, okManager.authorization.value.phase)

    val deniedProfileApi = testApi(browser = true) { request ->
      when (request.url.encodedPath) {
        endpoint -> request.reply(200, confirmedAuth, setCookies = authCookies)
        "/api/person-area-user-info" -> request.reply(403, """{"success":false}""")
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val deniedManager = EiosSessionManager(deniedProfileApi) {}
    val denial = runCatching { deniedManager.login("fixture", "pw") }.exceptionOrNull()
    assertTrue(denial is EiosError)
    assertEquals(403, (denial as EiosError).http?.status)
    assertNull(deniedManager.session)
  }
}
