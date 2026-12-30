package ru.schedulekemsu.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headers
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

internal class EiosPhotoTest {
    private val imageHeaders = headersOf(HttpHeaders.ContentType, "image/png")
    private val events = mutableListOf<String>()
    private lateinit var api: EiosApi

    private fun setup(handler: MockRequestHandler) {
        val client = HttpClient(MockEngine) {
            configureEiosHttp()
            engine { addHandler(handler) }
        }
        api = EiosApi("15", "3.0.0", "https://api-next.kemsu.ru/".toHttpUrl(), client, photoLog = { events += it })
    }

    @After
    fun closeApi() = runBlocking {
        if (::api.isInitialized) api.close()
    }

    private suspend fun download(path: String = "/photo", sameOriginOnly: Boolean = true) =
        api.photo(path, "test-token", sameOriginOnly)

    private suspend fun expectIoFailure(event: String) {
        val error = runCatching { download() }.exceptionOrNull()
        assertTrue("Unexpected result: $error", error is IOException)
        assertTrue("Missing $event in $events", event in events)
        assertEquals("error=io", events.last())
    }

    @Test
    fun imageUsesHeaderTokenOnlyAndPreservesUserAgent() = runBlocking {
        val bytes = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        setup { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("https://api-next.kemsu.ru/photo?id=42", request.url.toString())
            assertEquals(listOf("test-token"), request.headers.getAll("x-access-token"))
            assertNull(request.headers[HttpHeaders.Cookie])
            assertEquals("KemsuSchedule/3.0.0 (Android 15)",
                request.headers[HttpHeaders.UserAgent])
            respond(bytes, headers = headersOf(HttpHeaders.ContentType, "IMAGE/PNG; charset=binary"))
        }
        assertArrayEquals(bytes, download("/photo?accessToken=old&id=42&accessToken=other"))
        assertEquals(listOf("start", "http=200", "bytes_received"), events)
    }

    @Test
    fun alternateUniversityHostRequiresTeacherPolicy() = runBlocking {
        var requests = 0
        setup { request ->
            requests++
            assertEquals("api.kemsu.ru", request.url.host)
            assertEquals("test-token", request.headers["x-access-token"])
      respond(validPngHeader, headers = imageHeaders)
        }
        val url = "https://api.kemsu.ru/photo"
        assertTrue(runCatching { download(url) }.exceptionOrNull() is IllegalArgumentException)
        val otherPort = runCatching { download("https://api-next.kemsu.ru:8443/photo") }
        assertTrue(otherPort.exceptionOrNull() is IllegalArgumentException)
    val legacyOtherPort = runCatching {
      download("https://api.kemsu.ru:8443/photo", sameOriginOnly = false)
    }
    assertTrue(legacyOtherPort.exceptionOrNull() is IllegalArgumentException)
    assertArrayEquals(validPngHeader, download(url, sameOriginOnly = false))
        assertEquals(1, requests)
    }

    @Test
  fun emptyImageIsRejectedWithDiagnostic() = runBlocking {
        setup { respond(ByteArray(0), headers = imageHeaders) }
    expectIoFailure("empty_body")
    }

    @Test
    fun httpErrorRejectsEvenAnImage() = runBlocking {
        setup { respond("error", HttpStatusCode.Forbidden, imageHeaders) }
        expectIoFailure("http=403")
    }

    @Test
    fun rejectsNonImageMissingAndMalformedMime() = runBlocking {
        val types = listOf("text/html", null, "image")
        var index = 0
        setup {
            val type = types[index++]
            respond("body", headers = headers { type?.let { append(HttpHeaders.ContentType, it) } })
        }
        repeat(types.size) {
            events.clear()
            expectIoFailure("non_image_content_type")
        }
    }

    @Test
    fun excessiveContentLengthIsRejectedBeforeWaitingForBody() = runBlocking {
        val body = ByteChannel()
        setup {
            respond(body, headers = headers {
                append(HttpHeaders.ContentType, "image/png")
                append(HttpHeaders.ContentLength, "5000001")
            })
        }
        withTimeout(5000) { expectIoFailure("size_limit") }
        assertTrue(body.isClosedForRead)
    }

    @Test
    fun unannouncedOversizeStopsWithoutWaitingForEof() = runBlocking {
        withTimeout(5000) {
            val body = ByteChannel()
            setup { respond(body, headers = imageHeaders) }
            val result = async { expectIoFailure("size_limit") }
            val chunk = ByteArray(10_000)
            repeat(500) { body.writeFully(chunk) }
            body.writeFully(byteArrayOf(1))
            body.flush()
            // Leave the writer open. Buffering the full response would hang here.
            result.await()
            assertTrue(body.isClosedForRead)
        }
    }

    @Test
    fun exactLimitIsAcceptedWithoutContentLength() = runBlocking {
        val bytes = ByteArray(5_000_000) { it.toByte() }
    validPngHeader.copyInto(bytes)
        setup { respond(bytes, headers = imageHeaders) }
        assertArrayEquals(bytes, download())
    }

  @Test
  fun acceptsValidJpegAndRejectsUnsupportedMimeAndFormatMismatch() = runBlocking {
    val jpegBytes = validJpegHeader + byteArrayOf(0x00, 0x10)
    var step = 0
    setup {
      when (step++) {
        0 -> respond(jpegBytes, headers = headersOf(HttpHeaders.ContentType, "image/jpeg"))
        1 -> respond(validPngHeader, headers = headersOf(HttpHeaders.ContentType, "image/jpeg"))
        2 -> respond(jpegBytes, headers = headersOf(HttpHeaders.ContentType, "image/png"))
        3 -> respond(jpegBytes, headers = headersOf(HttpHeaders.ContentType, "image/svg+xml"))
        4 -> respond(jpegBytes, headers = headersOf(HttpHeaders.ContentType, "image/gif"))
        else -> respond(jpegBytes, headers = headersOf(HttpHeaders.ContentType, "image/webp"))
      }
    }
    assertArrayEquals(jpegBytes, download())
    events.clear()
    expectIoFailure("format_mismatch")
    events.clear()
    expectIoFailure("format_mismatch")
    repeat(3) {
      events.clear()
      expectIoFailure("non_image_content_type")
    }
  }

  @Test
  fun rejectsUserinfoFragmentEncodedTraversalAndBrowserQueryBeforeSending() = runBlocking {
    setup { error("No secret-bearing request may reach engine for rejected URLs") }
    val rejectedLegacyUrls = listOf(
      "https://user:pass@api-next.kemsu.ru/photo",
      "https://api-next.kemsu.ru/photo#section",
      "https://api-next.kemsu.ru/%2e%2e/secret",
      "https://api-next.kemsu.ru/private/user-photos/../other.jpg",
      "https://api.kemsu.ru:8443/photo",
    )
    for (badUrl in rejectedLegacyUrls) {
      events.clear()
      val error = runCatching { download(badUrl, sameOriginOnly = false) }.exceptionOrNull()
      assertTrue(
        "Expected IllegalArgumentException for $badUrl, got $error",
        error is IllegalArgumentException,
      )
      assertEquals("address_rejected", events.last())
    }

    val jpegBytes = validJpegHeader + byteArrayOf(0x00, 0x10)
    var browserRequests = 0
    val browserClient = HttpClient(MockEngine) {
      configureEiosHttp()
      engine {
        addHandler { request ->
          browserRequests++
          assertEquals("/api/storage/private/user-photos/ok.jpg", request.url.encodedPath)
          assertNull(request.headers["x-access-token"])
          assertEquals("accessToken=secret-cookie", request.headers[HttpHeaders.Cookie])
          respond(jpegBytes, headers = headersOf(HttpHeaders.ContentType, "image/jpeg"))
        }
      }
    }
    val browserApi = EiosApi(
      androidVersion = "15",
      version = "3.0.0",
      baseUrl = "https://eios.kemsu.ru/".toHttpUrl(),
      client = browserClient,
      photoLog = { events += it },
      browser = true,
    )
    try {
      val cookies = listOf("accessToken=secret-cookie; Path=/; Secure; HttpOnly")
      val badBrowserUrls = listOf(
        "/api/storage/private/user-photos/ok.jpg?extra=1",
        "/api/storage/private/user-photos/..%2fsecret.jpg",
        "/other/path/ok.jpg",
        "https://api.kemsu.ru/api/storage/private/user-photos/ok.jpg",
      )
      for (bad in badBrowserUrls) {
        val error = runCatching {
          browserApi.photo(bad, "unused", sameOriginOnly = true, saved = cookies)
        }.exceptionOrNull()
        assertTrue("Expected rejection for $bad, got $error", error is IllegalArgumentException)
      }
      assertEquals(0, browserRequests)

      val ok = browserApi.photo(
        "/api/storage/private/user-photos/ok.jpg",
        "unused",
        sameOriginOnly = true,
        saved = cookies,
      )
      assertArrayEquals(jpegBytes, ok)
      assertEquals(1, browserRequests)
    } finally {
      browserApi.close()
    }
  }

  @Test
  fun photoSampleSizeAndBoundedDimensionsHandleEdgesAndBombs() {
    assertEquals(1, calculatePhotoSampleSize(100, 100))
    assertEquals(1, calculatePhotoSampleSize(512, 512))
    assertEquals(2, calculatePhotoSampleSize(513, 513))
    // 1025 / 2 truncates to 512, so ceiling division must select sample=4 to stay <= 512.
    assertEquals(4, calculatePhotoSampleSize(1025, 500))
    assertEquals(8, calculatePhotoSampleSize(4000, 100))
    assertEquals(8, calculatePhotoSampleSize(100, 4000))
    assertNull(calculatePhotoSampleSize(0, 100))
    assertNull(calculatePhotoSampleSize(100, -1))
    assertNull(calculatePhotoSampleSize(20_000, 20_000))
    assertNull(calculatePhotoSampleSize(15_000, 15_000))

    assertEquals(512 to 256, calculateBoundedDimensions(1024, 512))
    assertEquals(512 to 1, calculateBoundedDimensions(5000, 2))
    assertEquals(256 to 512, calculateBoundedDimensions(512, 1024))
    assertNull(calculateBoundedDimensions(0, 512))
  }

    @Test
    fun foreignHostNeverReachesEngine() = runBlocking {
        setup { error("Unexpected request") }
        val failure = runCatching { download("https://api.kemsu.ru.example.test/photo", false) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("address_rejected", events.last())
    }

    @Test
    fun plainHttpNeverReachesEngine() = runBlocking {
        setup { error("Unexpected request") }
        val failure = runCatching { download("http://api-next.kemsu.ru/photo", false) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("address_rejected", events.last())
    }

    @Test
    fun redirectIsRejectedWithoutSecondRequest() = runBlocking {
        val hosts = mutableListOf<String>()
        setup {
            hosts += it.url.host
            respond("", HttpStatusCode.Found, headers {
                append(HttpHeaders.Location, "https://other.example.test/photo")
                append(HttpHeaders.ContentType, "image/png")
            })
        }
        expectIoFailure("http=302")
        assertEquals(listOf("api-next.kemsu.ru"), hosts)
    }

    @Test
    fun cancellingDownloadClosesPendingBody() = checkCancellation(closeApi = false)

    @Test
    fun closingApiCancelsDownloadAndRejectsNewPhotos() = checkCancellation(closeApi = true)

    private fun checkCancellation(closeApi: Boolean) = runBlocking {
        withTimeout(5000) {
            val waiting = CompletableDeferred<Unit>()
            val body = ByteChannel()
            val stream = object : ByteReadChannel by body {
                override suspend fun awaitContent(min: Int): Boolean {
                    waiting.complete(Unit)
                    return body.awaitContent(min)
                }
            }
            setup { respond(stream, headers = imageHeaders) }
            val request = async { download() }
            waiting.await()
            if (closeApi) api.close() else request.cancel()
            assertTrue(runCatching { request.await() }.exceptionOrNull() is CancellationException)
            assertTrue(body.isClosedForRead)
            assertFalse("bytes_received" in events)
            if (closeApi) {
                assertTrue(runCatching { download() }.exceptionOrNull() is CancellationException)
            }
        }
    }

  private companion object {
    val validPngHeader = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    val validJpegHeader = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
  }
}
