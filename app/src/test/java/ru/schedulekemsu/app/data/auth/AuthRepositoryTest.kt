package ru.schedulekemsu.app.data.auth

import io.ktor.utils.io.ByteReadChannel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosRecoveryCodeRequired
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.Response
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.AuthSessionState
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.reply

internal class AuthRepositoryTest : EiosApiTestSupport() {
  @Test
  fun oldSessionPayloadIsSanitizedOnceWithoutRelaxingFileSchema() {
    val fields = """
      "login":"fixture","access":"a","refresh":"r","teacherName":null,
      "accountType":"STUDENT","cookies":["c=v"],"userId":42,"passwordRejected":true
    """.trimIndent()
    fun decode(extra: String) = ru.schedulekemsu.app.decodeStoredSession(
      "{$fields,$extra}".encodeToByteArray(),
      fromPreferences = false,
    )
    val (session, rewrite) = decode(""""password":"obsolete-marker"""")
    assertTrue(rewrite)
    assertTrue(session.passwordRejected)
    assertEquals(42L, session.userId)
    assertEquals(AccountType.STUDENT, session.role)
    assertTrue(session.access == "a" && session.refresh == "r" && session.cookies == listOf("c=v"))
    val encoded = kotlinx.serialization.json.Json.encodeToString(session)
    assertFalse("obsolete-marker" in encoded)
    assertFalse("\"password\"" in encoded)
    assertFalse(ru.schedulekemsu.app.decodeStoredSession(encoded.encodeToByteArray(), false).second)
    assertTrue(runCatching { decode(""""password":{}""") }.isFailure)
    assertTrue(runCatching { decode(""""unexpected":true""") }.isFailure)
  }

  @Test
  fun logoutDuringDiskReadInvalidatesEvenSignedOutEpoch() = runBlocking {
    val manager = EiosSessionManager(testApi { error("Unexpected request") }) {}
    val started = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val repository = AuthRepository(
      sessionManager = manager,
      readStoredSession = {
        started.complete(Unit)
        release.await()
        Session("fixture", null, null, null)
      },
    )
    val restore = async { repository.restoreStoredSession() }
    started.await()
    repository.logout()
    release.complete(Unit)
    assertNull(restore.await())
    assertNull(repository.currentAccount())
  }

  @Test
  fun firstLoginPersistsSessionAndPublishesSecretFreeIdentity() = runBlocking {
    val saved = CopyOnWriteArrayList<Session>()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, STUDENT_TOKENS)
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) { saved += it }
    val authRepository = AuthRepository(manager)

    val signedIn = checkNotNull(authRepository.login("student-1", "secret-pass"))

    assertEquals("student-1", signedIn.login)
    assertFalse("\"password\"" in kotlinx.serialization.json.Json.encodeToString(signedIn))
    assertSame(signedIn, saved.single())
    assertEquals(EiosAuthPhase.READY, authRepository.authorization.value.phase)
    val identity = checkNotNull(authRepository.account.value)
    assertEquals("student-1", identity.login)
    assertEquals(AccountType.STUDENT, identity.role)
    assertNull(identity.teacherName)
    assertTrue(identity.sessionGeneration > 0L)
    assertEquals(
      AuthSessionState(authRepository.authorization.value, identity),
      authRepository.state.value,
    )
  }

  @Test
  fun twoFactorLoginRequiresCodeThenCompletesSession() = runBlocking {
    val saved = CopyOnWriteArrayList<Session>()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, CODE_REQUIRED)
        "/api/auth-by-code" -> request.reply(200, STUDENT_TOKENS)
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) { saved += it }
    val authRepository = AuthRepository(manager)

    assertNull(authRepository.login("student-2fa", "secret-pass"))
    assertEquals(EiosAuthPhase.CODE_REQUIRED, authRepository.authorization.value.phase)
    assertNull(authRepository.account.value)
    assertTrue(saved.isEmpty())

    val confirmed = authRepository.confirm("student-2fa", "123456")

    assertEquals("student-2fa", confirmed.login)
    assertEquals(1, saved.size)
    assertEquals(EiosAuthPhase.READY, authRepository.authorization.value.phase)
    assertEquals("student-2fa", authRepository.account.value?.login)
    assertEquals(AccountType.STUDENT, authRepository.account.value?.role)
  }

  @Test
  fun cancelLoginClearsPendingChallengeWithoutPersistingSession() = runBlocking {
    val saved = CopyOnWriteArrayList<Session>()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, CODE_REQUIRED)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) { saved += it }
    val authRepository = AuthRepository(manager)

    assertNull(authRepository.login("student-cancel", "secret-pass"))
    assertEquals(EiosAuthPhase.CODE_REQUIRED, authRepository.authorization.value.phase)

    authRepository.cancelLogin()

    assertEquals(EiosAuthPhase.SIGNED_OUT, authRepository.authorization.value.phase)
    assertNull(authRepository.account.value)
    assertNull(authRepository.session)
    assertTrue(saved.isEmpty())
  }

  @Test
  fun restoreStoredSessionLoadsOnceAndRestoreSessionRefreshesExpiredToken() = runBlocking {
    val reads = AtomicInteger()
    val refreshed = CopyOnWriteArrayList<Session>()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/refresh-token" -> request.reply(200, REFRESHED_TOKENS)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val stored = Session(
      login = "student-stored",
      access = EXPIRED_JWT,
      refresh = "stored-refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    val manager = EiosSessionManager(api) { refreshed += it }
    val authRepository = AuthRepository(
      sessionManager = manager,
      readStoredSession = {
        reads.incrementAndGet()
        stored
      },
    )

    val firstRestore = authRepository.restoreStoredSession()
    val secondRestore = authRepository.restoreStoredSession()

    assertSame(stored, authRepository.session)
    assertEquals(authRepository.currentAccount(), firstRestore)
    assertEquals(firstRestore, secondRestore)
    assertEquals(1, reads.get())
    val beforeRefresh = checkNotNull(authRepository.account.value)
    assertEquals(EiosAuthPhase.EXPIRED, authRepository.authorization.value.phase)

    authRepository.ensureSessionReady()

    assertEquals(EiosAuthPhase.READY, authRepository.authorization.value.phase)
    assertEquals("refreshed-access", authRepository.session?.access)
    assertEquals(1, refreshed.size)
    // Refresh continues the same session generation rather than starting a new account session.
    assertEquals(beforeRefresh, authRepository.account.value)
  }

  @Test
  fun replacePasswordRecoversDirectlyAndThroughTwoFactorContinuingSession() = runBlocking {
    val requireCode = AtomicInteger(0)
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> {
          if (requireCode.getAndIncrement() == 0) {
            request.reply(200, STUDENT_TOKENS)
          } else {
            request.reply(200, CODE_REQUIRED)
          }
        }

        "/api/auth-by-code" -> request.reply(200, REFRESHED_TOKENS)

        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)

        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(manager)
    val rejectedSession = Session(
      login = "student-recover",
      access = EXPIRED_JWT,
      refresh = "old-refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
      passwordRejected = true,
    )
    authRepository.session = rejectedSession
    val initialIdentity = checkNotNull(authRepository.account.value)
    assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, authRepository.authorization.value.phase)

    val directRecovered = authRepository.reauthenticateWithPassword("new-password-1")
    assertNotNull(directRecovered)
    assertEquals(EiosAuthPhase.READY, authRepository.authorization.value.phase)
    assertEquals(initialIdentity.sessionGeneration, authRepository.account.value?.sessionGeneration)

    val secondRejected = rejectedSession.copyWithRejected()
    authRepository.session = secondRejected
    val secondIdentity = checkNotNull(authRepository.account.value)
    assertNull(authRepository.reauthenticateWithPassword("new-password-2"))
    assertEquals(EiosAuthPhase.CODE_REQUIRED, authRepository.authorization.value.phase)

    val recoveredWithCode = authRepository.confirmRecovery("654321")
    assertEquals("refreshed-access", recoveredWithCode.access)
    assertEquals(EiosAuthPhase.READY, authRepository.authorization.value.phase)
    assertEquals(secondIdentity.sessionGeneration, authRepository.account.value?.sessionGeneration)
  }

  @Test
  fun logoutClearsStorageNotifiesListenersClearsProfileAndAttemptsServerRevocation() = runBlocking {
    val clearStorageCalls = AtomicInteger()
    val clearTokensCalls = AtomicInteger()
    val events = CopyOnWriteArrayList<SessionChangeEvent>()
    val api = testApi(browser = true) { request ->
      when (request.url.encodedPath) {
        EiosApi.WEB_AUTH + "clear-tokens" -> {
          clearTokensCalls.incrementAndGet()
          request.reply(503, "{}")
        }

        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(
      sessionManager = manager,
      clearAccountStorage = { clearStorageCalls.incrementAndGet() },
    )
    authRepository.addSessionChangeListener { event -> events += event }
    val authorizedClient = SessionAuthorizedClient(manager)
    val profiles = createProfileRepository(api, authRepository, authorizedClient)
    val session = Session(
      login = "student-logout",
      access = "access-token",
      refresh = "refresh-token",
      teacherName = null,
      accountType = AccountType.STUDENT,
      cookies = listOf("refreshToken=cookie-refresh; Path=/; Secure; HttpOnly"),
    )
    authRepository.session = session
    profiles.saveProfile(UserProfile(role = AccountType.STUDENT, name = "Student Name"))
    assertNotNull(profiles.cachedProfile())

    authRepository.logout()

    assertEquals(1, clearStorageCalls.get())
    assertEquals(1, clearTokensCalls.get())
    assertEquals(EiosAuthPhase.SIGNED_OUT, authRepository.authorization.value.phase)
    assertNull(authRepository.account.value)
    assertNull(authRepository.session)
    assertNull(profiles.cachedProfile())
    assertEquals(SessionChangeEvent.LOGGED_OUT, events.last())
    assertEquals(
      AuthSessionState(authRepository.authorization.value, null),
      authRepository.state.value,
    )
  }

  @Test
  fun switchingAccountUpdatesIdentityAtomicallyAndPreservesTeacherStub() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, TEACHER_TOKENS)
        EiosSessionManager.PROFILE -> request.reply(200, TEACHER_PROFILE)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(manager)
    val authorizedClient = SessionAuthorizedClient(manager)
    val profiles = createProfileRepository(api, authRepository, authorizedClient)

    authRepository.session = Session(
      login = "student-a",
      access = "student-access",
      refresh = "student-refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    profiles.saveProfile(UserProfile(role = AccountType.STUDENT, name = "Student A"))
    val studentIdentity = checkNotNull(authRepository.account.value)

    val teacherSession = checkNotNull(authRepository.login("teacher-b", "teacher-password"))

    assertEquals("teacher-b", teacherSession.login)
    val teacherIdentity = checkNotNull(authRepository.account.value)
    assertEquals("teacher-b", teacherIdentity.login)
    assertEquals(AccountType.TEACHER, teacherIdentity.role)
    assertEquals("Иванов Иван Иванович", teacherIdentity.teacherName)
    assertTrue(teacherIdentity.sessionGeneration > studentIdentity.sessionGeneration)
    assertFalse(authorizedClient.isSameAccount(studentIdentity))
    assertTrue(authorizedClient.isSameAccount(teacherIdentity))
    assertNull(profiles.cachedProfile())
    assertEquals(
      AuthSessionState(authRepository.authorization.value, teacherIdentity),
      authRepository.state.value,
    )
  }

  @Test
  fun immediateReloginWithSameLoginCreatesNewSessionGenerationAndRejectsPreviousAccount() =
    runBlocking {
      val api = testApi { request ->
        when (request.url.encodedPath) {
          EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, STUDENT_TOKENS)
          EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)
          else -> error("Unexpected route: ${request.url.encodedPath}")
        }
      }
      val manager = EiosSessionManager(api) {}
      val authRepository = AuthRepository(manager)
      val authorizedClient = SessionAuthorizedClient(manager)

      checkNotNull(authRepository.login("same-login", "password-1"))
      val firstIdentity = checkNotNull(authorizedClient.currentAccount())

      authRepository.logout()
      assertNull(authorizedClient.currentAccount())
      assertFalse(authorizedClient.isSameAccount(firstIdentity))

      checkNotNull(authRepository.login("same-login", "password-1"))
      val secondIdentity = checkNotNull(authorizedClient.currentAccount())

      assertEquals(firstIdentity.login, secondIdentity.login)
      assertEquals(firstIdentity.role, secondIdentity.role)
      assertNotEquals(firstIdentity.sessionGeneration, secondIdentity.sessionGeneration)
      assertFalse(authorizedClient.isSameAccount(firstIdentity))
      assertFalse(authorizedClient.isSameScheduleAccount(firstIdentity))
      assertTrue(authorizedClient.isSameAccount(secondIdentity))

      // Direct re-login under the same login without explicit logout also advances generation.
      checkNotNull(authRepository.login("same-login", "password-1"))
      val thirdIdentity = checkNotNull(authorizedClient.currentAccount())
      assertTrue(thirdIdentity.sessionGeneration > secondIdentity.sessionGeneration)
      assertFalse(authorizedClient.isSameAccount(secondIdentity))
      assertTrue(authorizedClient.isSameAccount(thirdIdentity))
    }

  @Test
  fun accountIdentityAndPublicAuthStateContainNoSecrets() = runBlocking {
    val secretPassword = "ultra-secret-password-99"
    val secretAccess = "secret-access-jwt-99"
    val secretRefresh = "secret-refresh-jwt-99"
    val secretCookie = "refreshToken=secret-cookie-99; Path=/; Secure"
    val secretCode = "778899"
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, CODE_REQUIRED)

        "/api/auth-by-code" -> request.reply(
          200,
          """{"accessToken":"$secretAccess","refreshToken":"$secretRefresh"}""",
          setCookies = listOf(secretCookie),
        )

        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)

        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(manager)

    assertNull(authRepository.login("student-secret", secretPassword))
    authRepository.confirm("student-secret", secretCode)

    val identity = checkNotNull(authRepository.account.value)
    val state = authRepository.state.value
    val authState = authRepository.authorization.value

    val secretValues = listOf(
      secretPassword,
      secretAccess,
      secretRefresh,
      "secret-cookie-99",
      secretCode,
    )
    val publicRepresentations = listOf(
      identity.toString(),
      state.toString(),
      authState.toString(),
    )
    for (representation in publicRepresentations) {
      for (secret in secretValues) {
        assertFalse("Secret leaked in $representation", representation.contains(secret))
      }
    }

    val identityFieldNames = AccountIdentity::class.java.declaredFields.map { field -> field.name }
    val forbiddenNames = setOf(
      "password",
      "access",
      "accessToken",
      "refresh",
      "refreshToken",
      "cookies",
    )
    assertTrue(identityFieldNames.none { name -> name in forbiddenNames })
  }

  @Test
  fun authRepositoryAndAuthorizedClientShareSingleSessionManager() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, STUDENT_TOKENS)
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(manager)
    val authorizedClient = SessionAuthorizedClient(manager)

    assertSame(authRepository.authorization, manager.authorization)
    assertSame(authRepository.account, manager.account)

    val loggedIn = checkNotNull(authRepository.login("shared-user", "shared-pass"))
    assertSame(loggedIn, authRepository.session)
    assertSame(loggedIn, manager.session)
    assertEquals(authRepository.account.value, authorizedClient.currentAccount())

    authRepository.logout()
    assertNull(authRepository.session)
    assertNull(manager.session)
    assertNull(authorizedClient.currentAccount())
    assertEquals(EiosAuthPhase.SIGNED_OUT, authRepository.authorization.value.phase)
  }

  @Test
  fun sessionSwapClearsProfileAndLogoutResetsIdentity() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, STUDENT_TOKENS)
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(manager)
    val authorizedClient = SessionAuthorizedClient(manager)
    val profiles = createProfileRepository(api, authRepository, authorizedClient)

    val signedIn = checkNotNull(authRepository.login("profile-user", "profile-pass"))
    assertSame(signedIn, authRepository.session)
    assertEquals("profile-user", authRepository.account.value?.login)
    profiles.saveProfile(UserProfile(role = AccountType.STUDENT, name = "Profile User"))
    assertNotNull(profiles.cachedProfile())

    // Swapping session through AuthRepository clears the profile cache and advances identity.
    val replacement = Session(
      login = "other-user",
      access = "other-access",
      refresh = "other-refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    authRepository.session = replacement
    assertSame(replacement, manager.session)
    assertEquals("other-user", manager.account.value?.login)
    assertNull(profiles.cachedProfile())

    authRepository.logout()
    assertNull(manager.session)
    assertNull(manager.account.value)
    assertEquals(EiosAuthPhase.SIGNED_OUT, manager.authorization.value.phase)
  }

  @Test
  fun accountSwitchCancelsAndRejectsInFlightOperationsFromPreviousSession() = runBlocking {
    withTimeout(5_000L) {
      val readStarted = CompletableDeferred<Unit>()
      val releaseRead = CompletableDeferred<Unit>()
      val photoStarted = CompletableDeferred<Unit>()
      val releasePhoto = CompletableDeferred<Unit>()
      val api = testApi { request ->
        when (request.url.encodedPath) {
          "/private/slow" -> {
            readStarted.complete(Unit)
            releaseRead.await()
            request.reply(200, """{"success":true,"value":1}""")
          }

          "/photo/slow" -> {
            photoStarted.complete(Unit)
            releasePhoto.await()
            Response(
              200,
              "",
              contentType = "image/png",
              channel = ByteReadChannel(validPngHeader),
            )
          }

          "/photo/current" -> Response(
            200,
            "",
            contentType = "image/png",
            channel = ByteReadChannel(validPngHeader),
          )

          else -> error("Unexpected route: ${request.url.encodedPath}")
        }
      }
      val manager = EiosSessionManager(api) {}
      val authRepository = AuthRepository(manager)
      val authorizedClient = SessionAuthorizedClient(manager)

      authRepository.session = Session(
        login = "user-a",
        access = "access-a",
        refresh = "refresh-a",
        teacherName = null,
        accountType = AccountType.STUDENT,
      )
      val identityA = checkNotNull(authorizedClient.currentAccount())

      val slowRead = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { authorizedClient.read("/private/slow") }
      }
      val slowPhoto = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { authorizedClient.downloadPhoto(identityA, "/photo/slow", true) }
      }
      readStarted.await()
      photoStarted.await()

      // Switch to user-b while user-a operations are in flight.
      authRepository.session = Session(
        login = "user-b",
        access = "access-b",
        refresh = "refresh-b",
        teacherName = null,
        accountType = AccountType.STUDENT,
      )
      val identityB = checkNotNull(authorizedClient.currentAccount())
      releaseRead.complete(Unit)
      releasePhoto.complete(Unit)

      assertTrue(slowRead.await().exceptionOrNull() is CancellationException)
      assertTrue(slowPhoto.await().exceptionOrNull() is CancellationException)
      assertFalse(authorizedClient.isSameAccount(identityA))
      assertTrue(authorizedClient.isSameAccount(identityB))

      // Stale identity from previous session cannot download photos for the new session.
      val stalePhoto = runCatching {
        authorizedClient.downloadPhoto(identityA, "/photo/current", true)
      }
      assertTrue(stalePhoto.exceptionOrNull() is EiosSessionUnavailable)
      assertArrayEquals(
        validPngHeader,
        authorizedClient.downloadPhoto(identityB, "/photo/current", true),
      )
    }
  }

  @Test
  fun expiredRefreshWaitsForExplicitPassword() = runBlocking {
    val paths = CopyOnWriteArrayList<String>()
    val clock = TestTimeSource()
    val api = testApi { request ->
      paths += request.url.encodedPath
      when (request.url.encodedPath) {
        "/api/refresh-token" -> request.reply(403, "{}")
        EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, REFRESHED_TOKENS)
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)
        "/private/data" -> request.reply(200, """{"success":true}""")
        else -> error("Unexpected route: ${request.url.encodedPath}")
      }
    }
    val manager = EiosSessionManager(api, clock) {}
    val authRepository = AuthRepository(manager)
    val authorizedClient = SessionAuthorizedClient(manager)
    authRepository.session = Session(
      login = "student-saved-pass",
      access = EXPIRED_JWT,
      refresh = "expired-refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    val originalIdentity = checkNotNull(authRepository.account.value)

    val restoreError = runCatching { authRepository.ensureSessionReady() }.exceptionOrNull()
    assertTrue(restoreError is EiosRecoveryCodeRequired)
    assertEquals(EiosAuthPhase.PASSWORD_REQUIRED, authRepository.authorization.value.phase)
    assertEquals(listOf("/api/refresh-token"), paths)

    val recovered = authRepository.reauthenticateWithPassword("saved-password")
    assertNotNull(recovered)
    assertEquals("refreshed-access", recovered?.access)
    assertFalse("\"password\"" in kotlinx.serialization.json.Json.encodeToString(recovered))
    assertEquals(EiosAuthPhase.READY, authRepository.authorization.value.phase)
    assertEquals(
      originalIdentity.sessionGeneration,
      authRepository.account.value?.sessionGeneration,
    )
    assertTrue(authorizedClient.isSameAccount(originalIdentity))
    val payload = authorizedClient.read("/private/data")
    assertEquals("true", payload["success"].toString())
  }

  @Test
  fun logoutClearsCachesBeforeServerRevocationAndOnStorageFailureWithoutWipingNewSession() =
    runBlocking {
      withTimeout(5_000L) {
        val clearTokensStarted = CompletableDeferred<Unit>()
        val releaseClearTokens = CompletableDeferred<Unit>()
        val logoutEvents = AtomicInteger()
        val api = testApi(browser = true) { request ->
          when (request.url.encodedPath) {
            EiosApi.WEB_AUTH + "clear-tokens" -> {
              clearTokensStarted.complete(Unit)
              releaseClearTokens.await()
              request.reply(200, """{"success":true}""")
            }

            else -> error("Unexpected route: ${request.url.encodedPath}")
          }
        }
        val manager = EiosSessionManager(api) {}
        val authRepository = AuthRepository(manager)
        authRepository.addSessionChangeListener { event ->
          if (event == SessionChangeEvent.LOGGED_OUT) {
            logoutEvents.incrementAndGet()
          }
        }
        val authorizedClient = SessionAuthorizedClient(manager)
        val profiles = createProfileRepository(api, authRepository, authorizedClient)

        authRepository.session = Session(
          login = "user-before-logout",
          access = "access-1",
          refresh = "refresh-1",
          teacherName = null,
          accountType = AccountType.STUDENT,
          cookies = listOf("refreshToken=cookie-1; Path=/; Secure; HttpOnly"),
        )
        profiles.saveProfile(UserProfile(role = AccountType.STUDENT, name = "Old User"))
        assertNotNull(profiles.cachedProfile())

        val logoutJob = async(start = CoroutineStart.UNDISPATCHED) { authRepository.logout() }
        clearTokensStarted.await()

        // In-memory caches are already cleared before best-effort server revocation finishes.
        assertEquals(1, logoutEvents.get())
        assertNull(profiles.cachedProfile())

        // A new session started while server revocation is finishing must not be wiped on return.
        authRepository.session = Session(
          login = "user-after-logout",
          access = "access-2",
          refresh = "refresh-2",
          teacherName = null,
          accountType = AccountType.STUDENT,
        )
        profiles.saveProfile(UserProfile(role = AccountType.STUDENT, name = "New User"))
        releaseClearTokens.complete(Unit)
        logoutJob.await()

        assertEquals(1, logoutEvents.get())
        assertEquals("New User", profiles.cachedProfile()?.name)

        // Storage failure during logout still clears in-memory caches exactly once.
        val failingAuth = AuthRepository(
          sessionManager = EiosSessionManager(api) {},
          clearAccountStorage = { error("disk failure") },
        )
        val failingEvents = AtomicInteger()
        failingAuth.addSessionChangeListener { event ->
          if (event == SessionChangeEvent.LOGGED_OUT) {
            failingEvents.incrementAndGet()
          }
        }
        failingAuth.session = Session(
          login = "user-failing-storage",
          access = "access-3",
          refresh = "refresh-3",
          teacherName = null,
          accountType = AccountType.STUDENT,
        )
        assertTrue(runCatching { failingAuth.logout() }.isFailure)
        assertEquals(1, failingEvents.get())
        assertNull(failingAuth.account.value)
      }
    }

  @Test
  fun interactiveAccountSwitchInvalidatesPreviousCachesBeforePublishingNewAccountRev08() =
    runBlocking {
      var mode = 0
      val api = testApi { request ->
        when (request.url.encodedPath) {
          EiosApi.MOBILE_LOGIN_PATH -> when (mode) {
            0 -> request.reply(
              401,
              """{"success":false,"message":"Некорректный логин/пароль пользователя!"}""",
            )

            1 -> request.reply(200, STUDENT_TOKENS)

            else -> request.reply(200, CODE_REQUIRED)
          }

          "/api/auth-by-code" -> request.reply(200, TEACHER_TOKENS)

          EiosSessionManager.PROFILE -> when (mode) {
            1 -> request.reply(200, STUDENT_PROFILE)
            else -> request.reply(200, TEACHER_PROFILE)
          }

          else -> error("Unexpected route: ${request.url.encodedPath}")
        }
      }
      val manager = EiosSessionManager(api) {}
      val authRepository = AuthRepository(manager)
      val authorizedClient = SessionAuthorizedClient(manager)
      val profiles = createProfileRepository(api, authRepository, authorizedClient)

      authRepository.session = Session(
        login = "student-a",
        access = "access-a",
        refresh = "refresh-a",
        teacherName = null,
        accountType = AccountType.STUDENT,
      )
      profiles.saveProfile(UserProfile(role = AccountType.STUDENT, name = "Student A"))
      assertEquals("Student A", profiles.cachedProfile()?.name)

      // Failed interactive login must NOT wipe account A's offline cache.
      assertTrue(runCatching { authRepository.login("student-b", "wrong") }.isFailure)
      assertEquals("student-a", authRepository.currentAccount()?.login)
      assertEquals("Student A", profiles.cachedProfile()?.name)

      // Observe accountState synchronously on Dispatchers.Unconfined at the exact moment
      // accountState.value is updated inside publishAuthorization().
      val observedCacheOnPublish = CopyOnWriteArrayList<Pair<String?, String?>>()
      val collector = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
        authRepository.account.collect { identity ->
          observedCacheOnPublish += identity?.login to profiles.cachedProfile()?.name
        }
      }
      try {
        mode = 1
        checkNotNull(authRepository.login("student-b", "good-pass"))
        assertTrue(
          "Previous cache must already be null when student-b is published",
          observedCacheOnPublish.any { (login, cachedName) ->
            login == "student-b" && cachedName == null
          },
        )
        assertTrue(
          "Old account A cache must never be visible alongside student-b",
          observedCacheOnPublish.none { (login, cachedName) ->
            login == "student-b" && cachedName != null
          },
        )

        // Populate student-b cache, then switch via 2FA confirm to teacher-c.
        profiles.saveProfile(UserProfile(role = AccountType.STUDENT, name = "Student B"))
        assertEquals("Student B", profiles.cachedProfile()?.name)
        mode = 2
        assertNull(authRepository.login("teacher-c", "pass-c"))
        // Pending 2FA challenge must keep current account's offline cache intact until confirmed.
        assertEquals("Student B", profiles.cachedProfile()?.name)

        authRepository.confirm("teacher-c", "123456")
        assertTrue(
          "Previous cache must already be null when teacher-c is published",
          observedCacheOnPublish.any { (login, cachedName) ->
            login == "teacher-c" && cachedName == null
          },
        )
        assertTrue(
          "Old account B cache must never be visible alongside teacher-c",
          observedCacheOnPublish.none { (login, cachedName) ->
            login == "teacher-c" && cachedName != null
          },
        )
      } finally {
        collector.cancel()
      }
    }

  @Test
  fun logoutDuringInFlightTwoFactorConfirmPreventsStaleSessionPublication() = runBlocking {
    withTimeout(5_000L) {
      val confirmStarted = CompletableDeferred<Unit>()
      val releaseConfirm = CompletableDeferred<Unit>()
      val api = testApi { request ->
        when (request.url.encodedPath) {
          EiosApi.MOBILE_LOGIN_PATH -> request.reply(200, CODE_REQUIRED)

          "/api/auth-by-code" -> {
            confirmStarted.complete(Unit)
            releaseConfirm.await()
            request.reply(200, STUDENT_TOKENS)
          }

          EiosSessionManager.PROFILE -> request.reply(200, STUDENT_PROFILE)

          else -> error("Unexpected route: ${request.url.encodedPath}")
        }
      }
      val authRepository = AuthRepository(EiosSessionManager(api) {})
      assertNull(authRepository.login("student-2fa-logout", "secret-pass"))

      val confirmJob = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { authRepository.confirm("student-2fa-logout", "123456") }
      }
      confirmStarted.await()
      authRepository.logout()
      releaseConfirm.complete(Unit)

      assertTrue(confirmJob.await().isFailure)
      assertNull(authRepository.session)
      assertNull(authRepository.currentAccount())
      assertEquals(EiosAuthPhase.SIGNED_OUT, authRepository.authorization.value.phase)
    }
  }

  private fun createProfileRepository(
    api: EiosApi,
    authRepository: AuthRepository,
    authorizedClient: SessionAuthorizedClient,
  ): ProfileRepository {
    val requestGate = ScheduleRequestGate(authorizedClient, browser = api.browser)
    val directoryRepository = DirectoryRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      authorization = authRepository.authorization,
      directoryPause = api::paused,
      browser = api.browser,
    )
    val cacheStore = ScheduleCacheStore(authorizedClient)
    val calendarRepository = AcademicCalendarRepository(
      authorizedClient,
      requestGate,
      cacheStore,
    )
    val studyRepository = StudyRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      onSemesterChanged = calendarRepository::invalidateSemesterCalendar,
    )
    val profileRepository = ProfileRepository(
      authorizedClient = authorizedClient,
      studyRepository = studyRepository,
      authorization = authRepository.authorization,
      browser = api.browser,
      photoCodec = AndroidPhotoCodec,
    )
    authRepository.addSessionChangeListener(requestGate::onSessionChanged)
    authRepository.addSessionChangeListener(directoryRepository::onSessionChanged)
    authRepository.addSessionChangeListener(studyRepository::onSessionChanged)
    authRepository.addSessionChangeListener(profileRepository::onSessionChanged)
    authRepository.addSessionChangeListener(cacheStore::onSessionChanged)
    return profileRepository
  }

  private fun Session.copyWithRejected(): Session = Session(
    login = login,
    access = access,
    refresh = refresh,
    teacherName = teacherName,
    accountType = accountType,
    cookies = cookies,
    passwordRejected = true,
  )

  private companion object {
    val validPngHeader = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    const val EXPIRED_JWT = "e30.eyJleHAiOjF9.signature"
    const val CODE_REQUIRED = """{"twoFactorAuthEnabled":true}"""
    const val STUDENT_TOKENS =
      """{"accessToken":"student-access","refreshToken":"student-refresh"}"""
    const val TEACHER_TOKENS =
      """{"accessToken":"teacher-access","refreshToken":"teacher-refresh"}"""
    const val REFRESHED_TOKENS =
      """{"accessToken":"refreshed-access","refreshToken":"refreshed-refresh"}"""
    const val STUDENT_PROFILE = """{"userType":"обучающийся"}"""
    const val TEACHER_PROFILE =
      """{"userType":"сотрудник","lastName":"Иванов","firstName":"Иван","middleName":"Иванович"}"""
  }
}
