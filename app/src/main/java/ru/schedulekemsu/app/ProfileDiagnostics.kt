package ru.schedulekemsu.app

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.PKIXReason
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLProtocolException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

// Only diagnostic formatting and output belong here. Keep transport and parsing outside.
internal fun safelyLogEios(block: () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // A failed logger must not change the result or trigger another log attempt.
    }
}

internal fun androidEiosLog(tag: String, message: String) {
    Log.d(tag, message)
}

internal enum class ProfileRequest(val label: String, val path: String) {
    IDENTITY("identity", EiosSessionManager.PROFILE),
    OWN_GROUPS("own_groups", "/api/schedule/integration/${Catalog.OWN.method}"),
    EMPLOYEE_INFO("employee_info", "/api/personal-office/integration/empInfo"),
    USER_INFO("user_info", "/api/personal-office/integration/userInfo")
}

internal object ProfileDiagnostics : AbstractCoroutineContextElement(Key) {
    internal object Key : CoroutineContext.Key<ProfileDiagnostics>

    suspend fun request(path: String): ProfileRequest? =
        if (BuildConfig.DEBUG && currentCoroutineContext()[Key] != null) {
            ProfileRequest.entries.firstOrNull { it.path == path }
        } else null

    // Log only fixed labels, numeric diagnostic values and field presence.
    fun log(stage: String, event: String) {
        if (BuildConfig.DEBUG) safelyLogEios { androidEiosLog("KemsuProfile", "$stage $event") }
    }

    fun logStudyYears(groups: List<OwnGroup>) {
        if (!BuildConfig.DEBUG) return
        for (group in groups) {
            group.studyYear?.let { log("own_groups", "studyYear=$it") }
        }
    }

    fun failure(error: Throwable): String = when (error) {
        is EiosAuthFailure -> error.problem.name
        is EiosRecoveryCodeRequired -> "recovery_code_required"
        is EiosSessionUnavailable -> "session_unavailable"
        is EiosTransientFailure -> "transient_eios"
        is EiosInvalidResponse -> "invalid_response"
        is AuthStorageUnavailable -> "storage_unavailable"
    is AuthSessionLost -> "session_lost"
    is LocalStorageFailure -> "storage_failure"
        is EiosError -> "eios_error"
        is SocketTimeoutException -> "timeout"
        is UnknownHostException -> "dns"
        is SSLException -> "tls"
        is IOException -> "io"
        is SerializationException -> "invalid_shape"
        is IllegalArgumentException -> "invalid_argument"
        else -> "unexpected"
    }

    fun logTlsFailure(stage: String, error: IOException) {
        if (!BuildConfig.DEBUG || error !is SSLException) return
        val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
        val validation = causes.filterIsInstance<CertPathValidatorException>().firstOrNull()
        val reason = when {
            validation?.reason == PKIXReason.NO_TRUST_ANCHOR ||
                validation?.message?.contains("Trust anchor for certification path not found", ignoreCase = true) == true ->
                "trust_anchor_missing"
            validation?.reason == CertPathValidatorException.BasicReason.EXPIRED ||
                causes.any { it is CertificateExpiredException } -> "certificate_expired"
            validation?.reason == CertPathValidatorException.BasicReason.NOT_YET_VALID ||
                causes.any { it is CertificateNotYetValidException } -> "certificate_not_yet_valid"
            validation != null -> "certificate_path"
            causes.any { it is CertificateException } -> "certificate"
            error is SSLPeerUnverifiedException &&
                error.message?.startsWith("Hostname ") == true && error.message?.contains(" not verified") == true ->
                "hostname_mismatch"
            error is SSLPeerUnverifiedException -> "peer_verification"
            causes.any { it is SSLProtocolException } -> "protocol"
            error is SSLHandshakeException -> "handshake"
            else -> "other_tls"
        }
        log(stage, "tls_exception=${error.javaClass.simpleName} " +
            "tls_cause=${(validation ?: causes.last()).javaClass.simpleName} tls_reason=$reason")
    }

    fun shape(element: JsonElement?): String = when (element) {
        null -> "missing"
        JsonNull -> "null"
        is JsonArray -> when {
            element.isEmpty() -> "empty_array"
            element.all { it is JsonObject } -> "object_array"
            else -> "invalid_array_items"
        }
        is JsonObject -> "object"
        is JsonPrimitive -> if (element.isString) "string" else "non_string_scalar"
    }
}
