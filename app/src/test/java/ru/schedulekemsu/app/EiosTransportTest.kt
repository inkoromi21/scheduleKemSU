package ru.schedulekemsu.app

import io.ktor.utils.io.ByteChannel
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.domain.model.AccountType

internal class EiosTransportTest : EiosApiTestSupport() {
  private val session =
    Session("student", "old", "refresh", null, accountType = AccountType.STUDENT)

  // Bound cause reads so a regression fails deterministically instead of hanging the test worker.
  private fun cyclicFailure(): IOException {
    val first = object : IOException() {
      private var reads = 0
      override val cause: Throwable?
        get() {
          check(++reads <= 128) { "Cause cycle did not terminate" }
          return super.cause
        }
    }
    first.initCause(IOException(first))
    return first
  }

  @Test
  fun cyclicTransportCauseTerminatesWithoutChangingClassification() = runBlocking {
    val failure = cyclicFailure()
    val transport = testApi { throw failure }.SessionTransport()
    val error = runCatching { transport.send("/data", allowRetry = false) }.exceptionOrNull()
    assertTrue(error is EiosTransientFailure)
    assertSame(failure, error?.cause)
  }

  @Test
  fun cyclicPhotoCauseRemainsAnIoFailure() = runBlocking {
    val failure = cyclicFailure()
    val api = testApi { throw failure }
    val error = runCatching { api.photo("/photo", "fixture", true) }.exceptionOrNull()
    assertSame(failure, error)
  }

  @Test
  fun deepTransportCausesRetainInvalidResponseAndTlsPriority() = runBlocking {
    fun deep(cause: Throwable): Throwable = (1..48).fold(cause) { nested, _ -> IOException(nested) }
    suspend fun mapped(cause: Throwable): Throwable? {
      val transport = testApi { throw deep(cause) }.SessionTransport()
      return runCatching { transport.send("/data", allowRetry = false) }.exceptionOrNull()
    }
    assertTrue(mapped(SSLHandshakeException("fixture")) is EiosConnectionSecurityFailure)
    val invalid = EiosInvalidResponse().apply { initCause(SSLHandshakeException("fixture")) }
    assertTrue(mapped(invalid) is EiosInvalidResponse)
  }

  @Test
  fun concurrentExpiredRequestsShareOneRefreshAndBothFinish() = runBlocking {
    withTimeout(5_000) {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val requests = mutableListOf<String>()
      val api = testApi {
        val path = it.url.encodedPath
        val token = it.header("x-access-token")
        requests += "$path $token"
        when {
          path == "/api/refresh-token" -> it.reply(
            200,
            """{"accessToken":"new","refreshToken":"next"}"""
          )

          token == "old" -> {
            if (path == "/slow") {
              started.complete(Unit)
              release.await()
            }
            it.reply(401, """{"message":"jwt expired"}""")
          }

          else -> it.reply(200, """{"success":true}""")
        }
      }
      val manager = EiosSessionManager(api) {}
      manager.session = session
      val slow = async { manager.read("/slow", emptyMap()) }
      started.await()
      val fast = manager.read("/fast", emptyMap())
      release.complete(Unit)
      assertEquals(fast, slow.await())
      assertEquals(
        listOf("/slow old", "/fast old", "/api/refresh-token old", "/fast new", "/slow new"),
        requests
      )
    }
  }

  @Test
  fun jsonMediaTypesAreCaseInsensitiveAndArraysKeepTheirWrapper() = runBlocking {
    for (type in listOf("Application/JSON", "Text/Json", "application/problem+JSON")) {
      val transport = testApi {
        Response(200, """["тест"]""", contentType = type)
      }.SessionTransport()
      assertEquals(
        type,
        Json.parseToJsonElement("""{"result":["тест"]}"""),
        transport.send("/data").body
      )
    }
  }

  @Test
  fun utf8BomDoesNotHideExpiredTokenMessage() = runBlocking {
    val transport = testApi {
      it.reply(401, "\uFEFF" + """{"message":"jwt expired"}""")
    }.SessionTransport()
    assertEquals(
      Json.parseToJsonElement("""{"message":"jwt expired"}"""),
      transport.send("/data").body
    )
  }

  @Test
  fun malformedContentTypeDoesNotMaskHttpStatusOrRetryAfter() = runBlocking {
    val api = testApi { Response(429, "busy", contentType = "invalid", retryAfter = "15") }
    val manager = EiosSessionManager(api) {}
    manager.session = session
    val error = runCatching { manager.read("/data", emptyMap()) }.exceptionOrNull()
    assertEquals("15", (error as EiosTransientFailure).retryAfter)
  }

  @Test
  fun nonJsonErrorDoesNotWaitForBodyOrLoseStatus() = runBlocking {
    val content = ByteChannel()
    val transport = testApi {
      Response(403, "", contentType = "text/html", channel = content)
    }.SessionTransport()
    val reply = withTimeout(5_000) { transport.send("/data") }
    assertEquals(403, reply.status)
    assertNull(reply.body)
    assertTrue(content.isClosedForRead)
  }

  @Test
  fun onlySafeTimeoutsRepeatAndLongPausesPreserveHeaders() = runBlocking {
    for (status in listOf(408, 429, 500, 503, 599)) {
      var count = 0
      val api = testApi {
        count++
        Response(status, "{}", retryAfter = "0")
      }
      val graph = scheduleRepositoryTestGraph(api)
      graph.authRepository.session = session
      val error = runCatching {
        graph.directoryRepository.catalog(Catalog.FACULTIES)
      }.exceptionOrNull()
      assertEquals("0", (error as EiosTransientFailure).retryAfter)
      assertEquals(
        "HTTP $status",
        if (status == 408) {
          2
        } else {
          1
        },
        count
      )
    }
    for (pause in listOf("11", "Thu, 01 Jan 2099 00:00:00 GMT")) {
      var count = 0
      val api = testApi {
        count++
        Response(429, "{}", retryAfter = pause)
      }
      val graph = scheduleRepositoryTestGraph(api)
      graph.authRepository.session = session
      val error = runCatching {
        graph.directoryRepository.catalog(Catalog.FACULTIES)
      }.exceptionOrNull()
      assertEquals(pause, (error as EiosTransientFailure).retryAfter)
      assertEquals(1, count)
    }
  }

  @Test
  fun forbiddenAndMissingCatalogDoNotRetryOrRenew() = runBlocking {
    for (status in listOf(403, 404)) {
      var count = 0
      val api = testApi {
        count++
        it.reply(status, """{"message":"jwt expired"}""")
      }
      val graph = scheduleRepositoryTestGraph(api)
      graph.authRepository.session = session
      val error = runCatching {
        graph.directoryRepository.catalog(Catalog.FACULTIES)
      }.exceptionOrNull()
      if (status == 404) {
        assertEquals(404, (error as EiosHttpFailure).status)
      } else {
        assertEquals("ЭИОС вернула ошибку расписания (HTTP 403).", error?.message)
      }
      assertEquals(1, count)
      assertSame(session, graph.authRepository.session)
    }
  }

  @Test
  fun wrappedTlsFailureIsTerminalEvenOfflineAndTimeoutIsTransient() = runBlocking {
    var count = 0
    val api = testApi(offline = true) {
      count++
      throw IOException("connection", SSLHandshakeException("handshake"))
    }
    val graph = scheduleRepositoryTestGraph(api)
    graph.authRepository.session = session
    val failure = runCatching {
      graph.directoryRepository.catalog(Catalog.FACULTIES)
    }.exceptionOrNull()
    assertTrue(failure is EiosConnectionSecurityFailure)
    assertEquals(1, count)
    val transport = testApi {
      count++
      throw SocketTimeoutException()
    }.SessionTransport()
    assertTrue(runCatching { transport.send("/data") }.exceptionOrNull() is EiosTransientFailure)
    assertEquals(3, count) // one TLS failure and two timed-out GETs
  }

  @Test
  fun cancellingCatalogReadDoesNotRetryOrInvalidateSession() = runBlocking {
    withTimeout(5_000) {
      val started = CompletableDeferred<Unit>()
      var count = 0
      val api = testApi {
        if (++count == 1) {
          started.complete(Unit)
          awaitCancellation()
        }
        it.reply(200, """{"result":[]}""")
      }
      val graph = scheduleRepositoryTestGraph(api)
      graph.authRepository.session = session
      val read = async { graph.directoryRepository.catalog(Catalog.FACULTIES) }
      started.await()
      read.cancel()
      assertTrue(runCatching { read.await() }.exceptionOrNull() is CancellationException)
      assertSame(session, graph.authRepository.session)
      assertTrue(graph.directoryRepository.catalog(Catalog.FACULTIES).isEmpty())
      assertEquals(2, count)
    }
  }

  @Test
  fun protectedRedirectsRejectDowngradePortChangesAndLoops() = runBlocking {
    for (target in listOf(
      "http://example.test/data",
      "https://example.test:444/data",
      "/loop"
    )) {
      var count = 0
      val transport = testApi {
        count++
        it.reply(307, "", target)
      }.SessionTransport()
      val error = runCatching { transport.send("/data", token = "token") }.exceptionOrNull()
      assertTrue(error is EiosConnectionSecurityFailure)
      assertEquals(
        if (target == "/loop") {
          6
        } else {
          1
        },
        count
      )
    }
  }
}
