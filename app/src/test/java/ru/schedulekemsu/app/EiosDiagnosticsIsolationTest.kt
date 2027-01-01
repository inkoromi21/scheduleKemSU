package ru.schedulekemsu.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.EiosAuthPhase

internal class EiosDiagnosticsIsolationTest : EiosApiTestSupport() {
  private val profile = "/api/person-area-user-info"
  private val schedule = "/api/schedule/integration/shedule"
  private val session = Session(
    "test",
    "a",
    "r",
    null,
    cookies = listOf(
      "accessToken=a; Path=/; Secure",
      "refreshToken=r; Path=/; Secure"
    )
  )
  private val paths = mutableListOf<String>()
  private var attempts = 0

  private fun failingLoggerApi(response: Response) = testApi(
    browser = true,
    diagnosticLog = { _, _ ->
      attempts++
      error("Diagnostic sink unavailable")
    }
  ) { request ->
    paths += request.url.encodedPath
    response
  }

  @Test
  fun successfulProfileKeepsRoleAndPersistsCookiesOnce() = runBlocking {
    val api = failingLoggerApi(
      Response(
        200,
        """{"success":true,"userInfo":{"userType":"обучающийся"}}""",
        setCookies = listOf("marker=saved; Path=/; Secure; HttpOnly")
      )
    )
    val saved = mutableListOf<Session>()
    val manager = EiosSessionManager(api) { saved += it }
    manager.session = session

    val body = manager.read(profile, emptyMap())

    assertEquals(true, body.flag("success"))
    assertEquals(AccountType.STUDENT, manager.session?.role)
    assertTrue(saved.single().cookies.any { it.startsWith("marker=saved;") })
    assertEquals(EiosAuthPhase.READY, manager.authorization.value.phase)
    assertEquals(listOf(profile), paths)
    assertEquals(1, attempts)
  }

  @Test
  fun forbiddenRetainsHttpStatusAndStopsReads() = runBlocking {
    assertDenied(403, """{"success":false}""")
  }

  @Test
  fun jsonDenialStopsReadsEvenWithHttpOk() = runBlocking {
    assertDenied(200, """{"success":false,"message":"Нет доступа"}""")
  }

  @Test
  fun unauthorizedWithoutExpiryDoesNotRefresh() = runBlocking {
    assertDenied(401, """{"message":"Unauthorized"}""")
  }

  private suspend fun assertDenied(status: Int, body: String) {
    val manager = EiosSessionManager(failingLoggerApi(Response(status, body))) {}
    manager.session = session
    repeat(2) {
      val failure = runCatching { manager.read(schedule, emptyMap()) }.exceptionOrNull()
      assertTrue(failure is EiosSessionUnavailable)
      assertFalse(failure is EiosTransientFailure)
      assertEquals(status, (failure as EiosSessionUnavailable).http?.status)
    }
    assertFalse(manager.authorization.value.phase.waitsForUser)
    assertEquals(listOf(schedule), paths)
    assertEquals(1, attempts)
  }

  @Test
  fun expiredUnauthorizedRemainsAvailableToSessionManager() = runBlocking {
    val api = failingLoggerApi(Response(401, """{"message":"jwt expired"}"""))
    val transport = api.SessionTransport(session.cookies)
    val reply = transport.send(schedule, token = session.access)
    assertEquals(401, reply.status)
    assertEquals("jwt expired", reply.body?.text("message"))
    assertNull(transport.denial)
    assertEquals(listOf(schedule), paths)
    assertEquals(1, attempts)
  }

  @Test
  fun cancellationIsNotSwallowedOrClassifiedAsTransportFailure() = runBlocking {
    val api = testApi(
      browser = true,
      diagnosticLog = { _, _ ->
        throw CancellationException("cancelled")
      }
    ) {
      paths += it.url.encodedPath
      Response(200, "{}")
    }
    val transport = api.SessionTransport(session.cookies)
    val failure = runCatching {
      transport.send(profile, token = session.access)
    }.exceptionOrNull()
    assertTrue(failure is CancellationException)
    assertEquals(listOf(profile), paths)
  }
}
