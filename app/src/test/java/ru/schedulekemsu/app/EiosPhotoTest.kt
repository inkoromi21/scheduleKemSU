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
            assertEquals("Android 15 / Dart 3.10.8 / Build version 3.0.0 / kemsuMobile",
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
            respond(byteArrayOf(1), headers = imageHeaders)
        }
        val url = "https://api.kemsu.ru/photo"
        assertTrue(runCatching { download(url) }.exceptionOrNull() is IllegalArgumentException)
        val otherPort = runCatching { download("https://api-next.kemsu.ru:8443/photo") }
        assertTrue(otherPort.exceptionOrNull() is IllegalArgumentException)
        assertArrayEquals(byteArrayOf(1), download(url, sameOriginOnly = false))
        assertEquals(1, requests)
    }

    @Test
    fun emptyImagePreservesEmptyResultAndDiagnostic() = runBlocking {
        setup { respond(ByteArray(0), headers = imageHeaders) }
        assertArrayEquals(ByteArray(0), download())
        assertEquals("empty_body", events.last())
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
        setup { respond(bytes, headers = imageHeaders) }
        assertArrayEquals(bytes, download())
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
}
