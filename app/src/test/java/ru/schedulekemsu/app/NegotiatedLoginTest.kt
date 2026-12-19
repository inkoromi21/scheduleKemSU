@file:Suppress("DEPRECATION")

package ru.schedulekemsu.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Dns
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal class NegotiatedLoginTest {
    private val http1 = listOf(Protocol.HTTP_1_1)
    private val both = listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
    private val negotiated = if (BuildConfig.DEBUG) Protocol.HTTP_2 else Protocol.HTTP_1_1
    private val endpoint = "/api/security/auth/auth"

    @Test
    fun passwordLoginNegotiatesOverTlsAndSendsOneUtf8JsonPost() = verifyLogin(both, negotiated)

    @Test
    fun http11OnlyServerReceivesSameLoginWithoutProtocolRetry() = verifyLogin(http1, Protocol.HTTP_1_1)

    private fun verifyLogin(offered: List<Protocol>, expected: Protocol) = withServer(offered) { server, api, protocols ->
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(500))
        val manager = EiosSessionManager(api) { fail("Unexpected session") }
        val login = "Тест + 1"
        val password = "ф\\икс\"тура\n&=+"
        val error = runCatching { manager.login(login, password) }.exceptionOrNull()
        assertEquals(403, (error as EiosError).http?.status)
        assertEquals(listOf(expected), protocols)
        assertEquals(1, server.requestCount)
        val request = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertNotNull(request.handshake)
        assertEquals(endpoint, request.path)
        assertEquals("POST", request.method)
        assertEquals(listOf("fixture/1"), request.headers.values("User-Agent"))
        assertEquals(listOf("application/json"), request.headers.values("Content-Type"))
        assertEquals(listOf("application/json, text/plain, */*"), request.headers.values("Accept"))
        assertEquals(listOf("gzip"), request.headers.values("Accept-Encoding"))
        assertEquals(listOf(request.bodySize.toString()), request.headers.values("Content-Length"))
        for (name in listOf("Cookie", "Authorization", "x-access-token", "Origin", "Referer", "Transfer-Encoding")) {
            assertNull(name, request.headers[name])
        }
        if (expected == Protocol.HTTP_2) assertNull(request.headers["Connection"])
        val expectedBody = buildJsonObject {
            put("login", login)
            put("password", password)
            put("lifetime", "3m")
        }
        assertEquals(expectedBody, Json.parseToJsonElement(request.body.readByteArray().decodeToString(throwOnInvalidSequence = true)))
    }

    @Test
    fun successfulLoginUsesSecureCookiesAndTokenOnlyOnSubsequentRead() = withServer(both) { server, api, protocols ->
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .addHeader("Set-Cookie", "accessToken=fixture-a; Path=/; Secure; HttpOnly; SameSite=Strict")
            .addHeader("Set-Cookie", "refreshToken=fixture-r; Path=/; Secure; HttpOnly; SameSite=Strict")
            .setBody("""{"success":true,"accessToken":"fixture-a","refreshToken":"fixture-r","userInfo":{"userType":"обучающийся"}}"""))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("{}"))
        val saved = mutableListOf<Session>()
        val manager = EiosSessionManager(api) { saved += it }
        val session = checkNotNull(manager.login("fixture", "fixture"))
        assertSame(session, saved.single())
        assertEquals(2, session.cookies.size)
        assertEquals(listOf(negotiated, negotiated), protocols)
        assertEquals(2, server.requestCount)
        val login = server.takeRequest()
        assertEquals(endpoint, login.path)
        assertNull(login.headers["Cookie"])
        assertNull(login.headers["x-access-token"])
        val profile = server.takeRequest()
        assertEquals("GET", profile.method)
        assertEquals("/api/person-area-user-info", profile.path)
        assertNull(profile.headers["x-access-token"])
        assertEquals(setOf("accessToken=fixture-a", "refreshToken=fixture-r"),
            profile.headers.values("Cookie").flatMap { it.split("; ") }.toSet())
    }

    @Test
    fun invalidCertificateHostnameStopsBeforeHttp() = withServer(both) { server, api, protocols ->
        server.enqueue(MockResponse().setResponseCode(200))
        val url = server.url("/").newBuilder().host("mismatch.test").build()
        val error = runCatching { api.SessionTransport().send(url.toString()) }.exceptionOrNull()
        assertTrue(error is EiosConnectionSecurityFailure)
        assertEquals(0, server.requestCount)
        assertTrue(protocols.isEmpty())
    }

    @Test
    fun overloadKeepsOriginalResponseAndPausesAfterOnePost() = withServer(both) { server, api, protocols ->
        val date = "Fri, 18 Dec 2026 10:00:00 GMT"
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Date", date).setHeader("Retry-After", "0"))
        server.enqueue(MockResponse().setResponseCode(200))
        val reply = api.SessionTransport().send(endpoint, body = buildJsonObject {})
        assertEquals(listOf(negotiated), protocols)
        assertEquals(503, reply.status)
        assertEquals("0", reply.retryAfter)
        assertEquals(date, reply.http.serverDate)
        assertNotNull(api.paused())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun misdirectedPostIsNotReplayedOnSharedHttp2Connection() = withServer(both) { server, api, protocols ->
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(421).setHeader("Content-Type", "application/json")
            .setHeader("Retry-After", "9").setBody("""{"original":true}"""))
        server.enqueue(MockResponse().setResponseCode(200))
        val transport = api.SessionTransport()
        transport.send(server.url("/first").newBuilder().host("other.test").build().toString())
        val reply = transport.send(endpoint, body = buildJsonObject {})
        assertEquals(listOf(negotiated, negotiated), protocols)
        assertEquals(421, reply.status)
        assertEquals("9", reply.retryAfter)
        assertEquals(Json.parseToJsonElement("""{"original":true}"""), reply.body)
        assertEquals(2, server.requestCount)
        assertEquals(0, server.takeRequest().sequenceNumber)
        assertEquals(if (BuildConfig.DEBUG) 1 else 0, server.takeRequest().sequenceNumber)
    }

    private fun withServer(
        offered: List<Protocol>,
        check: suspend (MockWebServer, EiosApi, List<Protocol>) -> Unit
    ) = runBlocking {
        MockWebServer().use { server ->
            val loopback = InetAddress.getByName("127.0.0.1")
            server.useHttps(tls.server.socketFactory, false)
            server.protocols = offered
            server.start(loopback, 0)
            val agent = { "fixture/1" }
            val protocols = mutableListOf<Protocol>()
            val client = HttpClient(OkHttp) {
                configureEiosHttp()
                engine {
                    config {
                        configureEiosTransport(EiosClientIdentity("15", "test", agent))
                        proxy(Proxy.NO_PROXY)
                        dns(object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> {
                                require(hostname in setOf("login.test", "other.test", "mismatch.test"))
                                return listOf(loopback)
                            }
                        })
                        sslSocketFactory(tls.client.socketFactory, tls.trust)
                        addNetworkInterceptor { chain ->
                            chain.proceed(chain.request()).also { protocols += it.protocol }
                        }
                    }
                }
            }
            val base = server.url("/").newBuilder().host("login.test").build()
            val api = EiosApi("15", "test", base, client, systemUserAgent = agent, browser = true)
            try {
                check(server, api, protocols)
            } finally {
                api.close()
            }
        }
    }

    private class TestTls(val server: SSLContext, val client: SSLContext, val trust: X509TrustManager)

    companion object {
        // A short-lived test identity, trusted only by this client. Normal hostname checks still apply.
        private val tls by lazy {
            val directory = Files.createTempDirectory("login-tls")
            val file = directory.resolve("fixture.p12")
            val password = "test-only".toCharArray()
            try {
                val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool")
                val process = ProcessBuilder(
                    keytool.toString(), "-genkeypair", "-alias", "fixture", "-keyalg", "EC",
                    "-dname", "CN=login.test", "-ext", "SAN=DNS:login.test,DNS:other.test",
                    "-validity", "1", "-storetype", "PKCS12", "-keystore", file.toString(),
                    "-storepass", String(password), "-noprompt"
                ).redirectErrorStream(true).start()
                check(process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0) {
                    process.destroyForcibly()
                    "Could not generate the local TLS certificate"
                }
                val store = KeyStore.getInstance("PKCS12")
                Files.newInputStream(file).use { store.load(it, password) }
                val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                    init(store, password)
                }
                val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                    init(store)
                }.trustManagers.filterIsInstance<X509TrustManager>().single()
                TestTls(
                    SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) },
                    SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) },
                    trust
                )
            } finally {
                Files.deleteIfExists(file)
                Files.deleteIfExists(directory)
            }
        }
    }
}
