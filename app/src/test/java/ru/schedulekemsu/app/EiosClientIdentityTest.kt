package ru.schedulekemsu.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal class EiosClientIdentityTest {
  private val fallback = "KemsuSchedule/1.2.3 (Android 16)"
  private val systemWebViewSample =
    "Mozilla/5.0 (Linux; Android 15; Pixel 8 Build/AP3A.241005.015; wv) " +
      "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.200 " +
      "Mobile Safari/537.36"

  private val pngSignature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

  @Test
  fun everyRequestAndRedirectUsesOneConfiguredIdentity() = checkRequests(fallback)

  @Test
  fun systemValueIsReadOnceBeforeSendingAndUsedAcrossEndpoints() {
    var calls = 0
    checkRequests(
      expected = systemWebViewSample,
      provider = {
        calls++
        "  $systemWebViewSample  "
      },
      afterInit = { assertEquals(1, calls) },
    )
    assertEquals(1, calls)
  }

  @Test
  fun unavailableProviderUsesSameFallbackForEveryRequest() {
    var calls = 0
    checkRequests(
      expected = fallback,
      provider = {
        calls++
        throw UnsupportedOperationException()
      },
    )
    assertEquals(1, calls)
  }

  @Test
  fun missingOrUnsafeValuesAndBrokenProviderFallBack() {
    val invalidValues = listOf(
      null,
      "",
      "  ",
      "bad\r\nExtra: value",
      "bad\u0000",
      "bad\u007f",
      "не ASCII",
      "A".repeat(513),
    )
    for (value in invalidValues) {
      val identity = EiosClientIdentity("16", "1.2.3", systemUserAgent = { value })
      assertTrue(identity.usesFallback)
      assertEquals(fallback, identity.userAgent)
    }
    val linkageFailure = EiosClientIdentity(
      "16",
      "1.2.3",
      systemUserAgent = { throw UnsatisfiedLinkError() },
    )
    assertTrue(linkageFailure.usesFallback)
    assertEquals(fallback, linkageFailure.userAgent)
  }

  @Test
  fun fallbackSanitizesInvalidAppAndAndroidVersions() {
    assertEquals(
      "KemsuSchedule/unknown (Android unknown)",
      EiosClientIdentity(" ", "\r\n").userAgent,
    )
    assertEquals(
      "KemsuSchedule/unknown (Android unknown)",
      EiosClientIdentity("15 (beta)", "1.0 0").userAgent,
    )
    assertEquals(
      "KemsuSchedule/1.0.0-rc.1 (Android 15 QPR1)",
      EiosClientIdentity("  15   QPR1  ", " 1.0.0-rc.1 ").userAgent,
    )
  }

  @Test
  fun providerCancellationIsPropagated() {
    assertThrows(CancellationException::class.java) {
      EiosClientIdentity("16", "1.2.3", systemUserAgent = { throw CancellationException() })
    }
  }

  @Test
  fun resolveOnMainThreadHandlesMainBackgroundTimeoutAndErrors() {
    var dispatched = 0
    val direct = EiosClientIdentity.resolveOnMainThread(
      isMainThread = true,
      dispatchToMain = {
        dispatched++
        true
      },
      read = { systemWebViewSample },
    )
    assertEquals(systemWebViewSample, direct)
    assertEquals(0, dispatched)

    val mainExecutor = Executors.newSingleThreadExecutor()
    try {
      var readThreadName = ""
      val fromBackground = EiosClientIdentity.resolveOnMainThread(
        isMainThread = false,
        dispatchToMain = { action ->
          dispatched++
          mainExecutor.execute(action)
          true
        },
        read = {
          readThreadName = Thread.currentThread().name
          systemWebViewSample
        },
      )
      assertEquals(systemWebViewSample, fromBackground)
      assertEquals(1, dispatched)
      assertFalse(readThreadName.isEmpty())
      assertFalse(readThreadName == Thread.currentThread().name)

      val rejected = EiosClientIdentity.resolveOnMainThread(
        isMainThread = false,
        dispatchToMain = { false },
        read = { systemWebViewSample },
      )
      assertNull(rejected)

      val timedOut = EiosClientIdentity.resolveOnMainThread(
        isMainThread = false,
        dispatchToMain = { true },
        read = { systemWebViewSample },
        timeoutMs = 20L,
      )
      assertNull(timedOut)

      assertThrows(IllegalStateException::class.java) {
        EiosClientIdentity.resolveOnMainThread(
          isMainThread = false,
          dispatchToMain = { action ->
            mainExecutor.execute(action)
            true
          },
          read = { throw IllegalStateException("WebView updating") },
        )
      }
    } finally {
      mainExecutor.shutdownNow()
    }
  }

  @Test
  fun requestsFromMultipleThreadsReuseSingleInitializedIdentity() = runBlocking {
    val calls = AtomicInteger(0)
    val observedHeaders = mutableListOf<String?>()
    val client = HttpClient(MockEngine) {
      configureEiosHttp()
      engine {
        addHandler { request ->
          synchronized(observedHeaders) {
            observedHeaders += request.headers[HttpHeaders.UserAgent]
          }
          if (request.url.encodedPath == "/api/storage/private/user-photos/sample.png") {
            respond(pngSignature, headers = headersOf(HttpHeaders.ContentType, "image/png"))
          } else {
            respond("{}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
          }
        }
      }
    }
    val api = withContext(Dispatchers.IO) {
      EiosApi(
        androidVersion = "15",
        version = "1.0.0",
        baseUrl = "https://api-next.kemsu.ru/".toHttpUrl(),
        client = client,
        photoLog = {},
        systemUserAgent = {
          calls.incrementAndGet()
          systemWebViewSample
        },
        browser = true,
      )
    }
    try {
      assertEquals(1, calls.get())
      val transport = api.SessionTransport()
      withContext(Dispatchers.Default) {
        transport.send(EiosApi.WEB_AUTH + "auth", body = buildJsonObject {})
      }
      withContext(Dispatchers.IO) {
        transport.send(EiosApi.WEB_PROFILE)
      }
      withContext(Dispatchers.Default) {
        api.photo("/api/storage/private/user-photos/sample.png", "token", sameOriginOnly = true)
      }
      assertEquals(1, calls.get())
      assertEquals(List(3) { systemWebViewSample }, observedHeaders)
    } finally {
      api.close()
    }
  }

  @Test
  fun apiNextBrowserModeOmitsOriginKeepsDynamicUserAgentAndRefererAndNeverSwitchesToSafariOn403() =
    runBlocking {
      val seenAgents = mutableListOf<String?>()
      val seenOrigins = mutableListOf<String?>()
      val seenReferers = mutableListOf<String?>()
      val seenLanguages = mutableListOf<List<String>?>()
      val client = HttpClient(MockEngine) {
        configureEiosHttp()
        engine {
          addHandler { request ->
            seenAgents += request.headers[HttpHeaders.UserAgent]
            seenOrigins += request.headers["Origin"]
            seenReferers += request.headers["Referer"]
            seenLanguages += request.headers.getAll(HttpHeaders.AcceptLanguage)
            when (request.url.encodedPath) {
              "/api/security/auth/auth" -> respond("", HttpStatusCode.Forbidden)

              "/api/storage/private/user-photos/sample.png" -> respond(
                pngSignature,
                headers = headersOf(HttpHeaders.ContentType, "image/png"),
              )

              else -> respond(
                "{}",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
              )
            }
          }
        }
      }
      val api = EiosApi(
        androidVersion = "15",
        version = "1.0.0",
        baseUrl = "https://api-next.kemsu.ru/".toHttpUrl(),
        client = client,
        photoLog = {},
        systemUserAgent = { systemWebViewSample },
        browser = true,
        acceptLanguage = {
          EiosAcceptLanguage.resolve(systemLanguageTags = { listOf("ru-RU", "en-US") })
        },
      )
      try {
        val transport = api.SessionTransport()
        val denied = transport.send(EiosApi.WEB_AUTH + "auth", body = buildJsonObject {})
        assertEquals(403, denied.status)
        transport.send(EiosApi.WEB_PROFILE)
        transport.send(EiosApi.OWN_SCHEDULE)
        api.photo("/api/storage/private/user-photos/sample.png", "token", sameOriginOnly = true)
        transport.send(EiosApi.WEB_AUTH + "refresh-token", body = buildJsonObject {})
        transport.send(EiosApi.WEB_AUTH + "clear-tokens", body = buildJsonObject {})

        assertEquals(List(6) { systemWebViewSample }, seenAgents)
        assertEquals(List(6) { null }, seenOrigins)
        val expectedReferer = if (BuildConfig.DEBUG) {
          "https://eios.kemsu.ru/"
        } else {
          null
        }
        assertEquals(List(6) { expectedReferer }, seenReferers)
        assertEquals(List(6) { listOf("ru-RU,en-US;q=0.9") }, seenLanguages)
      } finally {
        api.close()
      }
    }

  @Test
  fun unavailableWebViewOnApiNextKeepsNativeFallbackAfter403WithoutSafariSwitch() = runBlocking {
    val seenAgents = mutableListOf<String?>()
    val client = HttpClient(MockEngine) {
      configureEiosHttp()
      engine {
        addHandler { request ->
          seenAgents += request.headers[HttpHeaders.UserAgent]
          respond("", HttpStatusCode.Forbidden)
        }
      }
    }
    val api = EiosApi(
      androidVersion = "15",
      version = "1.0.0",
      baseUrl = "https://api-next.kemsu.ru/".toHttpUrl(),
      client = client,
      photoLog = {},
      systemUserAgent = { null },
      browser = true,
    )
    try {
      val transport = api.SessionTransport()
      assertEquals(403, transport.send(EiosApi.WEB_AUTH + "auth", body = buildJsonObject {}).status)
      assertEquals(403, transport.send(EiosApi.WEB_AUTH + "auth", body = buildJsonObject {}).status)
      assertEquals(List(2) { "KemsuSchedule/1.0.0 (Android 15)" }, seenAgents)
    } finally {
      api.close()
    }
  }

  @Test
  fun diagnosticSafariReferenceAppliesOnlyWhenExplicitlyEnabledInDebugBrowserMode() = runBlocking {
    val seenAgents = mutableListOf<String?>()
    val seenOrigins = mutableListOf<String?>()
    val seenReferers = mutableListOf<String?>()
    val client = HttpClient(MockEngine) {
      configureEiosHttp()
      engine {
        addHandler { request ->
          seenAgents += request.headers[HttpHeaders.UserAgent]
          seenOrigins += request.headers["Origin"]
          seenReferers += request.headers["Referer"]
          respond("{}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
      }
    }
    val diagnosticApi = EiosApi(
      androidVersion = "15",
      version = "1.0.0",
      baseUrl = "https://api-next.kemsu.ru/".toHttpUrl(),
      client = client,
      photoLog = {},
      systemUserAgent = { systemWebViewSample },
      browser = true,
      diagnosticSafariReference = true,
    )
    val releaseStyleApi = EiosApi(
      androidVersion = "15",
      version = "1.0.0",
      baseUrl = "https://api-next.kemsu.ru/".toHttpUrl(),
      client = client,
      photoLog = {},
      systemUserAgent = { systemWebViewSample },
      browser = false,
      diagnosticSafariReference = true,
    )
    try {
      diagnosticApi.SessionTransport().send(EiosApi.WEB_AUTH + "auth", body = buildJsonObject {})
      releaseStyleApi.SessionTransport().send(EiosApi.MOBILE_LOGIN_PATH, body = buildJsonObject {})

      if (BuildConfig.DEBUG) {
        assertTrue(seenAgents[0].orEmpty().contains("Version/27.2 Safari/605.1.15"))
        assertEquals("https://eios.kemsu.ru/", seenReferers[0])
      } else {
        assertEquals(systemWebViewSample, seenAgents[0])
        assertNull(seenReferers[0])
      }
      assertNull(seenOrigins[0])
      assertEquals(systemWebViewSample, seenAgents[1])
      assertNull(seenOrigins[1])
      assertNull(seenReferers[1])
    } finally {
      diagnosticApi.close()
      releaseStyleApi.close()
    }
  }

  @Test
  fun acceptLanguageUpdatesDynamicallyAcrossJsonAndPhotoRequestsWithoutDuplicates() = runBlocking {
    var appTags: List<String?> = emptyList()
    var systemTags: List<String?> = listOf("ru-RU")
    val seenLanguages = mutableListOf<List<String>?>()
    val seenAgents = mutableListOf<String?>()
    val seenOrigins = mutableListOf<String?>()
    val seenReferers = mutableListOf<String?>()
    val client = HttpClient(MockEngine) {
      configureEiosHttp()
      engine {
        addHandler { request ->
          seenLanguages += request.headers.getAll(HttpHeaders.AcceptLanguage)
          seenAgents += request.headers[HttpHeaders.UserAgent]
          seenOrigins += request.headers["Origin"]
          seenReferers += request.headers["Referer"]
          if (request.url.encodedPath.startsWith("/api/storage/")) {
            respond(pngSignature, headers = headersOf(HttpHeaders.ContentType, "image/png"))
          } else {
            respond("{}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
          }
        }
      }
    }
    val api = EiosApi(
      androidVersion = "15",
      version = "1.0.0",
      baseUrl = "https://api-next.kemsu.ru/".toHttpUrl(),
      client = client,
      photoLog = {},
      systemUserAgent = { systemWebViewSample },
      browser = true,
      acceptLanguage = {
        EiosAcceptLanguage.resolve(
          appLanguageTags = { appTags },
          systemLanguageTags = { systemTags },
        )
      },
    )
    try {
      val transport = api.SessionTransport()
      transport.send(EiosApi.WEB_PROFILE)
      api.photo("/api/storage/private/user-photos/sample.png", "token", sameOriginOnly = true)

      appTags = listOf("en-US")
      transport.send(EiosApi.OWN_SCHEDULE)

      appTags = emptyList()
      systemTags = listOf("en-US", "ru-RU")
      transport.send(EiosApi.WEB_AUTH + "refresh-token", body = buildJsonObject {})

      systemTags = listOf("und", "")
      transport.send(EiosApi.WEB_AUTH + "clear-tokens", body = buildJsonObject {})
      api.photo("/api/storage/private/user-photos/sample.png", "token", sameOriginOnly = true)

      assertEquals(
        listOf(
          listOf("ru-RU"),
          listOf("ru-RU"),
          listOf("en-US"),
          listOf("en-US,ru-RU;q=0.9"),
          null,
          null,
        ),
        seenLanguages,
      )
      assertEquals(List(6) { systemWebViewSample }, seenAgents)
      assertEquals(List(6) { null }, seenOrigins)
      val expectedReferer = if (BuildConfig.DEBUG) {
        "https://eios.kemsu.ru/"
      } else {
        null
      }
      assertEquals(List(6) { expectedReferer }, seenReferers)
    } finally {
      api.close()
    }
  }

  @Test
  fun wireDiagnosticsReportsOriginAbsenceAndAcceptLanguageWithoutLeakingHeaderValues() {
    val emitted = mutableListOf<String>()
    var resolvedLang = ResolvedAcceptLanguage("ru-RU,en-US;q=0.9", AcceptLanguageSource.SYSTEM)
    val identity = EiosClientIdentity(
      androidVersion = "15",
      appVersion = "1.0.0",
      systemUserAgent = { systemWebViewSample },
      acceptLanguageProvider = { resolvedLang },
    )
    val interceptor = EiosLoginDiagnostics(identity) { emitted += it }
    val client = OkHttpClient.Builder()
      .addInterceptor(interceptor)
      .addInterceptor { chain ->
        Response.Builder()
          .request(chain.request())
          .protocol(Protocol.HTTP_2)
          .code(200)
          .message("OK")
          .body("{}".toResponseBody())
          .build()
      }
      .build()

    client.newCall(
      Request.Builder()
        .url("https://api-next.kemsu.ru/api/security/auth/auth")
        .header("User-Agent", systemWebViewSample)
        .header("Accept-Language", "ru-RU,en-US;q=0.9")
        .post("{}".toRequestBody())
        .build(),
    ).execute().close()

    client.newCall(
      Request.Builder()
        .url("https://api-next.kemsu.ru/api/storage/private/user-photos/secret-name.jpg")
        .header("User-Agent", systemWebViewSample)
        .header("Referer", "https://private.invalid/hidden")
        .header("Origin", "https://should-not-leak.example")
        .header("Accept-Language", "secret-raw-header")
        .get()
        .build(),
    ).execute().close()

    resolvedLang = ResolvedAcceptLanguage(null, AcceptLanguageSource.ABSENT)
    client.newCall(
      Request.Builder()
        .url("https://api-next.kemsu.ru/api/person-area-user-info")
        .header("User-Agent", systemWebViewSample)
        .get()
        .build(),
    ).execute().close()

    client.newCall(
      Request.Builder()
        .url("https://api-next.kemsu.ru/api/schedule/integration/shedule")
        .header("User-Agent", systemWebViewSample)
        .addHeader("Accept-Language", "ru-RU")
        .addHeader("Accept-Language", "en-US")
        .get()
        .build(),
    ).execute().close()

    if (BuildConfig.DEBUG) {
      val wireLogs = emitted.filter { line -> !line.startsWith("SESSION ") }
      assertEquals(4, wireLogs.size)
      assertTrue(wireLogs[0].contains("referer=absent durationMs="))
      assertTrue(wireLogs[1].contains("referer=other"))
      assertTrue(emitted.none { "private.invalid" in it })
      assertTrue(wireLogs[0].contains("POST /api/security/auth/auth"))
      assertTrue(wireLogs[0].contains("origin=absent"))
      assertTrue(wireLogs[0].contains("source=system ua=webview"))
      assertTrue(wireLogs[0].contains("matches=true"))
      assertTrue(
        wireLogs[0].contains(
          "langSource=system lang=ru-RU,en-US;q=0.9 langCount=1 langMatches=true",
        ),
      )

      assertTrue(wireLogs[1].contains("GET /api/storage/{photoPath}"))
      assertTrue(wireLogs[1].contains("origin=present"))
      assertTrue(wireLogs[1].contains("lang=invalid langCount=1 langMatches=false"))
      assertFalse(wireLogs[1].contains("secret-name.jpg"))
      assertFalse(wireLogs[1].contains("should-not-leak.example"))
      assertFalse(wireLogs[1].contains("secret-raw-header"))

      assertTrue(wireLogs[2].contains("GET /api/person-area-user-info"))
      assertTrue(wireLogs[2].contains("langSource=absent lang=absent langCount=0 langMatches=true"))

      assertTrue(wireLogs[3].contains("GET /api/schedule/integration/shedule"))
      assertTrue(wireLogs[3].contains("lang=multiple langCount=2 langMatches=false"))
    }
  }

  private fun checkRequests(
    expected: String,
    provider: (() -> String?)? = null,
    afterInit: () -> Unit = {},
  ) = runBlocking {
    val posts = listOf(EiosApi.MOBILE_LOGIN_PATH, "/api/auth-by-code", "/api/refresh-token")
    val reads = listOf(
      "/api/security/users",
      "/api/personal-office/integration/userInfo",
      "/api/schedule/integration/teacherList",
      "/api/schedule/integration/getGroupSheduleTable",
    )
    val seen = mutableListOf<String>()
    val client = HttpClient(MockEngine) {
      configureEiosHttp()
      engine {
        addHandler { request ->
          val path = request.url.encodedPath
          seen += path
          assertEquals(
            listOf(expected),
            request.headers.getAll(HttpHeaders.UserAgent),
          )
          assertNull(request.headers["Origin"])
          when (path) {
            "/photo" -> respond(
              pngSignature,
              headers = headersOf(HttpHeaders.ContentType, "image/png"),
            )

            "/redirect" -> respond(
              "",
              HttpStatusCode.SeeOther,
              headersOf(HttpHeaders.Location, "/target"),
            )

            else -> respond("{}", headers = headersOf(HttpHeaders.ContentType, "application/json"))
          }
        }
      }
    }
    val api = EiosApi(
      "16",
      "1.2.3",
      "https://example.test/".toHttpUrl(),
      client,
      photoLog = {},
      systemUserAgent = provider,
    )
    try {
      afterInit()
      val transport = api.SessionTransport()
      for (path in posts) {
        transport.send(path, body = buildJsonObject {})
      }
      for (path in reads) {
        transport.send(path, token = "test")
      }
      transport.send("/redirect", body = buildJsonObject {})
      api.photo("/photo", "test", sameOriginOnly = true)
      assertEquals(posts + reads + listOf("/redirect", "/target", "/photo"), seen)
    } finally {
      api.close()
    }
  }
}
