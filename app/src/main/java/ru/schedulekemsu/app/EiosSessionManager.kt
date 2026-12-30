package ru.schedulekemsu.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AuthSessionState
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal open class EiosError(message: String, val http: NetworkHttpInfo? = null) : Exception(message)

internal class EiosHttpFailure(http: NetworkHttpInfo) :
    EiosError("ЭИОС вернула ошибку расписания (HTTP ${http.status}).", http) {
    val status = http.status
}

internal open class EiosTransientFailure(http: NetworkHttpInfo? = null) :
    EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE, http = http) {
    val retryAfter = http?.retryAfter
}

// A failed refresh must not be replayed as a transient resource GET.
internal class EiosRefreshFailure(cause: EiosError) : EiosTransientFailure(cause.http) {
    init { initCause(cause) }
}

internal class EiosInvalidResponse(http: NetworkHttpInfo? = null) : EiosError("ЭИОС вернула некорректный ответ.", http)

internal class EiosConnectionSecurityFailure(
    cause: Throwable, message: String = "Не удалось установить защищённое соединение с ЭИОС."
) : EiosError(message) {
    init { initCause(cause) }
}

internal open class EiosSessionUnavailable(
    message: String = "Не удалось получить расписание из ЭИОС. Попробуйте позже.",
    http: NetworkHttpInfo? = null
) : EiosError(message, http)

internal class EiosRecoveryCodeRequired(http: NetworkHttpInfo? = null) : EiosSessionUnavailable(http = http)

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
  val passwordRejected: Boolean = false,
  val userId: Long? = null,
) {
    // Older sessions stored the name only for employee accounts.
    val role get() = accountType ?: teacherName?.let { AccountType.TEACHER }

  fun withTokens(access: String?, refresh: String?) = Session(
    login = login,
    access = access,
    refresh = refresh,
    teacherName = teacherName,
    password = password,
    accountType = accountType,
    cookies = cookies,
    passwordRejected = passwordRejected,
    userId = userId,
  )

  fun asStudent() = Session(
    login = login,
    access = access,
    refresh = refresh,
    teacherName = null,
    password = password,
    accountType = AccountType.STUDENT,
    cookies = cookies,
    passwordRejected = passwordRejected,
    userId = userId,
  )

  fun withCookies(saved: List<String>) = if (saved == cookies) {
    this
  } else {
    Session(
      login = login,
      access = access,
      refresh = refresh,
      teacherName = teacherName,
      password = password,
      accountType = accountType,
      cookies = saved,
      passwordRejected = passwordRejected,
      userId = userId,
    )
  }

  fun withPasswordRejected() = Session(
    login = login,
    access = access,
    refresh = refresh,
    teacherName = teacherName,
    password = password,
    accountType = accountType,
    cookies = cookies,
    passwordRejected = true,
    userId = userId,
  )

  fun withRecoveredProfile(previous: Session): Session {
    val mergedUserId = userId ?: previous.userId
    return if (role != null) {
      if (mergedUserId == userId) {
        this
      } else {
        Session(
          login = login,
          access = access,
          refresh = refresh,
          teacherName = teacherName,
          password = password,
          accountType = accountType,
          cookies = cookies,
          passwordRejected = passwordRejected,
          userId = mergedUserId,
        )
      }
    } else {
      Session(
        login = login,
        access = access,
        refresh = refresh,
        teacherName = previous.teacherName,
        password = password,
        accountType = previous.accountType,
        cookies = cookies,
        userId = mergedUserId,
      )
    }
  }

  /**
   * Applies confirmed identity fields (`userType`, `id`) from EIOS auth/profile payloads without
   * overwriting an already confirmed role or server user ID with missing/unknown values.
   *
   * `"обучающийся"` is confirmed in `POST /api/security/auth/auth` (`I.4.6`);
   * `"сотрудник"` is preserved from the legacy contract and remains unconfirmed on live EIOS.
   */
  fun withProfile(profile: JsonObject?): Session {
    profile ?: return this
    val parsedUserId = userId ?: extractPositiveUserId(profile)
    val parsedType = when (profile.text("userType")?.trim()?.lowercase()) {
      "обучающийся" -> AccountType.STUDENT
      "сотрудник" -> AccountType.TEACHER
      else -> null
    }
    val resolvedType = parsedType ?: accountType
    val resolvedName = if (
      resolvedType == AccountType.TEACHER && parsedType == AccountType.TEACHER
    ) {
      listOfNotNull(
        profile.text("lastName"),
        profile.text("firstName"),
        profile.text("middleName"),
      ).map(String::trim).filter(String::isNotEmpty).joinToString(" ").ifEmpty { teacherName }
    } else if (parsedType == AccountType.STUDENT) {
      null
    } else {
      teacherName
    }
    return if (
      resolvedType == accountType && resolvedName == teacherName && parsedUserId == userId
    ) {
      this
    } else {
      Session(
        login = login,
        access = access,
        refresh = refresh,
        teacherName = resolvedName,
        password = password,
        accountType = resolvedType,
        cookies = cookies,
        passwordRejected = passwordRejected,
        userId = parsedUserId,
      )
    }
  }
}

internal class EiosSessionManager(
    private val api: EiosApi,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val saveSession: suspend (Session) -> Unit
) {
    private val lock = Mutex()
    // Only serializes explicit sign-in / code submissions. Reads, refresh and logout never wait on it.
    private val submissions = Mutex()
    private val policy = NetworkPolicy()
    @Volatile private var authEpoch = Any()
    private val authState = MutableStateFlow(EiosAuthState())
    val authorization = authState.asStateFlow()
  private val accountState = MutableStateFlow<AccountIdentity?>(null)
  val account: StateFlow<AccountIdentity?> = accountState.asStateFlow()
  private val sessionSnapshot = MutableStateFlow(AuthSessionState())
  val state: StateFlow<AuthSessionState> = sessionSnapshot.asStateFlow()
  private var nextGeneration = 0L

    private class CodeChallenge(val transport: EiosApi.SessionTransport, val resendAvailableAt: TimeMark)
    private class RecoveryChallenge(val code: CodeChallenge, val password: String)
  private class InitialProfileSeed(
    val sessionGeneration: Long,
    val body: JsonObject,
    val receivedAt: TimeMark,
  )
  private class SignedInSession(
    val session: Session,
    val initialProfile: JsonObject?,
    val profileProbed: Boolean = false,
  )

    // A caller owns its wait, the account owns the refresh (including token persistence).
  private class Account(val generation: Long, profileProbed: Boolean = false) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var refresh: Deferred<Unit>? = null
        var failure: RefreshFailure? = null

    @Volatile
    var roleProbeCompleted: Boolean = profileProbed
    }

  @Synchronized
  private fun nextAccount(profileProbed: Boolean = false): Account =
    Account(++nextGeneration, profileProbed)

    private class RefreshFailure(val error: Exception, val until: TimeMark)

    // Each token rotation gets its own cookies, so late replies cannot change the new session.
    private data class Active(
        val session: Session,
        val transport: EiosApi.SessionTransport,
    val account: Account,
        val rejected: Boolean = false,
        val recoveryRequired: Boolean = false,
        val recoveryChallenge: RecoveryChallenge? = null
    ) {
        val needsRenewal get() =
            recoveryRequired || recoveryChallenge != null || session.passwordRejected || rejected ||
                session.access == null || session.access.isExpiredJwt() || transport.missingBrowserAccess

    fun toAccountIdentity(): AccountIdentity = AccountIdentity(
      login = session.login,
      role = session.role,
      teacherName = session.teacherName,
      sessionGeneration = account.generation,
      userId = session.userId,
    )
    }

    @Volatile private var active: Active? = null
    private var challenge: CodeChallenge? = null
  private var initialProfileSeed: InitialProfileSeed? = null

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
    private fun replaceState(next: Active?, pending: CodeChallenge? = challenge, expectedEpoch: Any? = null) {
        if (expectedEpoch != null && authEpoch !== expectedEpoch) throw EiosSessionUnavailable()
        val previous = active
        val previousCode = challenge
        active = next
        challenge = pending
        if (next == null && pending == null) authEpoch = Any()
        if (previous?.account !== next?.account) {
            if (next != null) authEpoch = next.account
            previous?.account?.scope?.cancel()
            // Logout and account replacement still cancel reads, including earlier token generations.
            protectedReads.keys.toList().forEach { it.invalidate() }
      initialProfileSeed = null
        }
        previous?.transport?.let(::releaseIfUnused)
        previous?.recoveryChallenge?.code?.transport?.let(::releaseIfUnused)
        previousCode?.transport?.let(::releaseIfUnused)
    }

  @Synchronized
  private fun recordInitialProfile(account: Account, body: JsonObject?) {
    if (body == null || active?.account !== account) {
      return
    }
    initialProfileSeed = InitialProfileSeed(account.generation, body, clock.markNow())
  }

  @Synchronized
  fun consumeInitialProfile(expected: AccountIdentity): JsonObject? {
    val current = active ?: return null
    if (!isSameAccount(expected)) {
      return null
    }
    val seed = initialProfileSeed ?: return null
    initialProfileSeed = null
    if (seed.sessionGeneration != current.account.generation) {
      return null
    }
    if (seed.receivedAt.elapsedNow() >= policy.profileSyncInterval) {
      return null
    }
    return seed.body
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
        val nextActive = value?.let {
          Active(it, api.SessionTransport(it.cookies), nextAccount())
        }
        replaceState(nextActive, null)
                publishAuthorization()
            }
        }

    private val lifetime get() = if (api.browser) "3m" else "5m"
    private val profilePath get() = if (api.browser) EiosApi.WEB_PROFILE else PROFILE

    suspend fun login(login: String, password: String): Session? = authOperation { epoch ->
        withCandidate(api.SessionTransport()) { transport ->
            val signedIn = signIn(transport, login, password)
            commitSubmission(epoch) {
                if (signedIn == null) {
                    replaceState(active, CodeChallenge(transport, clock.markNow() + 5.minutes), epoch)
                    null
                } else {
          val nextActive = Active(signedIn.session, transport, nextAccount(signedIn.profileProbed))
          val committed = persist(nextActive, epoch, clearChallenge = true)
          recordInitialProfile(committed.account, signedIn.initialProfile)
          committed.session
                }
            }
        }
    }

    suspend fun confirm(login: String, code: String, password: String): Session = authOperation { epoch ->
        val candidate = lock.withLock { challenge?.transport } ?: api.SessionTransport()
        withCandidate(candidate) { transport ->
            val signedIn = confirmCode(transport, login, code, password)
            commitSubmission(epoch) {
        val nextActive = Active(signedIn.session, transport, nextAccount(signedIn.profileProbed))
        val committed = persist(nextActive, epoch, clearChallenge = true)
        recordInitialProfile(committed.account, signedIn.initialProfile)
        committed.session
            }
        }
    }

    suspend fun confirmRecovery(code: String): Session = authOperation { epoch ->
        val current = active ?: throw EiosSessionUnavailable()
        val pending = current.recoveryChallenge ?: throw EiosSessionUnavailable()
        val transport = pending.code.transport
        val signedIn = confirmCode(transport, current.session.login, code, pending.password)
        commitSubmission(epoch) { completeRecovery(sameAccount(current), transport, signedIn).session }
    }

    suspend fun requestRecoveryCode(): Session? = authOperation { epoch ->
        val current = active ?: throw EiosSessionUnavailable()
        val pending = current.recoveryChallenge
        if (pending?.code?.resendAvailableAt?.hasNotPassedNow() == true) return@authOperation null
        val password = pending?.password ?: current.session.password?.takeIf { current.recoveryRequired }
            ?: throw EiosSessionUnavailable()
        signInAgain(current, password, epoch)?.session
    }

    suspend fun replacePassword(password: String): Session? = authOperation { epoch ->
        val current = active ?: throw EiosSessionUnavailable()
        if (!current.session.passwordRejected || current.recoveryChallenge != null) throw EiosSessionUnavailable()
        signInAgain(current, password, epoch)?.session
    }

  private suspend fun confirmCode(
    transport: EiosApi.SessionTransport,
    login: String,
    code: String,
    password: String,
  ): SignedInSession {
        val body = request(verifyingCode = true) {
            transport.send(if (api.browser) EiosApi.WEB_AUTH + "auth-by-code" else "/api/auth-by-code", body = buildJsonObject {
                put("login", login)
                put("code", code)
                put("lifetime", lifetime)
            })
        }
        return signedInSession(transport, body, login, password)
    }

    suspend fun cancelLogin() = authOperation { epoch -> commitSubmission(epoch) { replaceState(active, null, epoch) } }

    suspend fun logout(clearAccount: suspend () -> Unit) = lock.withLock {
        withContext(NonCancellable) {
            val previous = active?.transport
            val saved = previous?.takeIf { api.browser && it.denial == null }?.snapshotCookies().orEmpty()
            replaceState(null, null)
            publishAuthorization()
            clearAccount()
            if (saved.isNotEmpty()) {
                // Local logout is final even when revocation is offline or rate limited.
                val logout = api.SessionTransport(saved)
                try {
                    withTimeoutOrNull(5_000L) {
                        logout.send(EiosApi.WEB_AUTH + "clear-tokens", body = buildJsonObject {})
                    }
                } catch (_: EiosError) {
                    // Never replay logout with credentials from another session.
                } finally {
                    logout.closeAndJoin()
                }
            }
        }
    }

    suspend fun restoreSession() = observeAuthorization {
        val restored = active ?: return@observeAuthorization
    // In browser mode userType comes from auth; in mobile mode probe profile at most once.
    if (!api.browser && restored.session.role == null && !restored.account.roleProbeCompleted) {
            authorized(profilePath, emptyMap())
        } else {
            val operation = lock.withLock {
                val current = sameAccount(restored)
                if (current.needsRenewal ||
                    (api.browser && current.session.access?.isExpiredJwt(30) == true)
                ) refreshLocked(current, resolveProfile = true) else null
            }
            operation?.await()
            lock.withLock { sameAccount(restored) }
        }
        Unit
    }

    suspend fun recognizeStudent(expected: Session): Session = lock.withLock {
        val current = active ?: throw EiosSessionUnavailable()
        if (current.session === expected && expected.role == null) {
      val updated = persist(current.copy(session = expected.asStudent()))
      publishAuthorization()
      updated.session
        } else current.session
    }

    // Bind photos to the same lifetime as protected reads, including time queued for a slot.
    suspend fun photo(expected: Session, url: String, sameOriginOnly: Boolean): ByteArray {
        val source = lock.withLock {
            val current = active ?: throw EiosSessionUnavailable()
            if (current.session !== expected || current.needsRenewal) throw EiosSessionUnavailable()
            current.also(::retainRead)
        }
        try {
            return source.transport.photo(url, checkNotNull(source.session.access), sameOriginOnly)
        } finally {
            releaseRead(source.transport)
        }
    }

    suspend fun read(path: String, query: Map<String, Int>): JsonObject = observeAuthorization {
        val diagnostic = ProfileDiagnostics.request(path)
        diagnostic?.let { ProfileDiagnostics.log(it.label, "read_start") }
        val reply = authorized(path, query) ?: throw EiosInvalidResponse()
        when {
            reply.isServiceUnavailable() -> throw EiosTransientFailure(reply.http)
            reply.status == 401 -> throw EiosError("ЭИОС не подтвердила данные входа (HTTP 401).", reply.http)
            reply.status == 404 -> throw EiosHttpFailure(reply.http)
            reply.status !in 200..299 -> throw EiosError("ЭИОС вернула ошибку расписания (HTTP ${reply.status}).", reply.http)
        }
        val body = reply.body?.also {
            diagnostic?.let { ProfileDiagnostics.log(it.label, "parsed_body=true") }
        } ?: throw EiosInvalidResponse(reply.http)
        if (body.flag("success") == false) {
            diagnostic?.let { ProfileDiagnostics.log(it.label, "api_rejected") }
            throw EiosError("ЭИОС отклонила запрос расписания.", reply.http)
        }
        body
    }

    private suspend fun authorized(path: String, query: Map<String, Int>): EiosReply? {
        val diagnostic = ProfileDiagnostics.request(path)
        val startedWith = active ?: throw EiosError("Войдите в ЭИОС.")
        val profile = path == profilePath
        val first = acquireRead(startedWith, profile)
        val reply = sendProtected(first, path, query)
        if (reply?.hasExpiredToken() != true) return acceptReply(first, reply, profile)

        diagnostic?.let { ProfileDiagnostics.log(it.label, "expired_token_reply") }
        if (first.transport !== startedWith.transport) rejectRenewed(first, reply.http)
        val retry = acquireRead(first, profile, expired = reply.http)
        diagnostic?.let { ProfileDiagnostics.log(it.label, "retry_after_expiration") }
        val retried = sendProtected(retry, path, query, allowRetry = false)
        if (retried?.hasExpiredToken() == true) rejectRenewed(retry, retried.http)
        return acceptReply(retry, retried, profile)
    }

    private suspend fun rejectRenewed(source: Active, http: NetworkHttpInfo): Nothing {
        val error = EiosAuthFailure(EiosAuthProblem.SESSION_EXPIRED, http = http)
        lock.withLock {
            val current = reject(source)
            if (current.transport === source.transport) {
                current.account.failure = RefreshFailure(error, clock.markNow() + policy.initialServerBackoff)
            }
        }
        throw error
    }

    // No transport reservation or state mutex is held across await().
    private suspend fun acquireRead(expected: Active, profile: Boolean, expired: NetworkHttpInfo? = null): Active {
        val operation = lock.withLock {
            val current = if (expired == null) sameAccount(expected) else reject(expected)
            current.transport.denial?.let { throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it) }
            if (!current.needsRenewal &&
                !(api.browser && current.session.access?.isExpiredJwt(30) == true)
            ) return current.also(::retainRead)
            if (current.transport !== expected.transport && current.rejected) {
                throw EiosAuthFailure(EiosAuthProblem.SESSION_EXPIRED, http = expired)
            }
            refreshLocked(current, resolveProfile = !profile)
        }
        operation.await()
        return lock.withLock {
            val current = sameAccount(expected)
            if (current.needsRenewal) throw EiosAuthFailure(EiosAuthProblem.SESSION_EXPIRED)
            current.also(::retainRead)
        }
    }

    private suspend fun sendProtected(
        source: Active, path: String, query: Map<String, Int>, allowRetry: Boolean = true
    ): EiosReply? = try {
        val access = checkNotNull(source.session.access)
        if (path == profilePath) readProfile(source.transport, access, allowRetry = allowRetry, protectedRead = true)
        else source.transport.send(path, query, token = access, allowRetry = allowRetry)
    } finally {
        releaseRead(source.transport)
    }

    private suspend fun acceptReply(source: Active, reply: EiosReply?, profile: Boolean): EiosReply? = lock.withLock {
        val current = sameAccount(source)
        current.transport.denial?.let { throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it) }
        if (current.recoveryRequired || current.recoveryChallenge != null) throw EiosRecoveryCodeRequired()
        if (current.transport === source.transport && !current.rejected && reply != null && reply.status in 200..299) {
      if (profile) {
        current.account.roleProbeCompleted = true
      }
            val updated = current.session
                .withProfile(if (profile) profileBody(reply) else null)
                .withCookies(current.transport.snapshotCookies())
      if (updated !== current.session) {
        val committed = persist(current.copy(session = updated))
        if (profile) {
          recordInitialProfile(committed.account, rawProfileBody(reply))
        }
        publishAuthorization()
      } else if (profile) {
        recordInitialProfile(current.account, rawProfileBody(reply))
      }
        }
        reply
    }

    private fun sameAccount(expected: Active): Active =
        active?.takeIf { it.account === expected.account } ?: throw EiosSessionUnavailable()

    @Synchronized
    private fun reject(source: Active): Active {
        val current = sameAccount(source)
        if (current.transport !== source.transport) return current
        return current.copy(rejected = true).also { active = it }
    }

    // Called with lock held. LAZY ensures that even the first send starts outside the mutex.
    private suspend fun refreshLocked(current: Active, resolveProfile: Boolean): Deferred<Unit> {
        current.transport.denial?.let { throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it) }
        if (current.recoveryRequired || current.recoveryChallenge != null) throw EiosRecoveryCodeRequired()
        if (current.session.passwordRejected) throw EiosAuthFailure(EiosAuthProblem.PASSWORD_REJECTED)
        val account = current.account
        account.refresh?.takeUnless { it.isCompleted }?.let { return it }
        api.paused()?.let { throw EiosRefreshFailure(it) }
        account.failure?.takeIf { it.until.hasNotPassedNow() }?.let { throw it.error }
        account.failure = null
        // Freeze the initiating quota. A later promotion of a waiter cannot reclassify this refresh.
        val work = NetworkWork(currentCoroutineContext()[NetworkWork]?.priority ?: NetworkPriority.INTERACTIVE)
        return account.scope.async(work, start = CoroutineStart.LAZY) {
            try {
                renew(current, resolveProfile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lock.withLock {
                    val state = sameAccount(current)
                    publishAuthorization((error as? EiosAuthFailure)?.problem)
                    if (state.transport === current.transport && !state.recoveryRequired && !state.session.passwordRejected) {
                        // The API gate owns overload deadlines. Retain the per-account wave guard
                        // only for failures that do not open it (invalid responses, isolated I/O, etc.).
                        if (api.paused() == null && (error as? EiosError)?.http?.status !in RateLimitPolicy.overloaded &&
                            error.cause !is NetworkPaused
                        ) account.failure = RefreshFailure(error, clock.markNow() + policy.initialServerBackoff)
                    }
                }
                throw error
            }
        }.also { account.refresh = it }
    }

    private suspend fun renew(source: Active, resolveProfile: Boolean) {
        withCandidate(api.SessionTransport(source.transport.snapshotCookies())) { transport ->
            val response = try {
                refresh(transport, source.session)
            } catch (error: EiosTransientFailure) {
                throw EiosRefreshFailure(error)
            } catch (error: EiosInvalidResponse) {
                throw EiosRefreshFailure(error)
            }
            val updated = lock.withLock {
                currentCoroutineContext().ensureActive()
                val current = sameAccount(source)
                if (current.transport !== source.transport) throw EiosSessionUnavailable()
                if (response == null || response.status == 401 || response.status == 403) {
                    if (current.session.password == null) {
                        requireNewPassword(current)
                        throw EiosSessionUnavailable(
                            "Для обновления расписания введите актуальный пароль ЭИОС.", response?.http
                        )
                    }
                    // A password sign-in can send an email. Only a user action starts it.
                    replaceState(current.copy(recoveryRequired = true), expectedEpoch = current.account)
                    throw EiosRecoveryCodeRequired(response?.http)
                }
                val session = rotatedSession(response, current.session, transport).withCookies(transport.snapshotCookies())
                persist(current.copy(session = session, transport = transport, rejected = false)).also {
                    // The last waiter may already have left when the server rotates the tokens.
                    publishAuthorization()
                }
            }
      if (!api.browser &&
        resolveProfile &&
        updated.session.role == null &&
        !updated.account.roleProbeCompleted
      ) {
                val profile = readProfile(transport, checkNotNull(updated.session.access))
                acceptReply(updated, profile, profile = true)
            }
        }
    }

    private suspend fun signInAgain(current: Active, password: String, epoch: Any): Active? =
        withCandidate(api.SessionTransport()) { authTransport ->
            val signedIn = try {
                signIn(authTransport, current.session.login, password)
            } catch (error: EiosAuthFailure) {
                if (error.problem == EiosAuthProblem.PASSWORD_REJECTED) {
                    commitSubmission(epoch) { requireNewPassword(sameAccount(current)) }
                }
                throw error
            }
            commitSubmission(epoch) {
                val latest = sameAccount(current)
                if (signedIn == null) {
                    val code = CodeChallenge(authTransport, clock.markNow() + 5.minutes)
                    replaceState(
                        latest.copy(recoveryRequired = false, recoveryChallenge = RecoveryChallenge(code, password)),
                        expectedEpoch = epoch
                    )
                    null
                } else completeRecovery(latest, authTransport, signedIn)
            }
        }

    private suspend fun requireNewPassword(current: Active) {
        val updated = current.copy(
            session = current.session.withPasswordRejected(), recoveryRequired = false, recoveryChallenge = null
        )
        replaceState(updated, expectedEpoch = current.account)
        if (!current.session.passwordRejected) persist(updated)
    }

  private suspend fun completeRecovery(
    current: Active,
    transport: EiosApi.SessionTransport,
    signedIn: SignedInSession,
  ): Active {
    val updated = signedIn.session.withRecoveredProfile(current.session)
    if (signedIn.profileProbed) {
      current.account.roleProbeCompleted = true
    }
    return persist(
      current.copy(
        session = updated,
        transport = transport,
        rejected = false,
        recoveryRequired = false,
        recoveryChallenge = null,
      ),
    ).also { committed ->
      current.account.failure = null
      recordInitialProfile(committed.account, signedIn.initialProfile)
    }
  }

    // The suspendable state lock serializes persistence with logout. Also check the
    // synchronous session setter before and after the write, including same-login swaps.
    private suspend fun persist(
        updated: Active, epoch: Any = updated.account, clearChallenge: Boolean = false
    ): Active = withContext(NonCancellable) {
        if (authEpoch !== epoch) throw EiosSessionUnavailable()
        saveSession(updated.session)
        replaceState(updated, if (clearChallenge) null else challenge, epoch)
        updated
    }

    private suspend fun refresh(transport: EiosApi.SessionTransport, current: Session): EiosReply? {
        val access = current.access ?: return null
        if (api.browser) {
            val path = EiosApi.WEB_AUTH + "refresh-token"
            if (transport.cookie(path, "refreshToken") == null) return null
            return transport.send(path, body = buildJsonObject { put("useCookies", true) })
        }
        val refresh = current.refresh?.takeIf(String::isNotEmpty) ?: return null
        return transport.send("/api/refresh-token", token = access, body = buildJsonObject {
            put("accessToken", access)
            put("refreshToken", refresh)
        })
    }

    private fun rotatedSession(
        response: EiosReply,
        current: Session,
        transport: EiosApi.SessionTransport
    ): Session {
        if (response.status !in 200..299) {
            throw EiosRefreshFailure(EiosTransientFailure(response.http))
        }

        fun invalid(): Nothing =
            throw EiosRefreshFailure(EiosInvalidResponse(response.http))

        val body = response.body ?: invalid()

        if ("success" in body && body.flag("success") != true) invalid()

        val access = if (api.browser) {
            if (body.flag("success") != true) invalid()
            transport.cookie(EiosApi.OWN_SCHEDULE, "accessToken")
        } else {
            body.text("accessToken")
        }

        val refresh = if (api.browser) {
            transport.cookie(
                EiosApi.WEB_AUTH + "refresh-token",
                "refreshToken"
            )
        } else {
            body.text("refreshToken")
        }

        val validAccess = access
            ?.takeIf { it.isNotBlank() && !it.isExpiredJwt() }
            ?: invalid()

        val validRefresh = refresh
            ?.takeIf { it.isNotBlank() && !it.isExpiredJwt() }
            ?: invalid()

        if (api.browser) {
            if (validAccess == current.access &&
                validRefresh == current.refresh) invalid()

            body.text("accessToken")?.let {
                if (it != validAccess) invalid()
            }

            body.text("refreshToken")?.let {
                if (it != validRefresh) invalid()
            }
        }

        val updated = current.withTokens(validAccess, validRefresh)
            .withProfile(body["userInfo"] as? JsonObject)

        return if (api.browser) {
            updated.withCookies(transport.snapshotCookies())
        } else updated
    }

  private suspend fun signIn(
    transport: EiosApi.SessionTransport,
    login: String,
    password: String,
  ): SignedInSession? {
        val body = request(verifyingPassword = true) {
            transport.send(if (api.browser) EiosApi.WEB_AUTH + "auth" else EiosApi.loginPath, body = buildJsonObject {
                put("login", login)
                put("password", password)
                put("lifetime", lifetime)
            })
        }
        return if (body.flag("twoFactorAuthEnabled") == true) null
        else signedInSession(transport, body, login, password)
    }

  private suspend fun signedInSession(
    transport: EiosApi.SessionTransport,
    body: JsonObject,
    login: String,
    password: String,
  ): SignedInSession {
        if (body.flag("success") == false) throw EiosError("ЭИОС отклонила вход.")
        val access = body.text("accessToken")?.takeIf { it.isNotBlank() && !it.isExpiredJwt() }
            ?: throw EiosError("ЭИОС не вернула действующий токен сессии.")
        if (api.browser && transport.cookie(EiosApi.OWN_SCHEDULE, "accessToken") != access) {
            throw EiosInvalidResponse()
        }
        if (api.browser && (body.text("refreshToken").isNullOrBlank() ||
                transport.cookie(EiosApi.WEB_AUTH + "refresh-token", "refreshToken") != body.text("refreshToken"))) {
            throw EiosInvalidResponse()
        }
    val profileReply = readProfile(transport, access)
    val rawProfile = rawProfileBody(profileReply)
    val profile = profileBody(profileReply)
    val profileProbed = profileReply != null && profileReply.status in 200..299
    transport.denial?.let { denial -> throw EiosError("ЭИОС отказала в доступе.", denial) }
    val session = Session(login, access, body.text("refreshToken"), null, password)
      .withProfile(body["userInfo"] as? JsonObject)
      .withProfile(profile)
      .withCookies(transport.snapshotCookies())
    return SignedInSession(session, rawProfile, profileProbed)
  }

    private suspend fun readProfile(
        transport: EiosApi.SessionTransport, access: String, optional: Boolean = true,
        allowRetry: Boolean = true, protectedRead: Boolean = false
    ): EiosReply? {
        try {
            val response = withTimeoutOrNull(5_000L) { transport.send(profilePath, token = access, allowRetry = allowRetry) }
            if (response == null) {
                ProfileDiagnostics.request(profilePath)?.let { ProfileDiagnostics.log(it.label, "read_timeout") }
            }
            if (response != null && (optional || !response.isServiceUnavailable())) return response
            if (!optional) throw EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE, http = response?.http)
        } catch (error: EiosAuthFailure) {
            if (!optional || (protectedRead && error is NetworkPaused)) throw error
        }
        return null
    }

  private fun rawProfileBody(response: EiosReply?): JsonObject? =
    response?.takeIf { it.status in 200..299 }?.body?.takeUnless { it.flag("success") == false }

    private fun profileBody(response: EiosReply?): JsonObject? =
        response?.takeIf { it.status in 200..299 }?.body?.takeUnless { it.flag("success") == false }
            ?.let { it["userInfo"] as? JsonObject ?: it }

    private suspend fun request(
        verifyingCode: Boolean = false, verifyingPassword: Boolean = false, send: suspend () -> EiosReply
    ): JsonObject {
        val response = send()
        if (response.isServiceUnavailable()) throw EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE, http = response.http)
        if (verifyingCode) rejectInvalidCode(response)
        if (verifyingPassword && response.rejectsPassword()) {
            throw EiosAuthFailure(EiosAuthProblem.PASSWORD_REJECTED, http = response.http)
        }
        if (response.status !in 200..299) {
            val reason = when (response.status) {
                400 -> "ЭИОС не приняла запрос"
                401 -> if (verifyingCode) "ЭИОС не подтвердила код входа" else "ЭИОС не подтвердила данные входа"
                403 -> "ЭИОС отказала в доступе"
                else -> "Ошибка ответа ЭИОС"
            }
            throw EiosError("$reason (HTTP ${response.status}).", response.http)
        }
        return response.body ?: throw EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE, http = response.http)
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
            throw EiosAuthFailure(EiosAuthProblem.CODE_EXPIRED, http = response.http)
        }
        val status = if (response.status in 200..299) "" else " (HTTP ${response.status})"
        throw EiosAuthFailure(EiosAuthProblem.CODE_REJECTED, "ЭИОС не подтвердила код входа$status.", response.http)
    }

    private suspend fun <T> authOperation(action: suspend (Any) -> T): T = observeAuthorization {
        val epoch = authEpoch
        submissions.withLock {
            if (authEpoch !== epoch) throw EiosSessionUnavailable()
            action(epoch)
        }
    }

    private suspend fun <T> commitSubmission(epoch: Any, action: suspend () -> T): T = lock.withLock {
        if (authEpoch !== epoch) throw EiosSessionUnavailable()
        action()
    }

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

  fun currentAccount(): AccountIdentity? = active?.toAccountIdentity()

  fun isSameAccount(expected: AccountIdentity): Boolean =
    active?.toAccountIdentity()?.matchesAccount(expected) == true

  fun isSameScheduleAccount(expected: AccountIdentity): Boolean =
    expected.matchesScheduleAccount(active?.toAccountIdentity())

  suspend fun recognizeStudent(expected: AccountIdentity): AccountIdentity = lock.withLock {
    val current = active ?: throw EiosSessionUnavailable()
    if (current.account.generation != expected.sessionGeneration ||
      current.session.login != expected.login
    ) {
      throw EiosSessionUnavailable()
    }
    if (current.session.role == null && expected.role == null) {
      val updated = persist(current.copy(session = current.session.asStudent()))
      publishAuthorization()
      updated.toAccountIdentity()
    } else {
      current.toAccountIdentity()
    }
  }

  suspend fun photo(expected: AccountIdentity, url: String, sameOriginOnly: Boolean): ByteArray {
    val source = lock.withLock {
      val current = active ?: throw EiosSessionUnavailable()
      if (current.account.generation != expected.sessionGeneration ||
        current.session.login != expected.login ||
        current.needsRenewal
      ) {
        throw EiosSessionUnavailable()
      }
      current.also(::retainRead)
    }
    try {
      return source.transport.photo(url, checkNotNull(source.session.access), sameOriginOnly)
    } finally {
      releaseRead(source.transport)
    }
  }

  @Synchronized
    private fun publishAuthorization(problem: EiosAuthProblem? = null) {
    val current = active
    val phase = when {
      current?.recoveryChallenge != null || (current == null && challenge != null) ->
        EiosAuthPhase.CODE_REQUIRED

      current == null -> EiosAuthPhase.SIGNED_OUT

      current.session.passwordRejected -> EiosAuthPhase.PASSWORD_REQUIRED

      current.recoveryRequired -> EiosAuthPhase.RECOVERY_REQUIRED

      current.needsRenewal -> EiosAuthPhase.EXPIRED

      else -> EiosAuthPhase.READY
    }
    val pendingCode = current?.recoveryChallenge?.code ?: challenge.takeIf { current == null }
    val nextAuth = EiosAuthState(phase, problem, pendingCode?.resendAvailableAt)
    val nextAccount = current?.toAccountIdentity()
    accountState.value = nextAccount
    authState.value = nextAuth
    sessionSnapshot.value = AuthSessionState(nextAuth, nextAccount)
    }

    companion object {
        const val PROFILE = "/api/security/users"
    }
}

private fun EiosReply.hasExpiredToken() = status == 401 && body?.text("message") == "jwt expired"

private fun EiosReply.isServiceUnavailable() = status == 408 || status == 429 || status in 500..599

private fun String.isExpiredJwt(leewaySeconds: Long = 0): Boolean {
    val payload = split('.', limit = 3).takeIf { it.size == 3 }?.get(1)?.decodeBase64() ?: return false
    val claims = runCatching { Json.decodeFromString<JsonObject>(payload.utf8()) }.getOrNull()
    val expiration = (claims?.get("exp") as? JsonPrimitive)?.longOrNull ?: return false
    return expiration <= System.currentTimeMillis() / 1000 + leewaySeconds
}
