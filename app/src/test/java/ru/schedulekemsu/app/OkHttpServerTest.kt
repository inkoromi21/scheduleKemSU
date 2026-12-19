@file:Suppress("DEPRECATION") // MockWebServer's JUnit 4 compatibility API.

package ru.schedulekemsu.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.hours

internal class OkHttpServerTest {
    private val date = "Fri, 18 Dec 2026 10:00:00 GMT"
    private val paths = listOf("/data", EiosApi.loginPath, "/api/auth-by-code", "/api/refresh-token")

    // Control for the unprotected engine. The production tests use EiosApi's own client.
    private fun unprotectedClient() = HttpClient(OkHttp) {
        configureEiosHttp()
        engine {
            config {
                protocols(listOf(Protocol.HTTP_1_1))
                retryOnConnectionFailure(false)
                followRedirects(false)
                followSslRedirects(false)
            }
        }
    }

    private fun response(code: Int, delay: String?) = MockResponse()
        .setResponseCode(code)
        .setHeader("Date", date)
        .setHeader("Content-Type", "application/json")
        .setBody("""{"first":true}""")
        .apply { if (delay != null) setHeader("Retry-After", delay) }

    private suspend fun exchange(
        path: String,
        first: MockResponse,
        control: Boolean = false
    ): EiosReply? = MockWebServer().use { server ->
        server.start()
        server.enqueue(first)
        // A replay must finish quickly and be distinguishable from the first response.
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val origin = server.url("/")
        val api = if (control) EiosApi("15", "test", origin, unprotectedClient())
            // Isolate one physical attempt from the deliberate safe GET retry in the coordinator.
            else EiosApi("15", "test", origin, coordinator = NetworkCoordinator(NetworkPolicy(maxSafeGetRetries = 0)))
        try {
            val body = if (path == "/data") null else buildJsonObject { put("fixture", true) }
            val result = try {
                api.SessionTransport().send(path, body = body)
            } catch (_: EiosTransientFailure) {
                null
            }
            val count = if (control) 2 else 1
            assertEquals(path, count, server.requestCount)
            repeat(count) {
                val request = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                assertEquals(path, request.path)
                assertEquals(if (body == null) "GET" else "POST", request.method)
                assertEquals(body?.toString().orEmpty(), request.body.readUtf8())
                assertEquals(
                    listOf("KemsuSchedule/test (Android 15)"),
                    request.headers.values("User-Agent")
                )
            }
            result
        } finally {
            api.close()
        }
    }

    @Test
    fun unprotectedOkHttpReplaysGetAndPostOn503DespiteDisabledConnectionRetry() = runBlocking {
        for (path in paths) {
            assertEquals(200, exchange(path, response(503, "0"), control = true)?.status)
        }
    }

    @Test
    fun returnsFirst503WithoutReplayingGetOrSensitivePosts() = runBlocking {
        for (path in paths) {
            val reply = checkNotNull(exchange(path, response(503, "0")))
            assertEquals(503, reply.status)
            assertEquals("0", reply.retryAfter)
            assertEquals(date, reply.http.serverDate)
            assertEquals(JsonPrimitive(true), reply.body?.get("first"))
        }
    }

    @Test
    fun preservesRetryAfterVariantsWithoutReplaying() = runBlocking {
        for (delay in listOf(null, "000", "60", "999999999999999999999", "Thu, 01 Jan 2099 00:00:00 GMT")) {
            val reply = checkNotNull(exchange("/data", response(503, delay)))
            assertEquals(503, reply.status)
            assertEquals(delay, reply.retryAfter)
            assertEquals(date, reply.http.serverDate)
        }
    }

    @Test
    fun concurrentResponsesKeepTheirOwnRetryAfter() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val delays = listOf("0", "7", "00", "90")
            for (delay in delays) {
                server.enqueue(response(503, delay).setBody("""{"delay":"$delay"}"""))
            }
            repeat(delays.size) { server.enqueue(MockResponse().setResponseCode(200)) }
            val clock = FakeNetworkClock()
            val api = EiosApi("15", "test", server.url("/"), coordinator = NetworkCoordinator(clock = clock))
            try {
                val transport = api.SessionTransport()
                // Only requests already on the wire can finish after the first 503.
                val replies = mutableListOf<EiosReply>()
                repeat(delays.size) {
                    val batch = (replies.size until delays.size).map { index ->
                        async {
                            try {
                                transport.send("/data/$index")
                            } catch (_: NetworkPaused) {
                                null
                            }
                        }
                    }.awaitAll().filterNotNull()
                    replies += batch
                    clock.advanceBy(1.hours)
                }
                assertEquals(delays.size, server.requestCount)
                assertEquals(delays.sorted(), replies.map { checkNotNull(it.retryAfter) }.sorted())
                for (reply in replies) {
                    assertEquals(503, reply.status)
                    assertEquals(JsonPrimitive(reply.retryAfter), reply.body?.get("delay"))
                }
            } finally {
                api.close()
            }
        }
    }

    @Test
    fun timeoutAndRateLimitResponsesAreNotReplayed() = runBlocking {
        for (path in paths) {
            for (code in listOf(408, 429)) {
                val reply = checkNotNull(exchange(path, response(code, "0")))
                assertEquals(code, reply.status)
                assertEquals("0", reply.retryAfter)
            }
        }
    }

    @Test
    fun disconnectAfterReceivingRequestDoesNotReplayIt() = runBlocking {
        for (path in paths) {
            assertNull(exchange(path, MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)))
        }
    }
}
