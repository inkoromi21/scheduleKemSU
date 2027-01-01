package ru.schedulekemsu.app

import android.util.Log
import okhttp3.Interceptor
import okhttp3.Response

// Debug-only wire diagnostics. Never emit raw URLs, UA/device strings, arbitrary headers or bodies.
internal class EiosLoginDiagnostics(
  private val identity: EiosClientIdentity,
  private val emit: (String) -> Unit = { Log.d("KemsuAuthWire", it) }
) : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val response = chain.proceed(request)
    if (!BuildConfig.DEBUG || request.url.host != "api-next.kemsu.ru") {
      return response
    }
    safelyLogEios { logResponse(request, response) }
    return response
  }

  private fun logResponse(request: okhttp3.Request, response: Response) {
    val route = diagnosticRoute(request.url.encodedPath, response.code) ?: return
    val values = request.headers.values("User-Agent")
    val kind = userAgentKind(values)
    val mime = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
    val type = when (mime) {
      null -> "absent"
      "application/json", "application/problem+json", "text/json", "text/html", "text/plain" -> mime
      else -> "other"
    }
    val server = response.header("Server")?.substringBefore('/')?.lowercase()
    val product = when (server) {
      null -> "absent"
      "nginx", "cloudflare", "envoy", "apache", "openresty" -> server
      else -> "other"
    }
    val flags = listOf(
      "Via",
      "CF-Ray",
      "CF-Mitigated",
      "X-Cache",
      "X-Request-ID",
      "X-Envoy-Upstream-Service-Time",
      "WWW-Authenticate",
      "Retry-After",
      "Location"
    )
      .filter { response.header(it) != null }.joinToString(",").ifEmpty { "none" }
    val sentCookies = request.headers.values("Cookie")
      .flatMap { it.split(";") }
      .map { it.substringBefore("=").trim() }

    val receivedCookies = response.headers.values("Set-Cookie")
      .map { it.substringBefore("=").trim() }

    emit(
      "SESSION status=${response.code} " +
        "sentAccess=${"accessToken" in sentCookies} " +
        "sentRefresh=${"refreshToken" in sentCookies} " +
        "receivedAccess=${"accessToken" in receivedCookies} " +
        "receivedRefresh=${"refreshToken" in receivedCookies} " +
        "tokenHeader=${request.header("x-access-token") != null}"
    )

    val source = if (identity.usesFallback) {
      "fallback"
    } else {
      "system"
    }
    val origin = if (request.headers.values("Origin").isEmpty()) {
      "absent"
    } else {
      "present"
    }
    val referer = when (request.headers.values("Referer")) {
      emptyList<String>() -> "absent"
      listOf("https://eios.kemsu.ru/") -> "expected"
      else -> "other"
    }
    val ms = (response.receivedResponseAtMillis - response.sentRequestAtMillis).coerceAtLeast(0)
    val langValues = request.headers.values("Accept-Language")
    val resolvedLang = identity.resolveAcceptLanguage()
    val expectedLangValues = listOfNotNull(resolvedLang.headerValue)
    val langValue = formatLangForDiagnostics(langValues)
    val langMatches = langValues == expectedLangValues
    val method = if (request.method == "POST") {
      "POST"
    } else {
      "GET"
    }
    emit(
      "$method $route status=${response.code} source=$source ua=$kind count=${values.size} " +
        "matches=${values == listOf(identity.userAgent)} origin=$origin " +
        "langSource=${resolvedLang.source.wireLabel} lang=$langValue " +
        "langCount=${langValues.size} langMatches=$langMatches type=$type " +
        "server=$product present=$flags protocol=${response.protocol} " +
        "referer=$referer durationMs=$ms",
    )
  }

  private fun diagnosticRoute(path: String, status: Int): String? = when (path) {
    "/api/security/auth/auth" -> "/api/security/auth/auth"

    "/api/schedule/integration/groupSchedule",
    "/api/schedule/integration/prepScheduleById",
    "/api/schedule/integration/teacherList2",
    "/api/schedule/integration/facultyList",
    "/api/schedule/integration/groupList",
    "/api/schedule/integration/currentDayInfo",
    "/api/security/users/photo",
    EiosApi.OWN_SCHEDULE,
    EiosApi.WEB_PROFILE,
    "/api/security/auth/auth-by-code",
    "/api/security/auth/refresh-token",
    "/api/security/auth/clear-tokens" -> path

    "/api/auth" -> "/api/auth"

    "/api/auth-by-code" -> "/api/auth-by-code"

    "/api/refresh-token" -> "/api/refresh-token"

    "/api/security/users" -> "/api/security/users"

    else -> fallbackRoute(path, status)
  }

  private fun userAgentKind(values: List<String>): String {
    val ua = values.singleOrNull().orEmpty()
    return when {
      values.size != 1 -> "missing_or_multiple"
      ua.contains("Dart ") || ua.contains("kemsuMobile") -> "legacy"
      ua.contains("Mozilla/") && ua.contains("; wv)") && ua.contains("Chrome/") -> "webview"
      ua.contains("Mozilla/") && ua.contains("Chrome/") -> "chromium"
      ua.contains("Mozilla/") && ua.contains("Safari/") -> "safari"
      ua.startsWith("KemsuSchedule/") -> "native"
      ua.startsWith("okhttp/") -> "okhttp"
      else -> "other"
    }
  }

  private fun formatLangForDiagnostics(values: List<String>): String = when {
    values.isEmpty() -> "absent"
    values.size > 1 -> "multiple"
    EiosAcceptLanguage.isValidFormattedHeader(values.single()) -> values.single()
    else -> "invalid"
  }

  private fun fallbackRoute(path: String, status: Int): String? = when {
    path.startsWith("/api/storage/") -> "/api/storage/{photoPath}"
    status == 403 -> "other"
    else -> null
  }
}
