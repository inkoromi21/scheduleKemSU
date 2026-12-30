package ru.schedulekemsu.app

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException

// Keep the original values for later parsing. Raw headers must never be logged.
internal class NetworkHttpInfo(
    val status: Int,
    val retryAfter: String? = null,
    val serverDate: String? = null
)

internal class InvalidPhoto : IOException()

// Preserve the photo API's IOException contract.
internal class PhotoHttpFailure(val http: NetworkHttpInfo) : IOException()

internal enum class NetworkFailureKind {
    UNAUTHORIZED, FORBIDDEN, NOT_FOUND, REQUEST_TIMEOUT, RATE_LIMITED, SERVER, OTHER_HTTP,
    OFFLINE, DNS, TIMEOUT, TLS, PROTOCOL, CONNECTION_SECURITY, IO, INVALID_RESPONSE,
  AUTHORIZATION,
  SERVICE_UNAVAILABLE,
  STORAGE,
  OTHER,
}

// Diagnostic classification only. No retry or session decisions are made here.
internal class NetworkFailure private constructor(
    val kind: NetworkFailureKind,
    val http: NetworkHttpInfo?,
    val authProblem: EiosAuthProblem?
) {
    val isTransportFailure get() = kind == NetworkFailureKind.TIMEOUT ||
        kind == NetworkFailureKind.IO || kind == NetworkFailureKind.DNS

    companion object {
        fun classify(error: Exception): NetworkFailure {
            val causes = generateSequence<Throwable>(error) { it.cause }.take(32).toList()
            causes.filterIsInstance<CancellationException>().firstOrNull()?.let { throw it }
            val http = causes.firstNotNullOfOrNull {
                when (it) {
                    is EiosError -> it.http
                    is PhotoHttpFailure -> it.http
                    else -> null
                }
            }
            val problem = causes.filterIsInstance<EiosAuthFailure>().firstOrNull()?.problem
            val kind = when {
                http != null && http.status !in 200..299 -> httpKind(http.status)

        isLocalStorageCause(causes) -> NetworkFailureKind.STORAGE

        causes.any {
          it is SSLException ||
            it is CertificateException ||
            it is CertPathValidatorException
        } -> NetworkFailureKind.TLS
                causes.any { it is ProtocolException } -> NetworkFailureKind.PROTOCOL
                causes.any { it is EiosConnectionSecurityFailure } -> NetworkFailureKind.CONNECTION_SECURITY
                causes.any { it is EiosInvalidResponse || it is InvalidPhoto || it is SerializationException } -> NetworkFailureKind.INVALID_RESPONSE
                problem == EiosAuthProblem.OFFLINE -> NetworkFailureKind.OFFLINE
                causes.any { it is SocketTimeoutException || it is ConnectTimeoutException || it is HttpRequestTimeoutException } ->
                    NetworkFailureKind.TIMEOUT
                causes.any { it is UnknownHostException } -> NetworkFailureKind.DNS
                causes.any { it is IOException } -> NetworkFailureKind.IO
                problem == EiosAuthProblem.SERVICE_UNAVAILABLE -> NetworkFailureKind.SERVICE_UNAVAILABLE
                causes.any { it is EiosSessionUnavailable } -> NetworkFailureKind.AUTHORIZATION
                else -> NetworkFailureKind.OTHER
            }
            return NetworkFailure(kind, http, problem)
        }

    private fun isLocalStorageCause(causes: List<Throwable>): Boolean = causes.any { cause ->
      cause is AuthStorageUnavailable ||
        cause is AuthSessionLost ||
        cause is LocalStorageFailure
    }

        private fun httpKind(status: Int) = when (status) {
            401 -> NetworkFailureKind.UNAUTHORIZED
            403 -> NetworkFailureKind.FORBIDDEN
            404 -> NetworkFailureKind.NOT_FOUND
            408 -> NetworkFailureKind.REQUEST_TIMEOUT
            429 -> NetworkFailureKind.RATE_LIMITED
            in 500..599 -> NetworkFailureKind.SERVER
            else -> NetworkFailureKind.OTHER_HTTP
        }
    }
}
