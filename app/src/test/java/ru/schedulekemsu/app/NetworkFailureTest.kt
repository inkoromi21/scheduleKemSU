package ru.schedulekemsu.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStoreException
import javax.crypto.AEADBadTagException
import javax.net.ssl.SSLHandshakeException
import kotlinx.serialization.SerializationException

internal class NetworkFailureTest : EiosApiTestSupport() {
    private fun manager(response: (Request) -> Response) =
        EiosSessionManager(testApi { response(it) }) {}.apply {
            session = Session("student", "old", "refresh", null, accountType = AccountType.STUDENT)
        }

    private suspend fun failure(block: suspend () -> Unit): Exception {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return error
        }
        error("Expected the operation to fail")
    }

    @Test
    fun protectedReadsPreserveStatusAndOriginalRetryAfter() = runBlocking {
        val cases = mapOf(
            401 to NetworkFailureKind.UNAUTHORIZED,
            403 to NetworkFailureKind.FORBIDDEN,
            404 to NetworkFailureKind.NOT_FOUND,
            408 to NetworkFailureKind.REQUEST_TIMEOUT,
            429 to NetworkFailureKind.RATE_LIMITED,
            500 to NetworkFailureKind.SERVER,
            503 to NetworkFailureKind.SERVER,
            599 to NetworkFailureKind.SERVER,
            422 to NetworkFailureKind.OTHER_HTTP
        )
        for ((status, expected) in cases) {
            val manager = manager { Response(status, "{}", retryAfter = "3600") }
            val error = failure { manager.read("/data", emptyMap()) }
            val result = NetworkFailure.classify(error)
            assertEquals(expected, result.kind)
            assertEquals(status, result.http?.status)
            assertEquals("3600", result.http?.retryAfter)
            if (status == 429) assertEquals("3600", (error as EiosTransientFailure).retryAfter)
            if (status == 404) assertEquals(404, (error as EiosHttpFailure).status)
        }
    }

  @Test
  fun longPausePreservesTheOriginalResponse() = runBlocking {
    var calls = 0
    val api = testApi {
      calls++
      Response(429, "{}", retryAfter = "3600")
    }
    val graph = scheduleRepositoryTestGraph(api)
    graph.authRepository.session = Session(
      login = "student",
      access = "old",
      refresh = "refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    val error = failure { graph.directoryRepository.catalog(Catalog.FACULTIES) }
    assertEquals(1, calls)
    assertTrue(error is EiosTransientFailure)
    val result = NetworkFailure.classify(error)
    assertEquals(NetworkFailureKind.RATE_LIMITED, result.kind)
    assertEquals("3600", result.http?.retryAfter)
  }

    @Test
    fun loginKeepsAuthProblemAndHttpDate() = runBlocking {
        val date = "Thu, 01 Jan 2099 00:00:00 GMT"
        val api = testApi { Response(429, "busy", contentType = "text/plain", retryAfter = date) }
        val error = failure { EiosSessionManager(api) {}.login("test", "test") }
        val result = NetworkFailure.classify(error)
        assertEquals(EiosAuthProblem.SERVICE_UNAVAILABLE, (error as EiosAuthFailure).problem)
        assertEquals(error.problem, result.authProblem)
        assertEquals(NetworkFailureKind.RATE_LIMITED, result.kind)
        assertEquals(date, result.http?.retryAfter)
    }

    @Test
    fun refreshFailureKeepsZeroRetryAfter() = runBlocking {
        val manager = manager {
            if (it.url.encodedPath == "/api/refresh-token") Response(503, "{}", retryAfter = "0")
            else Response(401, """{"message":"jwt expired"}""")
        }
        val error = failure { manager.read("/data", emptyMap()) }
        val result = NetworkFailure.classify(error)
        assertEquals(NetworkFailureKind.SERVER, result.kind)
        assertEquals(503, result.http?.status)
        assertEquals("0", (error as EiosTransientFailure).retryAfter)
    }

    @Test
    fun malformedJsonDoesNotEraseHttpDetailsOrChangeExceptionType() = runBlocking {
        for (status in listOf(200, 429)) {
            val api = testApi { Response(status, "{", retryAfter = "invalid") }
            val error = failure { api.SessionTransport().send("/data") }
            assertTrue(error is EiosInvalidResponse)
            val result = NetworkFailure.classify(error)
            val expected = if (status == 429) NetworkFailureKind.RATE_LIMITED else NetworkFailureKind.INVALID_RESPONSE
            assertEquals(expected, result.kind)
            assertEquals(status, result.http?.status)
            assertEquals("invalid", result.http?.retryAfter)
        }
    }

    @Test
    fun photoFailureRetainsIOExceptionContract() = runBlocking {
        val date = "Fri, 18 Dec 2026 10:00:00 GMT"
        val client = HttpClient(MockEngine) {
            configureEiosHttp()
            engine {
                addHandler {
                    respond("", HttpStatusCode.TooManyRequests, headers {
                        append(HttpHeaders.RetryAfter, "55")
                        append(HttpHeaders.Date, date)
                    })
                }
            }
        }
        val api = EiosApi("15", "test", "https://example.test/".toHttpUrl(), client, photoLog = {})
        try {
            val error = failure { api.photo("/photo", "test", true) }
            assertTrue("Unexpected failure: $error", error is IOException)
            val result = NetworkFailure.classify(error)
            assertEquals(NetworkFailureKind.RATE_LIMITED, result.kind)
            assertEquals("55", result.http?.retryAfter)
            assertEquals(date, result.http?.serverDate)
        } finally {
            api.close()
        }
    }

    @Test
    fun wrappedNetworkCausesTakePrecedenceOverGenericErrors() {
        val cases = listOf(
            SocketTimeoutException() to NetworkFailureKind.TIMEOUT,
            UnknownHostException() to NetworkFailureKind.DNS,
            SSLHandshakeException("handshake") to NetworkFailureKind.TLS,
            ProtocolException() to NetworkFailureKind.PROTOCOL,
            IOException() to NetworkFailureKind.IO
        )
        for ((cause, kind) in cases) {
            val error = EiosTransientFailure().apply { initCause(IOException(cause)) }
            val result = NetworkFailure.classify(error)
            assertEquals(kind, result.kind)
            assertNull(result.http)
        }
        assertEquals(NetworkFailureKind.OFFLINE, NetworkFailure.classify(EiosAuthFailure(EiosAuthProblem.OFFLINE)).kind)
        assertEquals(NetworkFailureKind.AUTHORIZATION, NetworkFailure.classify(EiosRecoveryCodeRequired()).kind)
        assertEquals(NetworkFailureKind.OTHER, NetworkFailure.classify(IllegalStateException()).kind)
    }

    @Test
    fun cancellationIsPropagatedEvenWhenWrapped() {
        val cancelled = CancellationException("cancelled")
        for (error in listOf(cancelled, IOException(cancelled))) {
            assertSame(cancelled, assertThrows(CancellationException::class.java) { NetworkFailure.classify(error) })
        }
    }

    @Test
    fun diagnosticContractKeepsServerDateWithoutPrintingRawHeadersOrMessages() {
        val date = "Fri, 18 Dec 2026 10:00:00 GMT"
        val http = NetworkHttpInfo(503, "sensitive-header", date)
        val result = NetworkFailure.classify(EiosError("sensitive-message", http))
        assertEquals(date, result.http?.serverDate)
        assertFalse(result.toString().contains("sensitive"))
        assertFalse(http.toString().contains("sensitive"))
    }

  @Test
  fun localStorageFailuresPreserveSanitizedCauseAndClassifyAsStorage() {
    val rawCauses = listOf(
      IOException("/data/student_secret/account-schedules.bin") to "IOException",
      SerializationException("""{"login":"secret_login","access":"jwt-token-123"}""") to
        "SerializationException",
      AEADBadTagException("tag-secret") to "AEADBadTagException",
      KeyStoreException("keystore-secret") to "KeyStoreException",
      IllegalStateException("state-secret") to "IllegalStateException",
    )
    for ((raw, expectedType) in rawCauses) {
      val sanitized = sanitizeLocalStorageCause(raw)
      assertEquals(expectedType, sanitized.javaClass.simpleName)
      assertFalse(sanitized.message.orEmpty().contains("secret"))
      assertFalse(sanitized.message.orEmpty().contains("jwt-token-123"))

      val wrapped = authStorageUnavailable(raw)
      val classified = NetworkFailure.classify(wrapped)
      assertEquals(NetworkFailureKind.STORAGE, classified.kind)
      assertFalse(classified.isTransportFailure)
      assertEquals(expectedType, wrapped.cause?.javaClass?.simpleName)
    }

    val lost = authSessionLost(AEADBadTagException("cipher-secret"))
    assertEquals(NetworkFailureKind.STORAGE, NetworkFailure.classify(lost).kind)
    assertEquals("AEADBadTagException", lost.cause?.javaClass?.simpleName)

    val localFailure = asLocalStorageFailure(IOException("sqlite-secret-path"))
    assertTrue(localFailure is LocalStorageFailure)
    assertEquals(NetworkFailureKind.STORAGE, NetworkFailure.classify(localFailure).kind)
    assertEquals("IOException", localFailure.cause?.javaClass?.simpleName)
    assertFalse(localFailure.cause?.message.orEmpty().contains("sqlite-secret-path"))

    val cancelled = CancellationException("cancelled")
    assertSame(
      cancelled,
      assertThrows(CancellationException::class.java) { sanitizeLocalStorageCause(cancelled) },
    )
    assertSame(
      cancelled,
      assertThrows(CancellationException::class.java) { asLocalStorageFailure(cancelled) },
    )
    assertSame(
      cancelled,
      assertThrows(CancellationException::class.java) { authStorageUnavailable(cancelled) },
    )
    assertSame(
      cancelled,
      assertThrows(CancellationException::class.java) { authSessionLost(cancelled) },
    )
  }

  @Test
  fun localStorageSanitizationStripsSuppressedAndNestedSecretsAcrossExceptionChain() {
    val nestedSecret = RuntimeException("secret-nested-password-123")
    val unknownWithSecrets = RuntimeException("secret-refresh-token-456", nestedSecret).apply {
      addSuppressed(IOException("secret-suppressed-cookie-789"))
    }
    val wrappedUnknown = authStorageUnavailable(unknownWithSecrets)
    assertEquals(NetworkFailureKind.STORAGE, NetworkFailure.classify(wrappedUnknown).kind)
    val unknownDump = wrappedUnknown.stackTraceToString()
    assertFalse(unknownDump.contains("secret-nested-password-123"))
    assertFalse(unknownDump.contains("secret-refresh-token-456"))
    assertFalse(unknownDump.contains("secret-suppressed-cookie-789"))
    assertTrue(wrappedUnknown.suppressed.isEmpty())
    assertTrue(wrappedUnknown.cause?.suppressed.orEmpty().isEmpty())

    val bareUnavailableWithSuppressed = AuthStorageUnavailable().apply {
      addSuppressed(IOException("secret-suppressed-token-999"))
    }
    val rewrapped = authStorageUnavailable(bareUnavailableWithSuppressed)
    val rewrappedDump = rewrapped.stackTraceToString()
    assertFalse(rewrappedDump.contains("secret-suppressed-token-999"))
    assertTrue(rewrapped.suppressed.isEmpty())
    assertTrue(rewrapped.cause?.suppressed.orEmpty().isEmpty())
  }

  @Test
  fun decodeStoredSessionSanitizesMalformedJsonWithoutLeakingTokens() {
    val malformed = """{"login":"secret_user","access":"secret_jwt_token","bad":"""
    val error = assertThrows(SerializationException::class.java) {
      decodeStoredSession(malformed.encodeToByteArray(), fromPreferences = false)
    }
    assertFalse(error.message.orEmpty().contains("secret_user"))
    assertFalse(error.message.orEmpty().contains("secret_jwt_token"))
  }
}
