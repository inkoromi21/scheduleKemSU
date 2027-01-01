package ru.schedulekemsu.app

import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okio.ByteString.Companion.decodeBase64
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.AuthSessionState
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.domain.model.EiosAuthProblem
import ru.schedulekemsu.app.domain.model.EiosAuthState

internal open class EiosError(message: String, val http: NetworkHttpInfo? = null) :
  Exception(message)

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
  init {
    initCause(cause)
  }
}

internal class EiosInvalidResponse(http: NetworkHttpInfo? = null) :
  EiosError("ЭИОС вернула некорректный ответ.", http)

internal class EiosConnectionSecurityFailure(
  cause: Throwable,
  message: String = "Не удалось установить защищённое соединение с ЭИОС."
) : EiosError(message) {
  init {
    initCause(cause)
  }
}

internal open class EiosSessionUnavailable(
  message: String = "Не удалось получить расписание из ЭИОС. Попробуйте позже.",
  http: NetworkHttpInfo? = null
) : EiosError(message, http)

internal class EiosRecoveryCodeRequired(http: NetworkHttpInfo? = null) :
  EiosSessionUnavailable(http = http)

internal open class EiosAuthFailure(
  val problem: EiosAuthProblem,
  message: String = problem.message,
  http: NetworkHttpInfo? = null
) : EiosSessionUnavailable(message, http)

@Serializable
internal class Session(
  val login: String,
  val access: String?,
  val refresh: String?,
  val teacherName: String?,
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
    accountType = accountType,
    cookies = cookies,
    passwordRejected = true,
    userId = userId,
  )

  fun hasConflictingUserId(profile: JsonObject?): Boolean {
    val incoming = profile?.let(::extractPositiveUserId)
    return userId != null && incoming != null && incoming != userId
  }

  fun withRecoveredProfile(previous: Session): Session {
    check(userId == null || previous.userId == null || userId == previous.userId) {
      "Conflicting confirmed userId during recovery"
    }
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
    if (hasConflictingUserId(profile)) {
      return this
    }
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

  @Volatile
  private var authEpoch = Any()
  private val authState = MutableStateFlow(EiosAuthState())
  val authorization = authState.asStateFlow()
  private val accountState = MutableStateFlow<AccountIdentity?>(null)
  val account: StateFlow<AccountIdentity?> = accountState.asStateFlow()
  private val sessionSnapshot = MutableStateFlow(AuthSessionState())
  val state: StateFlow<AuthSessionState> = sessionSnapshot.asStateFlow()
  private var nextGeneration = 0L

  private class CodeChallenge(
    val login: String,
    var transport: EiosApi.SessionTransport?,
    val resendAvailableAt: TimeMark,
  )
  private class RecoveryChallenge(val code: CodeChallenge)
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
        session.access == null || session.access.isExpiredJwt() ||
        transport.missingBrowserAccess

    fun toAccountIdentity(): AccountIdentity = AccountIdentity(
      login = session.login,
      role = session.role,
      teacherName = session.teacherName,
      sessionGeneration = account.generation,
      userId = session.userId,
    )
  }

  @Volatile
  private var active: Active? = null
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
    } else {
      protectedReads[transport] = remaining
    }
  }

  @Synchronized
  private fun releaseIfUnused(transport: EiosApi.SessionTransport) {
    val current = active
    if (transport !== current?.transport &&
      transport !== current?.recoveryChallenge?.code?.transport &&
      transport !== challenge?.transport && transport !in protectedReads
    ) {
      transport.invalidate()
    }
  }

  // Called under lock or during initial restore. Never join requests under the auth mutex.
  @Synchronized
  private fun replaceState(
    next: Active?,
    pending: CodeChallenge? = challenge,
    expectedEpoch: Any? = null
  ) {
    if (expectedEpoch != null && authEpoch !== expectedEpoch) {
      throw EiosSessionUnavailable()
    }
    val previous = active
    val previousCode = challenge
    active = next
    challenge = pending
    if (next == null && pending == null) {
      authEpoch = Any()
    }
    if (previous?.account !== next?.account) {
      if (next != null) {
        authEpoch = next.account
      }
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

  private suspend inline fun <Value> withCandidate(
    transport: EiosApi.SessionTransport,
    action: (EiosApi.SessionTransport) -> Value
  ): Value = try {
    action(transport)
  } finally {
    releaseIfUnused(transport)
  }

  /** A delayed disk read must not undo logout, even if both snapshots are signed out. */
  suspend fun restoreIfUnchanged(
    read: suspend () -> Session?,
    beforePublish: () -> Unit,
  ): AccountIdentity? {
    val epoch = authEpoch
    val restored = read() ?: return null
    return lock.withLock {
      currentCoroutineContext().ensureActive()
      synchronized(this) {
        if (epoch !== authEpoch || active != null || challenge != null) {
          return@withLock null
        }
        beforePublish()
        session = restored
        currentAccount()
      }
    }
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

  private val lifetime get() = if (api.browser) {
    "3m"
  } else {
    "5m"
  }
  private val profilePath get() = if (api.browser) {
    EiosApi.WEB_PROFILE
  } else {
    PROFILE
  }

  /**
   * Starts a password login attempt. Invokes [beforePublish] under [lock] only after the new
   * session is persisted and before [publishAuthorization] makes the new account visible (REV-08).
   */
  suspend fun login(login: String, password: String, beforePublish: () -> Unit = {}): Session? =
    authOperation { epoch ->
      withCandidate(api.SessionTransport()) { transport ->
        val signedIn = signIn(transport, login, password)
        commitSubmission(epoch) {
          if (signedIn == null) {
            replaceState(
              active,
              CodeChallenge(login, transport, clock.markNow() + 5.minutes),
              epoch,
            )
            null
          } else {
            commitSignedInSession(signedIn, transport, epoch, beforePublish)
          }
        }
      }
    }

  /**
   * Confirms the active 2FA [challenge] bound to [login]. Rejects locally with
   * [EiosAuthProblem.CHALLENGE_MISSING] when no matching challenge exists instead of creating an
   * empty transport.
   */
  suspend fun confirm(login: String, code: String, beforePublish: () -> Unit = {}): Session =
    authOperation { epoch ->
      val pending = lock.withLock { challenge }
      if (pending == null || pending.login != login) {
        throw EiosAuthFailure(EiosAuthProblem.CHALLENGE_MISSING)
      }
      val transport = pending.transport ?: throw EiosAuthFailure(EiosAuthProblem.CODE_EXPIRED)
      withCandidate(transport) {
        val signedIn = confirmCode(pending, login, code)
        commitSubmission(epoch) {
          if (challenge !== pending) {
            throw EiosAuthFailure(EiosAuthProblem.CHALLENGE_MISSING)
          }
          commitSignedInSession(signedIn, transport, epoch, beforePublish)
        }
      }
    }

  /**
   * Re-requests the initial 2FA code for the active [challenge] bound to [login], enforcing the
   * 5-minute local resend cooldown in the session owner.
   */
  suspend fun resendCode(
    login: String,
    password: String,
    beforePublish: () -> Unit = {},
  ): Session? = authOperation { epoch ->
    val pending = lock.withLock { challenge }
    if (pending == null || pending.login != login) {
      throw EiosAuthFailure(EiosAuthProblem.CHALLENGE_MISSING)
    }
    if (pending.resendAvailableAt.hasNotPassedNow()) {
      return@authOperation null
    }
    withCandidate(api.SessionTransport()) { transport ->
      val signedIn = signIn(transport, login, password)
      commitSubmission(epoch) {
        if (challenge !== pending) {
          throw EiosAuthFailure(EiosAuthProblem.CHALLENGE_MISSING)
        }
        if (signedIn == null) {
          replaceState(
            active,
            CodeChallenge(login, transport, clock.markNow() + 5.minutes),
            epoch,
          )
          null
        } else {
          commitSignedInSession(signedIn, transport, epoch, beforePublish)
        }
      }
    }
  }

  suspend fun confirmRecovery(code: String): Session = authOperation { epoch ->
    val current = active ?: throw EiosSessionUnavailable()
    val pending = current.recoveryChallenge
      ?: throw EiosAuthFailure(EiosAuthProblem.CHALLENGE_MISSING)
    val transport = pending.code.transport ?: throw EiosAuthFailure(EiosAuthProblem.CODE_EXPIRED)
    val signedIn = confirmCode(pending.code, current.session.login, code)
    commitSubmission(epoch) {
      val latest = sameAccount(current)
      if (latest.recoveryChallenge !== pending) {
        throw EiosAuthFailure(EiosAuthProblem.CHALLENGE_MISSING)
      }
      completeRecovery(latest, transport, signedIn).session
    }
  }

  /** Discards an active recovery 2FA challenge and releases its transport without losing cache. */
  suspend fun cancelRecoveryChallenge() = authOperation { epoch ->
    commitSubmission(epoch) {
      val current = active ?: return@commitSubmission
      if (current.recoveryChallenge == null) {
        return@commitSubmission
      }
      replaceState(
        current.copy(
          recoveryRequired = !current.session.passwordRejected,
          recoveryChallenge = null,
        ),
        expectedEpoch = epoch,
      )
    }
  }

  /** Only a fresh user submission may start another email challenge. */
  suspend fun reauthenticateWithPassword(password: String): Session? = authOperation { epoch ->
    val current = active ?: throw EiosSessionUnavailable()
    val pending = current.recoveryChallenge
    if (pending?.code?.resendAvailableAt?.hasNotPassedNow() == true) {
      return@authOperation null
    }
    if (!current.recoveryRequired && !current.session.passwordRejected && pending == null) {
      throw EiosSessionUnavailable()
    }
    signInAgain(current, password, epoch)?.session
  }

  private suspend fun confirmCode(
    pending: CodeChallenge,
    login: String,
    code: String,
  ): SignedInSession {
    val transport = pending.transport ?: throw EiosAuthFailure(EiosAuthProblem.CODE_EXPIRED)
    val response = try {
      request(verifyingCode = true) {
        transport.send(
          if (api.browser) {
            EiosApi.WEB_AUTH + "auth-by-code"
          } else {
            "/api/auth-by-code"
          },
          body = buildJsonObject {
            put("login", login)
            put("code", code)
            put("lifetime", lifetime)
          },
        )
      }
    } catch (error: EiosAuthFailure) {
      if (error.problem == EiosAuthProblem.CODE_EXPIRED) {
        // Keep only the resend deadline and owner after confirmed expiry.
        pending.transport = null
        transport.invalidate()
      }
      throw error
    }
    validateAuthEnvelope(response.body, response.http, allowChallenge = false)
    return signedInSession(transport, response.body, response.http, login)
  }

  private suspend fun commitSignedInSession(
    signedIn: SignedInSession,
    transport: EiosApi.SessionTransport,
    epoch: Any,
    beforePublish: () -> Unit,
  ): Session {
    val nextActive = Active(signedIn.session, transport, nextAccount(signedIn.profileProbed))
    val committed = persist(nextActive, epoch, clearChallenge = true)
    recordInitialProfile(committed.account, signedIn.initialProfile)
    beforePublish()
    publishAuthorization()
    return committed.session
  }

  suspend fun cancelLogin() = authOperation { epoch ->
    commitSubmission(epoch) { replaceState(active, null, epoch) }
  }

  suspend fun logout(clearAccount: suspend () -> Unit) = withContext(NonCancellable) {
    val saved = lock.withLock {
      val previous = active?.transport
      val cookies = previous?.takeIf { api.browser && it.denial == null }
        ?.snapshotCookies().orEmpty()
      replaceState(null, null)
      publishAuthorization()
      clearAccount()
      cookies
    }
    if (saved.isNotEmpty()) {
      val logout = api.SessionTransport(saved)
      try {
        withTimeoutOrNull(COOKIE_REVOCATION_TIMEOUT_MS) {
          logout.send(EiosApi.WEB_AUTH + "clear-tokens", body = buildJsonObject {})
        }
      } catch (_: EiosError) {
        // Local logout is final even if revocation fails.
      } finally {
        logout.closeAndJoin()
      }
    }
    Unit
  }

  suspend fun ensureSessionReady() = observeAuthorization {
    val restored = active ?: return@observeAuthorization
    // In browser mode userType comes from auth; in mobile mode probe profile at most once.
    if (!api.browser && restored.session.role == null && !restored.account.roleProbeCompleted) {
      authorized(profilePath, emptyMap())
    } else {
      val operation = lock.withLock {
        val current = sameAccount(restored)
        if (current.needsRenewal ||
          (api.browser && current.session.access?.isExpiredJwt(30) == true)
        ) {
          refreshLocked(current, resolveProfile = true)
        } else {
          null
        }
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
    } else {
      current.session
    }
  }

  // Bind photos to the same lifetime as protected reads, including time queued for a slot.
  suspend fun photo(expected: Session, url: String, sameOriginOnly: Boolean): ByteArray {
    val source = lock.withLock {
      val current = active ?: throw EiosSessionUnavailable()
      if (current.session !== expected || current.needsRenewal) {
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

  suspend fun read(path: String, query: Map<String, Int>): JsonObject = observeAuthorization {
    val diagnostic = ProfileDiagnostics.request(path)
    diagnostic?.let { ProfileDiagnostics.log(it.label, "read_start") }
    val reply = authorized(path, query) ?: throw EiosInvalidResponse()
    when {
      reply.isServiceUnavailable() -> throw EiosTransientFailure(reply.http)

      reply.status == 401 -> throw EiosError(
        "ЭИОС не подтвердила данные входа (HTTP 401).",
        reply.http
      )

      reply.status == 404 -> throw EiosHttpFailure(reply.http)

      reply.status !in 200..299 -> throw EiosError(
        "ЭИОС вернула ошибку расписания (HTTP ${reply.status}).",
        reply.http
      )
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
    if (reply?.hasExpiredToken() != true) {
      return acceptReply(first, reply, profile)
    }

    diagnostic?.let { ProfileDiagnostics.log(it.label, "expired_token_reply") }
    if (first.transport !== startedWith.transport) {
      rejectRenewed(first, reply.http)
    }
    val retry = acquireRead(first, profile, expired = reply.http)
    diagnostic?.let { ProfileDiagnostics.log(it.label, "retry_after_expiration") }
    val retried = sendProtected(retry, path, query, allowRetry = false)
    if (retried?.hasExpiredToken() == true) {
      rejectRenewed(retry, retried.http)
    }
    return acceptReply(retry, retried, profile)
  }

  private suspend fun rejectRenewed(source: Active, http: NetworkHttpInfo): Nothing {
    val error = EiosAuthFailure(EiosAuthProblem.SESSION_EXPIRED, http = http)
    lock.withLock {
      val current = reject(source)
      if (current.transport === source.transport) {
        current.account.failure =
          RefreshFailure(error, clock.markNow() + policy.initialServerBackoff)
      }
    }
    throw error
  }

  // No transport reservation or state mutex is held across await().
  private suspend fun acquireRead(
    expected: Active,
    profile: Boolean,
    expired: NetworkHttpInfo? = null
  ): Active {
    val operation = lock.withLock {
      val current = if (expired == null) {
        sameAccount(expected)
      } else {
        reject(expected)
      }
      current.transport.denial?.let {
        throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it)
      }
      if (!current.needsRenewal &&
        !(api.browser && current.session.access?.isExpiredJwt(30) == true)
      ) {
        return current.also(::retainRead)
      }
      if (current.transport !== expected.transport && current.rejected) {
        throw EiosAuthFailure(EiosAuthProblem.SESSION_EXPIRED, http = expired)
      }
      refreshLocked(current, resolveProfile = !profile)
    }
    operation.await()
    return lock.withLock {
      val current = sameAccount(expected)
      if (current.needsRenewal) {
        throw EiosAuthFailure(EiosAuthProblem.SESSION_EXPIRED)
      }
      current.also(::retainRead)
    }
  }

  private suspend fun sendProtected(
    source: Active,
    path: String,
    query: Map<String, Int>,
    allowRetry: Boolean = true
  ): EiosReply? = try {
    val access = checkNotNull(source.session.access)
    if (path == profilePath) {
      readProfile(source.transport, access, allowRetry = allowRetry, protectedRead = true)
    } else {
      source.transport.send(path, query, token = access, allowRetry = allowRetry)
    }
  } finally {
    releaseRead(source.transport)
  }

  private suspend fun acceptReply(
    source: Active,
    reply: EiosReply?,
    profile: Boolean,
  ): EiosReply? = lock.withLock {
    val current = sameAccount(source)
    current.transport.denial?.let { throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it) }
    if (current.recoveryRequired || current.recoveryChallenge != null) {
      throw EiosRecoveryCodeRequired()
    }
    val okReply = current.transport === source.transport &&
      !current.rejected &&
      reply != null &&
      reply.status in 200..299 &&
      reply.body?.flag("success") != false
    if (okReply) {
      val parsedProfile = if (profile) {
        profileBody(reply)
      } else {
        null
      }
      if (parsedProfile != null && current.session.hasConflictingUserId(parsedProfile)) {
        throw EiosSessionUnavailable(
          "Не удалось подтвердить принадлежность сохранённой сессии.",
        )
      }
      if (profile) {
        current.account.roleProbeCompleted = true
      }
      val synced = syncBrowserTokensFromCookies(current.session, current.transport)
      val updated = synced
        .withProfile(parsedProfile)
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

  private fun syncBrowserTokensFromCookies(
    session: Session,
    transport: EiosApi.SessionTransport,
  ): Session {
    if (!api.browser) {
      return session
    }
    val cookieAccess = transport.cookie(EiosApi.OWN_SCHEDULE, "accessToken")
    val cookieRefresh = transport.cookie(EiosApi.WEB_AUTH + "refresh-token", "refreshToken")
    return if (cookieAccess == session.access && cookieRefresh == session.refresh) {
      session
    } else {
      session.withTokens(cookieAccess, cookieRefresh)
    }
  }

  private fun sameAccount(expected: Active): Active =
    active?.takeIf { it.account === expected.account } ?: throw EiosSessionUnavailable()

  @Synchronized
  private fun reject(source: Active): Active {
    val current = sameAccount(source)
    if (current.transport !== source.transport) {
      return current
    }
    return current.copy(rejected = true).also { active = it }
  }

  // Called with lock held. LAZY ensures that even the first send starts outside the mutex.
  private suspend fun refreshLocked(current: Active, resolveProfile: Boolean): Deferred<Unit> {
    current.transport.denial?.let {
      throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it)
    }
    if (current.recoveryRequired || current.recoveryChallenge != null) {
      throw EiosRecoveryCodeRequired()
    }
    if (current.session.passwordRejected) {
      throw EiosAuthFailure(EiosAuthProblem.PASSWORD_REJECTED)
    }
    val account = current.account
    account.refresh?.takeUnless { it.isCompleted }?.let { return it }
    api.paused()?.let { throw EiosRefreshFailure(it) }
    account.failure?.takeIf { it.until.hasNotPassedNow() }?.let { throw it.error }
    account.failure = null
    // Freeze the initiating quota. A later promotion of a waiter cannot reclassify this refresh.
    val work =
      NetworkWork(
        currentCoroutineContext()[NetworkWork]?.priority ?: NetworkPriority.INTERACTIVE
      )
    return account.scope.async(work, start = CoroutineStart.LAZY) {
      try {
        renew(current, resolveProfile)
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (error: Exception) {
        lock.withLock {
          val state = sameAccount(current)
          publishAuthorization((error as? EiosAuthFailure)?.problem)
          if (state.transport === current.transport && !state.recoveryRequired &&
            !state.session.passwordRejected
          ) {
            // The API gate owns overload deadlines. Retain the per-account wave guard
            // only for failures that do not open it (invalid responses, isolated I/O, etc.).
            if (api.paused() == null &&
              (error as? EiosError)?.http?.status !in RateLimitPolicy.overloaded &&
              error.cause !is NetworkPaused
            ) {
              account.failure = RefreshFailure(error, clock.markNow() + policy.initialServerBackoff)
            }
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
        if (current.transport !== source.transport) {
          throw EiosSessionUnavailable()
        }
        current.transport.denial?.let { denial ->
          throw EiosSessionUnavailable("ЭИОС отказала в доступе.", denial)
        }
        if (response == null || response.status == 401 || response.status == 403) {
          // A password sign-in can send an email. Only a user action starts it.
          replaceState(
            current.copy(recoveryRequired = true),
            expectedEpoch = current.account
          )
          throw EiosRecoveryCodeRequired(response?.http)
        }
        val session = rotatedSession(
          response,
          current.session,
          transport
        ).withCookies(transport.snapshotCookies())
        persist(
          current.copy(session = session, transport = transport, rejected = false)
        ).also {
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
          val code = CodeChallenge(
            latest.session.login,
            authTransport,
            clock.markNow() + 5.minutes,
          )
          replaceState(
            latest.copy(recoveryRequired = false, recoveryChallenge = RecoveryChallenge(code)),
            expectedEpoch = epoch
          )
          null
        } else {
          completeRecovery(latest, authTransport, signedIn)
        }
      }
    }

  private suspend fun requireNewPassword(current: Active) {
    val updated = current.copy(
      session = current.session.withPasswordRejected(),
      recoveryRequired = false,
      recoveryChallenge = null
    )
    replaceState(updated, expectedEpoch = current.account)
    if (!current.session.passwordRejected) {
      persist(updated)
    }
  }

  private suspend fun completeRecovery(
    current: Active,
    transport: EiosApi.SessionTransport,
    signedIn: SignedInSession,
  ): Active {
    val existingId = current.session.userId
    val recoveredId = signedIn.session.userId
    if (existingId != null && recoveredId != null && existingId != recoveredId) {
      throw EiosSessionUnavailable(
        "Не удалось подтвердить принадлежность сохранённой сессии. Выполните повторный вход.",
      )
    }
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
    updated: Active,
    epoch: Any = updated.account,
    clearChallenge: Boolean = false
  ): Active = withContext(NonCancellable) {
    if (authEpoch !== epoch) {
      throw EiosSessionUnavailable()
    }
    saveSession(updated.session)
    replaceState(
      updated,
      if (clearChallenge) {
        null
      } else {
        challenge
      },
      epoch
    )
    updated
  }

  private suspend fun refresh(transport: EiosApi.SessionTransport, current: Session): EiosReply? {
    if (api.browser) {
      val path = EiosApi.WEB_AUTH + "refresh-token"
      if (transport.cookie(path, "refreshToken") == null) {
        return null
      }
      return transport.send(path, body = buildJsonObject { put("useCookies", true) })
    }
    val access = current.access ?: return null
    val refresh = current.refresh?.takeIf(String::isNotEmpty) ?: return null
    return transport.send(
      "/api/refresh-token",
      token = access,
      body = buildJsonObject {
        put("accessToken", access)
        put("refreshToken", refresh)
      },
    )
  }

  private fun rotatedSession(
    response: EiosReply,
    current: Session,
    transport: EiosApi.SessionTransport
  ): Session {
    if (response.status !in 200..299) {
      throw EiosRefreshFailure(EiosTransientFailure(response.http))
    }

    fun invalid(): Nothing = throw EiosRefreshFailure(EiosInvalidResponse(response.http))

    val body = response.body ?: invalid()

    if ("success" in body && body.flag("success") != true) {
      invalid()
    }

    val access = if (api.browser) {
      if (body.flag("success") != true) {
        invalid()
      }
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
      if (validAccess == current.access) {
        invalid()
      }
      if ("accessToken" in body && body["accessToken"] != JsonNull &&
        body.text("accessToken") == null
      ) {
        invalid()
      }
      if ("refreshToken" in body && body["refreshToken"] != JsonNull &&
        body.text("refreshToken") == null
      ) {
        invalid()
      }

      body.text("accessToken")?.let {
        if (it != validAccess) {
          invalid()
        }
      }

      body.text("refreshToken")?.let {
        if (it != validRefresh) {
          invalid()
        }
      }
    }

    val userInfo = body["userInfo"] as? JsonObject
    if (current.hasConflictingUserId(userInfo)) {
      throw EiosSessionUnavailable("Не удалось подтвердить принадлежность сохранённой сессии.")
    }
    val updated = current.withTokens(validAccess, validRefresh).withProfile(userInfo)

    return if (api.browser) {
      updated.withCookies(transport.snapshotCookies())
    } else {
      updated
    }
  }

  private class AuthResponse(val body: JsonObject, val http: NetworkHttpInfo)

  private suspend fun signIn(
    transport: EiosApi.SessionTransport,
    login: String,
    password: String,
  ): SignedInSession? {
    val response = request(verifyingPassword = true) {
      transport.send(
        if (api.browser) {
          EiosApi.WEB_AUTH + "auth"
        } else {
          EiosApi.MOBILE_LOGIN_PATH
        },
        body = buildJsonObject {
          put("login", login)
          put("password", password)
          put("lifetime", lifetime)
        },
      )
    }
    val needsCode = validateAuthEnvelope(response.body, response.http, allowChallenge = true)
    return if (needsCode) {
      null
    } else {
      signedInSession(transport, response.body, response.http, login)
    }
  }

  private fun validateAuthEnvelope(
    body: JsonObject,
    http: NetworkHttpInfo,
    allowChallenge: Boolean,
  ): Boolean {
    if ("success" in body) {
      val success = body.flag("success") ?: throw EiosInvalidResponse(http)
      if (!success) {
        throw EiosError("ЭИОС отклонила вход.", http)
      }
    }
    val twoFactor = optionalAuthFlag(body, "twoFactorAuthEnabled", http)
    validateOptionalAuthObject(body, "userInfo", http)
    validateOptionalAuthString(body, "accessToken", http)
    validateOptionalAuthString(body, "refreshToken", http)
    val hasTokenField =
      !body.text("accessToken").isNullOrBlank() || !body.text("refreshToken").isNullOrBlank()
    if (twoFactor && (!allowChallenge || hasTokenField)) {
      throw EiosInvalidResponse(http)
    }
    return twoFactor
  }

  private fun optionalAuthFlag(body: JsonObject, key: String, http: NetworkHttpInfo): Boolean {
    val raw = body[key]
    if (raw == null || raw == JsonNull) {
      return false
    }
    return body.flag(key) ?: throw EiosInvalidResponse(http)
  }

  private fun validateOptionalAuthObject(body: JsonObject, key: String, http: NetworkHttpInfo) {
    val raw = body[key]
    if (raw != null && raw != JsonNull && raw !is JsonObject) {
      throw EiosInvalidResponse(http)
    }
  }

  private fun validateOptionalAuthString(body: JsonObject, key: String, http: NetworkHttpInfo) {
    val raw = body[key]
    if (raw != null && raw != JsonNull && body.text(key) == null) {
      throw EiosInvalidResponse(http)
    }
  }

  private suspend fun signedInSession(
    transport: EiosApi.SessionTransport,
    body: JsonObject,
    http: NetworkHttpInfo,
    login: String,
  ): SignedInSession {
    val access = body.text("accessToken")?.takeIf { it.isNotBlank() && !it.isExpiredJwt() }
      ?: throw EiosInvalidResponse(http)
    if (api.browser && transport.cookie(EiosApi.OWN_SCHEDULE, "accessToken") != access) {
      throw EiosInvalidResponse(http)
    }
    if (api.browser && (
        body.text("refreshToken").isNullOrBlank() ||
          transport.cookie(EiosApi.WEB_AUTH + "refresh-token", "refreshToken") !=
          body.text("refreshToken")
        )
    ) {
      throw EiosInvalidResponse(http)
    }
    val profileReply = readProfile(transport, access)
    val rawProfile = rawProfileBody(profileReply)
    val profile = profileBody(profileReply)
    val profileProbed = profileReply != null && profileReply.status in 200..299
    transport.denial?.let { denial -> throw EiosError("ЭИОС отказала в доступе.", denial) }
    val session = Session(login, access, body.text("refreshToken"), null)
      .withProfile(body["userInfo"] as? JsonObject)
      .withProfile(profile)
      .withCookies(transport.snapshotCookies())
    return SignedInSession(session, rawProfile, profileProbed)
  }

  private suspend fun readProfile(
    transport: EiosApi.SessionTransport,
    access: String,
    optional: Boolean = true,
    allowRetry: Boolean = true,
    protectedRead: Boolean = false
  ): EiosReply? {
    try {
      val response =
        withTimeoutOrNull(PROFILE_READ_TIMEOUT_MS) {
          transport.send(profilePath, token = access, allowRetry = allowRetry)
        }
      if (response == null) {
        ProfileDiagnostics.request(profilePath)?.let {
          ProfileDiagnostics.log(it.label, "read_timeout")
        }
      }
      if (response != null && (optional || !response.isServiceUnavailable())) {
        return response
      }
      if (!optional) {
        throw EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE, http = response?.http)
      }
    } catch (error: EiosConnectionSecurityFailure) {
      throw error
    } catch (error: EiosAuthFailure) {
      if (!optional || (protectedRead && error is NetworkPaused)) {
        throw error
      }
    } catch (error: EiosError) {
      if (!optional || transport.denial != null) {
        throw error
      }
    }
    return null
  }

  private fun rawProfileBody(response: EiosReply?): JsonObject? =
    response?.takeIf { it.status in 200..299 }?.body?.takeUnless { it.flag("success") == false }

  private fun profileBody(response: EiosReply?): JsonObject? =
    response?.takeIf { it.status in 200..299 }?.body?.takeUnless { it.flag("success") == false }
      ?.let { it["userInfo"] as? JsonObject ?: it }

  private suspend fun request(
    verifyingCode: Boolean = false,
    verifyingPassword: Boolean = false,
    send: suspend () -> EiosReply,
  ): AuthResponse {
    val response = send()
    if (response.isServiceUnavailable()) {
      throw EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE, http = response.http)
    }
    if (verifyingCode) {
      rejectInvalidCode(response)
    }
    if (verifyingPassword && response.rejectsPassword()) {
      throw EiosAuthFailure(EiosAuthProblem.PASSWORD_REJECTED, http = response.http)
    }
    if (response.status !in 200..299) {
      val reason = when (response.status) {
        400 -> "ЭИОС не приняла запрос"

        401 -> if (verifyingCode) {
          "ЭИОС не подтвердила код входа"
        } else {
          "ЭИОС не подтвердила данные входа"
        }

        403 -> "ЭИОС отказала в доступе"

        else -> "Ошибка ответа ЭИОС"
      }
      throw EiosError("$reason (HTTP ${response.status}).", response.http)
    }
    val body = response.body ?: throw EiosInvalidResponse(response.http)
    return AuthResponse(body, response.http)
  }

  private fun EiosReply.normalizedErrorTexts(): List<String> {
    val payload = body ?: return emptyList()
    return listOfNotNull(payload.text("message"), payload.text("error"))
      .map { it.lowercase().replace('ё', 'е') }
      .filter(String::isNotBlank)
  }

  private fun EiosReply.rejectsPassword(): Boolean {
    val eligibleStatus = status in setOf(400, 401, 422) ||
      (status in 200..299 && body?.flag("success") == false)
    if (!eligibleStatus) {
      return false
    }
    val messages = normalizedErrorTexts()
    if (messages.isEmpty()) {
      return false
    }
    return messages.any { text -> PASSWORD_REJECTION_MARKERS.any { marker -> marker in text } }
  }

  private fun rejectInvalidCode(response: EiosReply) {
    val body = response.body
    val eligibleStatus = response.status in setOf(400, 401, 410, 422) ||
      (response.status in 200..299 && body != null && body.flag("success") == false)
    if (!eligibleStatus) {
      return
    }
    val messages = response.normalizedErrorTexts()
    if (response.status == 410 ||
      messages.any { text -> CODE_EXPIRED_MARKERS.any { marker -> marker in text } }
    ) {
      throw EiosAuthFailure(EiosAuthProblem.CODE_EXPIRED, http = response.http)
    }
    if (messages.any { text -> CODE_REJECTED_MARKERS.any { marker -> marker in text } }) {
      val status = if (response.status in 200..299) {
        ""
      } else {
        " (HTTP ${response.status})"
      }
      throw EiosAuthFailure(
        EiosAuthProblem.CODE_REJECTED,
        "ЭИОС не подтвердила код входа$status.",
        response.http,
      )
    }
  }

  private suspend fun <Value> authOperation(action: suspend (Any) -> Value): Value =
    observeAuthorization {
      val epoch = authEpoch
      submissions.withLock {
        if (authEpoch !== epoch) {
          throw EiosSessionUnavailable()
        }
        action(epoch)
      }
    }

  private suspend fun <Value> commitSubmission(epoch: Any, action: suspend () -> Value): Value =
    lock.withLock {
      if (authEpoch !== epoch) {
        throw EiosSessionUnavailable()
      }
      action()
    }

  private suspend fun <Value> observeAuthorization(action: suspend () -> Value): Value {
    val account = active?.account
    try {
      return action().also { lock.withLock { publishAuthorization() } }
    } catch (error: EiosAuthFailure) {
      lock.withLock {
        if (active?.account === account) {
          publishAuthorization(error.problem)
        }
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

  /**
   * Downloads a profile photo using the shared session authorization and refresh pipeline
   * (`RISK-11`): joins the active account refresh if the token expired before download, retries
   * once after HTTP 401 only when local expiry or concurrent transport rotation is confirmed,
   * never initiates speculative refresh on an unconfirmed binary 401, and rejects stale results
   * after logout, account switch, or transport denial.
   */
  suspend fun photo(expected: AccountIdentity, url: String, sameOriginOnly: Boolean): ByteArray =
    observeAuthorization {
      val first = acquirePhotoRead(expected)
      val bytes = try {
        downloadWithRetainedTransport(first, url, sameOriginOnly)
      } catch (error: PhotoHttpFailure) {
        handlePhotoHttpFailure(expected, first, url, sameOriginOnly, error)
      }
      lock.withLock {
        val current = active ?: throw EiosSessionUnavailable()
        if (current.account !== first.account) {
          throw EiosSessionUnavailable()
        }
        current.transport.denial?.let {
          throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it)
        }
      }
      bytes
    }

  private suspend fun acquirePhotoRead(
    expected: AccountIdentity,
    expiredFrom: Active? = null,
    expiredHttp: NetworkHttpInfo? = null,
  ): Active {
    val operation = lock.withLock {
      val current = matchingPhotoActive(expected)
      val source = if (expiredFrom != null && expiredHttp != null) {
        reject(expiredFrom)
      } else {
        current
      }
      source.transport.denial?.let { throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it) }
      if (!source.needsRenewal &&
        !(api.browser && source.session.access?.isExpiredJwt(30) == true)
      ) {
        return source.also(::retainRead)
      }
      if (expiredFrom != null && source.transport !== expiredFrom.transport && source.rejected) {
        throw EiosAuthFailure(EiosAuthProblem.SESSION_EXPIRED, http = expiredHttp)
      }
      refreshLocked(source, resolveProfile = false)
    }
    operation.await()
    return lock.withLock {
      val current = matchingPhotoActive(expected)
      current.transport.denial?.let { throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it) }
      if (current.needsRenewal) {
        throw EiosAuthFailure(EiosAuthProblem.SESSION_EXPIRED)
      }
      current.also(::retainRead)
    }
  }

  private fun matchingPhotoActive(expected: AccountIdentity): Active {
    val current = active ?: throw EiosSessionUnavailable()
    if (current.account.generation != expected.sessionGeneration ||
      current.session.login != expected.login ||
      !current.toAccountIdentity().matchesScheduleAccount(expected)
    ) {
      throw EiosSessionUnavailable()
    }
    return current
  }

  private suspend fun downloadWithRetainedTransport(
    source: Active,
    url: String,
    sameOriginOnly: Boolean,
  ): ByteArray = try {
    source.transport.photo(url, checkNotNull(source.session.access), sameOriginOnly)
  } finally {
    releaseRead(source.transport)
  }

  private suspend fun handlePhotoHttpFailure(
    expected: AccountIdentity,
    first: Active,
    url: String,
    sameOriginOnly: Boolean,
    error: PhotoHttpFailure,
  ): ByteArray {
    if (error.http.status == 403) {
      first.transport.denial?.let { throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it) }
      throw error
    }
    if (error.http.status != 401) {
      throw error
    }
    val confirmedExpiredOrRotated = lock.withLock {
      val current = matchingPhotoActive(expected)
      current.transport.denial?.let { throw EiosSessionUnavailable("ЭИОС отказала в доступе.", it) }
      current.transport !== first.transport ||
        first.session.access?.isExpiredJwt() == true ||
        first.transport.missingBrowserAccess
    }
    if (!confirmedExpiredOrRotated) {
      throw error
    }
    val retry = acquirePhotoRead(expected, expiredFrom = first, expiredHttp = error.http)
    return downloadWithRetainedTransport(retry, url, sameOriginOnly)
  }

  @Synchronized
  private fun publishAuthorization(problem: EiosAuthProblem? = null) {
    val current = active
    val phase = when {
      current?.recoveryChallenge != null || (current == null && challenge != null) ->
        EiosAuthPhase.CODE_REQUIRED

      current == null -> EiosAuthPhase.SIGNED_OUT

      current.session.passwordRejected -> EiosAuthPhase.PASSWORD_REQUIRED

      current.recoveryRequired -> EiosAuthPhase.PASSWORD_REQUIRED

      current.needsRenewal -> EiosAuthPhase.EXPIRED

      else -> EiosAuthPhase.READY
    }
    val pendingCode = current?.recoveryChallenge?.code ?: challenge.takeIf { current == null }
    val nextAuth = EiosAuthState(phase, problem, pendingCode?.resendAvailableAt)
    val nextAccount = current?.toAccountIdentity()
    accountState.value = nextAccount
    if (BuildConfig.DEBUG && authState.value.phase != phase) {
      safelyLogEios { androidEiosLog("KemsuCheck", "AUTH phase=$phase") }
    }
    authState.value = nextAuth
    sessionSnapshot.value = AuthSessionState(nextAuth, nextAccount)
  }

  companion object {
    private const val COOKIE_REVOCATION_TIMEOUT_MS = 5_000L
    private const val PROFILE_READ_TIMEOUT_MS = 5_000L
    const val PROFILE = "/api/security/users"

    // Confirmed on live EIOS (I.4.6): "Некорректный логин/пароль пользователя!" on HTTP 401.
    // Remaining markers preserve legacy/synthetic contract compatibility.
    private val PASSWORD_REJECTION_MARKERS = listOf(
      "некорректный логин/пароль",
      "некорректный логин или пароль",
      "invalid password",
      "incorrect password",
      "wrong password",
      "invalid credentials",
      "неверный пароль",
      "неправильный пароль",
      "неверный логин или пароль",
    )

    // Unconfirmed on live EIOS; synthetic/legacy markers only until real 2FA is verified.
    private val CODE_EXPIRED_MARKERS = listOf("expired", "просроч", "истек")
    private val CODE_REJECTED_MARKERS = listOf(
      "invalid code",
      "wrong code",
      "incorrect code",
      "неверный код",
      "неправильный код",
      "некорректный код",
      "код неверный",
      "код неверен",
    )
  }
}

private fun EiosReply.hasExpiredToken() =
  status == 401 && body?.text("message")?.trim() == "jwt expired"

private fun EiosReply.isServiceUnavailable() = status == 408 || status == 429 || status in 500..599

private fun String.isExpiredJwt(leewaySeconds: Long = 0): Boolean {
  val payload =
    split('.', limit = 3).takeIf { it.size == 3 }?.get(1)?.decodeBase64() ?: return false
  val claims = runCatching { Json.decodeFromString<JsonObject>(payload.utf8()) }.getOrNull()
  val expiration = (claims?.get("exp") as? JsonPrimitive)?.longOrNull ?: return false
  return expiration <= System.currentTimeMillis() / 1000 + leewaySeconds
}
