package ru.schedulekemsu.app

import io.ktor.http.HttpHeaders
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.TimeUnit

internal fun OkHttpClient.Builder.configureEiosTransport(identity: EiosClientIdentity) {
    // Debug uses OkHttp's default TLS negotiation (h2, http/1.1) on the shared client.
    if (!BuildConfig.DEBUG) protocols(listOf(Protocol.HTTP_1_1))
    connectTimeout(15, TimeUnit.SECONDS)
    readTimeout(20, TimeUnit.SECONDS)
    writeTimeout(0, TimeUnit.SECONDS)
    disableImplicitRetries()
    if (BuildConfig.DEBUG) addNetworkInterceptor(EiosLoginDiagnostics(identity))
    followRedirects(false)
    followSslRedirects(false)
}

private class MisdirectedRequest
private class OriginalRetryAfter(val values: List<String>)

internal fun OkHttpClient.Builder.disableImplicitRetries() {
    // Covers connection failures and 408. OkHttp 5.3.2 handles 421 and 503 separately.
    retryOnConnectionFailure(false)

    // The network interceptor runs inside OkHttp's follow-up logic. Keep numeric
    // Retry-After values on this call only, so OkHttp cannot replay a GET or POST
    // on zero (or overflow its Int parser on a long delay).
    addNetworkInterceptor { chain ->
        val response = chain.proceed(chain.request())
        // On a coalesced HTTP/2 connection OkHttp can replay even a POST on 421.
        // Hide this status only from the follow-up interceptor, then restore it below.
        if (BuildConfig.DEBUG && response.protocol == Protocol.HTTP_2 && response.code == 421) {
            chain.call().tag(MisdirectedRequest::class) { MisdirectedRequest() }
            return@addNetworkInterceptor response.newBuilder().code(400).build()
        }
        val delay = response.header(HttpHeaders.RetryAfter)
        if (response.code != 503 || delay.isNullOrEmpty() || !delay.all { it in '0'..'9' }) {
            return@addNetworkInterceptor response
        }
        chain.call().tag(OriginalRetryAfter::class) {
            OriginalRetryAfter(response.headers.values(HttpHeaders.RetryAfter))
        }
        response.newBuilder().removeHeader(HttpHeaders.RetryAfter).build()
    }

    // Outside OkHttp's follow-up logic, return the original values to Ktor.
    // Leave the status, body, cookies and all other headers untouched.
    addInterceptor { chain ->
        val response = chain.proceed(chain.request())
        if (BuildConfig.DEBUG && chain.call().tag(MisdirectedRequest::class) != null) {
            return@addInterceptor response.newBuilder().code(421).build()
        }
        val saved = chain.call().tag(OriginalRetryAfter::class) ?: return@addInterceptor response
        response.newBuilder().apply {
            for (value in saved.values) addHeader(HttpHeaders.RetryAfter, value)
        }.build()
    }
}
