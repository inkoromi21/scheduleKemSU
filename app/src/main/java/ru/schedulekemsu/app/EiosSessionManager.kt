package ru.schedulekemsu.app

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okio.ByteString.Companion.decodeBase64
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal open class EiosError(message: String) : Exception(message)

internal class EiosHttpFailure(val status: Int) : EiosError("ЭИОС вернула ошибку расписания (HTTP $status).")

internal class EiosTransientFailure(val retryAfter: String? = null) : EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE)

internal class EiosInvalidResponse : EiosError("ЭИОС вернула некорректный ответ.")

internal class EiosConnectionSecurityFailure(
    cause: Throwable, message: String = "Не удалось установить защищённое соединение с ЭИОС."
) : EiosError(message) {
    init { initCause(cause) }
}

internal open class EiosSessionUnavailable(
    message: String = "Не удалось получить расписание из ЭИОС. Попробуйте позже."
) : EiosError(message)

internal class EiosRecoveryCodeRequired : EiosSessionUnavailable()

@Serializable
internal enum class AccountType { STUDENT, TEACHER }

@Serializable
internal class Session(
    val login: String,
    val access: String?,
    val refresh: String?,
    val teacherName: String?,
    val password: String? = null,
    val accountType: AccountType? = null,
    val cookies: List<String> = emptyList(),
    val passwordRejected: Boolean = false
) {
    // Older sessions stored the name only for employee accounts.
    val role get() = accountType ?: teacherName?.let { AccountType.TEACHER }

    fun withTokens(access: String?, refresh: String?) =
        Session(login, access, refresh, teacherName, password, accountType, cookies, passwordRejected)

    fun asStudent() = Session(login, access, refresh, null, password, AccountType.STUDENT, cookies, passwordRejected)

    fun withCookies(saved: List<String>) =
        if (saved == cookies) this else Session(login, access, refresh, teacherName, password, accountType, saved, passwordRejected)

    fun withPasswordRejected() =
        Session(login, access, refresh, teacherName, password, accountType, cookies, passwordRejected = true)

    fun withRecoveredProfile(previous: Session): Session =
        if (role != null) this else Session(login, access, refresh, previous.teacherName, password, previous.accountType, cookies)

    fun withProfile(profile: JsonObject?): Session {
        profile ?: return this
        val type = when (profile.text("userType")?.trim()?.lowercase()) {
            "обучающийся" -> AccountType.STUDENT
            "сотрудник" -> AccountType.TEACHER
            else -> return this
        }
        val name = if (type == AccountType.TEACHER) {
            listOfNotNull(profile.text("lastName"), profile.text("firstName"), profile.text("middleName"))
                .map(String::trim).filter(String::isNotEmpty).joinToString(" ").ifEmpty { teacherName }
        } else null
        return Session(login, access, refresh, name, password, type, cookies, passwordRejected)
    }
}

internal class EiosSessionManager(
    private val api: EiosApi,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val saveSession: suspend (Session) -> Unit
) {
    private val lock = Mutex()
    private val authState = MutableStateFlow(EiosAuthState())
    val authorization = authState.asStateFlow()

    private class CodeChallenge(val transport: EiosApi.SessionTransport, val resendAvailableAt: TimeMark)
    private class RecoveryChallenge(val code: CodeChallenge, val password: String)

    // Each token rotation gets its own cookies, so late replies cannot change the new session.
    private data class Active(
        val session: Session,
        val transport: EiosApi.SessionTransport,
        val account: Any = Any(),
        val rejected: Boolean = false,
        val recoveryRequired: Boolean = false,
        val recoveryChallenge: RecoveryChallenge? = null
    ) {
        val needsRenewal get() =
            recoveryRequired || recoveryChallenge != null || session.passwordRejected || rejected ||
                session.access == null || session.access.isExpiredJwt()
    }

    private class RecoveryFailure(val account: Any, val error: Exception)

    @Volatile private var active: Active? = null
    @Volatile private var recoveryFailure: RecoveryFailure? = null
    private var challenge: CodeChallenge? = null

    // A token rotation must let concurrent reads finish with their original transport.
    // Reserve it before dropping the auth mutex, including the gap before send() starts.
    private val protectedReads = mutableMapOf<EiosApi.SessionTransport, Int>()

    @Synchronized
    private fun retainRead(source: Active) {
        protectedReads[source.transport] = (protectedReads[source.transport] ?: 0) + 1
    }

    @Synchronized
    private fun releaseRead(transport: EiosApi.SessionTransport) {
        val remaining = protectedReads.getValue(transport) - 1
        if (remaining == 0) {
            protectedReads.remove(transport)
            releaseIfUnused(transport)
        } else protectedReads[transport] = remaining
    }

    @Synchronized
    private fun releaseIfUnused(transport: EiosApi.SessionTransport) {
        val current = active
        if (transport !== current?.transport && transport !== current?.recoveryChallenge?.code?.transport &&
            transport !== challenge?.transport && transport !in protectedReads
        ) transport.invalidate()
    }

    // Called under lock or during initial restore. Never join requests under the auth mutex.
    @Synchronized
    private fun replaceState(next: Active?, pending: CodeChallenge? = challenge) {
        val previous = active
        val previousCode = challenge
        active = next
        challenge = pending
        if (previous?.account !== next?.account) {
            // Logout and account replacement still cancel reads, including earlier token generations.
            protectedReads.keys.toList().forEach { it.invalidate() }
        }
        previous?.transport?.let(::releaseIfUnused)
        previous?.recoveryChallenge?.code?.transport?.let(::releaseIfUnused)
        previousCode?.transport?.let(::releaseIfUnused)
    }

    private suspend inline fun <T> withCandidate(
        transport: EiosApi.SessionTransport, action: (EiosApi.SessionTransport) -> T
    ): T = try {
        action(transport)
    } finally {
        releaseIfUnused(transport)
    }

    // The caller restores local data before starting network operations.
    var session: Session?
        get() = active?.session
        set(value) {
            if (value !== active?.session || (value == null && challenge != null)) {
                replaceState(value?.let { Active(it, api.SessionTransport(it.cookies)) }, null)
                recoveryFailure = null
                publishAuthorization()
            }
        }

    suspend fun login(login: String, password: String): Session? = authOperation {
        withCandidate(api.SessionTransport()) { transport ->
            val signedIn = signIn(transport, login, password)
            if (signedIn == null) {
                replaceState(active, CodeChallenge(transport, clock.markNow() + 5.minutes))
                null
            } else {
                replaceState(active, null)
                persist(Active(signedIn, transport)).session
            }
        }
    }

    suspend fun confirm(login: String, code: String, password: String): Session = authOperation {
        withCandidate(challenge?.transport ?: api.SessionTransport()) { transport ->
            val signedIn = confirmCode(transport, login, code, password)
            // Transfer ownership to the candidate until persistence succeeds.
            challenge = null
            persist(Active(signedIn, transport)).session
        }
    }

    suspend fun confirmRecovery(code: String): Session = authOperation {
        val current = active ?: throw EiosSessionUnavailable()
        val pending = current.recoveryChallenge ?: throw EiosSessionUnavailable()
        val transport = pending.code.transport
        val signedIn = confirmCode(transport, current.session.login, code, pending.password)
        completeRecovery(current, transport, signedIn).session
    }

    suspend fun requestRecoveryCode(): Session? = authOperation {
        val current = active ?: throw EiosSessionUnavailable()
        val pending = current.recoveryChallenge
        if (pending?.code?.resendAvailableAt?.hasNotPassedNow() == true) return@authOperation null
        val password = pending?.password ?: current.session.password?.takeIf { current.recoveryRequired }
            ?: throw EiosSessionUnavailable()
        signInAgain(current, password, resolveProfile = true)?.session
    }

    suspend fun replacePassword(password: String): Session? = authOperation {
        val current = active ?: throw EiosSessionUnavailable()
        if (!current.session.passwordRejected || current.recoveryChallenge != null) throw EiosSessionUnavailable()
        signInAgain(current, password, resolveProfile = true)?.session
    }

    private suspend fun confirmCode(
        transport: EiosApi.SessionTransport, login: String, code: String, password: String
    ): Session {
        val body = request(verifyingCode = true) {
            transport.send("/api/auth-by-code", body = buildJsonObject {
                put("login", login)
                put("code", code)
                put("lifetime", "5m")
            })
        }
        return signedInSession(transport, body, login, password)
    }

    suspend fun cancelLogin() = authOperation { replaceState(active, null) }

    suspend fun logout(clearAccount: suspend () -> Unit) = lock.withLock {
        withContext(NonCancellable) {
            replaceState(null, null)
            recoveryFailure = null
            publishAuthorization()
            clearAccount()
        }
    }

    suspend fun restoreSession() = observeAuthorization {
        val seenFailure = recoveryFailure
        val restored = active ?: return@observeAuthorization
        if (restored.session.role == null) {
            authorized(PROFILE, emptyMap())
        } else {
            lock.withLock {
                val current = sameAccount(restored)
                if (current.needsRenewal) recover(current, seenFailure, resolveProfile = true)
            }
        }
        Unit
    }

    suspend fun recognizeStudent(expected: Session): Session = lock.withLock {
        val current = active ?: throw EiosSessionUnavailable()
        if (current.session === expected && expected.role == null) {
            persist(current.copy(session = expected.asStudent())).session
        } else current.session
    }

    suspend fun read(path: String, query: Map<String, Int>): JsonObject = observeAuthorization {
        val diagnostic = ProfileDiagnostics.request(path)
        diagnostic?.let { ProfileDiagnostics.log(it.label, "read_start") }
        val reply = authorized(path, query) ?: throw EiosInvalidResponse()
        when {
            reply.isServiceUnavailable() -> throw EiosTransientFailure(reply.retryAfter)
            reply.status == 401 -> throw EiosError("ЭИОС не подтвердила данные входа (HTTP 401).")
            reply.status == 404 -> throw EiosHttpFailure(reply.status)
            reply.status !in 200..299 -> throw EiosError("ЭИОС вернула ошибку расписания (HTTP ${reply.status}).")
        }
        val body = reply.body?.also {
            diagnostic?.let { ProfileDiagnostics.log(it.label, "parsed_body=true") }
        } ?: throw EiosInvalidResponse()
        if (body.flag("success") == false) {
            diagnostic?.let { ProfileDiagnostics.log(it.label, "api_rejected") }
            throw EiosError("ЭИОС отклонила запрос расписания.")
        }
        body
    }

    private suspend fun authorized(path: String, query: Map<String, Int>): EiosReply? {
        val diagnostic = ProfileDiagnostics.request(path)
        val seenFailure = recoveryFailure
        val startedWith = active ?: throw EiosError("Войдите в ЭИОС.")
        val profile = path == PROFILE
        val (first, renewedBeforeRequest) = lock.withLock {
            val current = sameAccount(startedWith)
            val selected = if (current.needsRenewal) {
                diagnostic?.let { ProfileDiagnostics.log(it.label, "renew_before_request") }
                recover(current, seenFailure, resolveProfile = !profile) to true
            } else current to false
            retainRead(selected.first)
            selected
        }

        val reply = sendProtected(first, path, query)
        if (reply?.hasExpiredToken() != true) return acceptReply(first, reply, profile)

        diagnostic?.let { ProfileDiagnostics.log(it.label, "expired_token_reply") }
        val retry = lock.withLock {
            val current = reject(first)
            if (renewedBeforeRequest) throw EiosAuthFailure(EiosAuthProblem.SESSION_EXPIRED)
            if (current.transport !== first.transport && current.rejected && current.session.access != null) {
                throw EiosAuthFailure(EiosAuthProblem.SESSION_EXPIRED)
            }
            val selected = if (current.needsRenewal) {
                recover(current, seenFailure, resolveProfile = !profile)
            } else current
            retainRead(selected)
            selected
        }
        diagnostic?.let { ProfileDiagnostics.log(it.label, "retry_after_expiration") }
        val retried = sendProtected(retry, path, query)
        if (retried?.hasExpiredToken() == true) {
            lock.withLock { reject(retry) }
            throw EiosAuthFailure(EiosAuthProblem.SESSION_EXPIRED)
        }
        return acceptReply(retry, retried, profile)
    }

    private suspend fun sendProtected(source: Active, path: String, query: Map<String, Int>): EiosReply? = try {
        val access = checkNotNull(source.session.access)
        if (path == PROFILE) readProfile(source.transport, access)
        else source.transport.send(path, query, token = access)
    } finally {
        releaseRead(source.transport)
    }

    private suspend fun acceptReply(source: Active, reply: EiosReply?, profile: Boolean): EiosReply? = lock.withLock {
        val current = sameAccount(source)
        if (current.recoveryRequired || current.recoveryChallenge != null) throw EiosRecoveryCodeRequired()
        if (current.transport === source.transport && !current.rejected && reply != null && reply.status in 200..299) {
            val updated = current.session
                .withProfile(if (profile) profileBody(reply) else null)
                .withCookies(current.transport.snapshotCookies())
            if (updated !== current.session) persist(current.copy(session = updated))
        }
        reply
    }

    private fun sameAccount(expected: Active): Active =
        active?.takeIf { it.account === expected.account } ?: throw EiosSessionUnavailable()

    private fun reject(source: Active): Active {
        val current = sameAccount(source)
        if (current.transport !== source.transport) return current
        return current.copy(rejected = true).also { active = it }
    }

    private suspend fun recover(current: Active, seenFailure: RecoveryFailure?, resolveProfile: Boolean): Active {
        if (current.recoveryRequired || current.recoveryChallenge != null) throw EiosRecoveryCodeRequired()
        if (current.session.passwordRejected) throw EiosAuthFailure(EiosAuthProblem.PASSWORD_REJECTED)
        recoveryFailure?.takeIf { it !== seenFailure && it.account === current.account }?.let { throw it.error }
        try {
            val updated = renew(current, resolveProfile)
            recoveryFailure = null
            return updated
        } catch (error: EiosTransientFailure) {
            throw error
        } catch (error: EiosSessionUnavailable) {
            recoveryFailure = RecoveryFailure(current.account, error)
            throw error
        } catch (error: AuthStorageUnavailable) {
            recoveryFailure = RecoveryFailure(current.account, error)
            throw error
        }
    }

    private suspend fun renew(current: Active, resolveProfile: Boolean): Active {
        val previous = current.session
        withCandidate(api.SessionTransport(current.transport.snapshotCookies())) { refreshTransport ->
            val refreshed = refresh(refreshTransport, previous)
            if (refreshed != null) {
                val updated = persist(current.copy(session = refreshed, transport = refreshTransport, rejected = false))
                if (!resolveProfile || refreshed.role != null) return updated
                val profile = readProfile(refreshTransport, checkNotNull(refreshed.access))
                val session = refreshed.withProfile(profileBody(profile)).withCookies(refreshTransport.snapshotCookies())
                return if (session === refreshed) updated else persist(updated.copy(session = session))
            }
        }

        if (previous.password == null) {
            requireNewPassword(current)
            throw EiosSessionUnavailable("Для обновления расписания введите актуальный пароль ЭИОС.")
        }
        // A password sign-in can send an email. The ViewModel starts it on a manual refresh.
        active = current.copy(recoveryRequired = true)
        throw EiosRecoveryCodeRequired()
    }

    private suspend fun signInAgain(current: Active, password: String, resolveProfile: Boolean): Active? =
        withCandidate(api.SessionTransport()) { authTransport ->
            val signedIn = try {
                signIn(authTransport, current.session.login, password, resolveProfile)
            } catch (error: EiosAuthFailure) {
                if (error.problem == EiosAuthProblem.PASSWORD_REJECTED) requireNewPassword(current)
                throw error
            }
            if (signedIn == null) {
                val code = CodeChallenge(authTransport, clock.markNow() + 5.minutes)
                replaceState(current.copy(recoveryRequired = false, recoveryChallenge = RecoveryChallenge(code, password)))
                null
            } else completeRecovery(current, authTransport, signedIn)
        }

    private suspend fun requireNewPassword(current: Active) {
        val updated = current.copy(
            session = current.session.withPasswordRejected(), recoveryRequired = false, recoveryChallenge = null
        )
        replaceState(updated)
        if (!current.session.passwordRejected) persist(updated)
    }

    private suspend fun completeRecovery(
        current: Active, transport: EiosApi.SessionTransport, signedIn: Session
    ): Active {
        val updated = signedIn.withRecoveredProfile(current.session)
        return persist(current.copy(
            session = updated, transport = transport, rejected = false,
            recoveryRequired = false, recoveryChallenge = null
        )).also { recoveryFailure = null }
    }

    private suspend fun persist(updated: Active): Active = withContext(NonCancellable) {
        saveSession(updated.session)
        replaceState(updated)
        updated
    }

    private suspend fun refresh(transport: EiosApi.SessionTransport, current: Session): Session? {
        val access = current.access ?: return null
        val refresh = current.refresh?.takeIf(String::isNotEmpty) ?: return null
        val response = transport.send("/api/refresh-token", token = access, body = buildJsonObject {
            put("accessToken", access)
            put("refreshToken", refresh)
        })
        if (response.status in setOf(400, 401, 403, 404, 405, 501)) return null
        if (response.status !in 200..299) {
            if (response.isServiceUnavailable()) throw EiosTransientFailure(response.retryAfter)
            throw EiosError("ЭИОС не обновила сессию (HTTP ${response.status}).")
        }
        val body = response.body ?: return null
        if (body.flag("success") == false) return null
        val nextAccess = body.text("accessToken")?.takeIf { it.isNotBlank() && !it.isExpiredJwt() } ?: return null
        val nextRefresh = body.text("refreshToken")?.takeIf(String::isNotBlank) ?: return null
        return current.withTokens(nextAccess, nextRefresh)
            .withProfile(body["userInfo"] as? JsonObject)
            .withCookies(transport.snapshotCookies())
    }

    private suspend fun signIn(
        transport: EiosApi.SessionTransport, login: String, password: String, resolveProfile: Boolean = true
    ): Session? {
        val body = request(verifyingPassword = true) {
            transport.send("/api/auth", body = buildJsonObject {
                put("login", login)
                put("password", password)
                put("lifetime", "5m")
            })
        }
        return if (body.flag("twoFactorAuthEnabled") == true) null
        else signedInSession(transport, body, login, password, resolveProfile)
    }

    private suspend fun signedInSession(
        transport: EiosApi.SessionTransport, body: JsonObject, login: String, password: String,
        resolveProfile: Boolean = true
    ): Session {
        if (body.flag("success") == false) throw EiosError("ЭИОС отклонила вход.")
        val access = body.text("accessToken")?.takeIf { it.isNotBlank() && !it.isExpiredJwt() }
            ?: throw EiosError("ЭИОС не вернула действующий токен сессии.")
        val profile = if (resolveProfile) profileBody(readProfile(transport, access)) else null
        return Session(login, access, body.text("refreshToken"), null, password)
            .withProfile(body["userInfo"] as? JsonObject)
            .withProfile(profile)
            .withCookies(transport.snapshotCookies())
    }

    private suspend fun readProfile(
        transport: EiosApi.SessionTransport, access: String, optional: Boolean = true
    ): EiosReply? {
        try {
            val response = withTimeoutOrNull(5_000L) { transport.send(PROFILE, token = access) }
            if (response == null) {
                ProfileDiagnostics.request(PROFILE)?.let { ProfileDiagnostics.log(it.label, "read_timeout") }
            }
            if (response != null && (optional || !response.isServiceUnavailable())) return response
            if (!optional) throw EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE)
        } catch (error: EiosAuthFailure) {
            if (!optional) throw error
        }
        return null
    }

    private fun profileBody(response: EiosReply?): JsonObject? =
        response?.takeIf { it.status in 200..299 }?.body?.takeUnless { it.flag("success") == false }

    private suspend fun request(
        verifyingCode: Boolean = false, verifyingPassword: Boolean = false, send: suspend () -> EiosReply
    ): JsonObject {
        val response = send()
        if (response.isServiceUnavailable()) throw EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE)
        if (verifyingCode) rejectInvalidCode(response)
        if (verifyingPassword && response.rejectsPassword()) {
            throw EiosAuthFailure(EiosAuthProblem.PASSWORD_REJECTED)
        }
        if (response.status !in 200..299) {
            val reason = when (response.status) {
                400 -> "ЭИОС не приняла запрос"
                401 -> if (verifyingCode) "ЭИОС не подтвердила код входа" else "ЭИОС не подтвердила данные входа"
                403 -> "ЭИОС отказала в доступе"
                else -> "Ошибка ответа ЭИОС"
            }
            throw EiosError("$reason (HTTP ${response.status}).")
        }
        return response.body ?: throw EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE)
    }

    private fun EiosReply.rejectsPassword(): Boolean {
        if (status == 401) return true
        if (status !in setOf(400, 403, 422) && body?.flag("success") != false) return false
        val message = body?.text("message").orEmpty().lowercase()
        return listOf("invalid password", "incorrect password", "wrong password", "invalid credentials",
            "неверный пароль", "неправильный пароль", "неверный логин или пароль").any { it in message }
    }

    private fun rejectInvalidCode(response: EiosReply) {
        val body = response.body
        val rejected = response.status in setOf(400, 401, 403, 410, 422) ||
            (response.status in 200..299 && body != null &&
                (body.flag("success") == false || body.text("accessToken").isNullOrBlank()))
        if (!rejected) return
        val message = body?.text("message").orEmpty().lowercase().replace('ё', 'е')
        if (response.status == 410 || listOf("expired", "просроч", "истек").any { it in message }) {
            throw EiosAuthFailure(EiosAuthProblem.CODE_EXPIRED)
        }
        val status = if (response.status in 200..299) "" else " (HTTP ${response.status})"
        throw EiosAuthFailure(EiosAuthProblem.CODE_REJECTED, "ЭИОС не подтвердила код входа$status.")
    }

    private suspend fun <T> authOperation(action: suspend () -> T): T =
        observeAuthorization { lock.withLock { action() } }

    private suspend fun <T> observeAuthorization(action: suspend () -> T): T {
        val account = active?.account
        try {
            return action().also { lock.withLock { publishAuthorization() } }
        } catch (error: EiosAuthFailure) {
            lock.withLock {
                if (active?.account === account) publishAuthorization(error.problem)
            }
            throw error
        } catch (error: EiosRecoveryCodeRequired) {
            lock.withLock { publishAuthorization() }
            throw error
        } catch (error: AuthStorageUnavailable) {
            lock.withLock { publishAuthorization() }
            throw error
        } catch (error: EiosSessionUnavailable) {
            lock.withLock { publishAuthorization() }
            throw error
        }
    }

    private fun publishAuthorization(problem: EiosAuthProblem? = null) {
        val current = active
        val phase = when {
            current?.recoveryChallenge != null || (current == null && challenge != null) -> EiosAuthPhase.CODE_REQUIRED
            current == null -> EiosAuthPhase.SIGNED_OUT
            current.session.passwordRejected -> EiosAuthPhase.PASSWORD_REQUIRED
            current.recoveryRequired -> EiosAuthPhase.RECOVERY_REQUIRED
            current.needsRenewal -> EiosAuthPhase.EXPIRED
            else -> EiosAuthPhase.READY
        }
        val pendingCode = current?.recoveryChallenge?.code ?: challenge.takeIf { current == null }
        authState.value = EiosAuthState(phase, problem, pendingCode?.resendAvailableAt)
    }

    companion object {
        const val PROFILE = "/api/security/users"
    }
}

private fun EiosReply.hasExpiredToken() = status == 401 && body?.text("message") == "jwt expired"

private fun EiosReply.isServiceUnavailable() = status == 408 || status == 429 || status in 500..599

private fun String.isExpiredJwt(): Boolean {
    val payload = split('.', limit = 3).takeIf { it.size == 3 }?.get(1)?.decodeBase64() ?: return false
    val claims = runCatching { Json.decodeFromString<JsonObject>(payload.utf8()) }.getOrNull()
    val expiration = (claims?.get("exp") as? JsonPrimitive)?.longOrNull ?: return false
    return expiration <= System.currentTimeMillis() / 1000
}
