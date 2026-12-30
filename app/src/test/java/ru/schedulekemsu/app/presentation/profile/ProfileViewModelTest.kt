package ru.schedulekemsu.app.presentation.profile

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import io.ktor.utils.io.ByteReadChannel
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.DeadlineDispatcher
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.GroupListState
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.ProfileStudySummary
import ru.schedulekemsu.app.Response
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.data.profile.PhotoCodec
import ru.schedulekemsu.app.data.settings.SettingsStorage
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.reply

internal class ProfileViewModelTest : EiosApiTestSupport() {
  @Test
  fun loadsProfilePhotoAndOwnGroupsWhenProfileScreenBecomesVisible() = runBlocking {
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { request ->
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_IDENTITY_FULL)

        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS)

        ProfileRequest.USER_INFO.path -> request.reply(200, USER_INFO_WITH_PHOTO)

        "/photos/student.png" -> Response(
          code = 200,
          body = "",
          contentType = "image/png",
          channel = ByteReadChannel(VALID_PNG_BYTES),
        )

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-profile")
      val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]
      viewModel.onScreenStarted()
      viewModel.onProfileScreenVisible(true)

      val loaded = viewModel.awaitState { state ->
        !state.profileLoading &&
          state.profile?.name == "Петров Пётр Петрович" &&
          state.profile.photo != null
      }
      assertEquals(AccountType.STUDENT, loaded.accountType)
      assertEquals(Base64.getEncoder().encodeToString(VALID_PNG_BYTES), loaded.profile?.photo)
      assertNull(loaded.profileMessage)
      assertFalse(loaded.profileRetryable)
      assertEquals(1, container.studyRepository.currentOwnGroups().size)
      assertEquals("ПИ-251", container.studyRepository.currentOwnGroups().single().name)
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun handlesProfileFailureAndRecoversOnRetryProfile() = runBlocking {
    val failIdentity = AtomicBoolean(true)
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { request ->
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> {
          if (failIdentity.get()) {
            request.reply(500, """{"message":"server error"}""")
          } else {
            request.reply(200, STUDENT_IDENTITY_FULL)
          }
        }

        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS)

        ProfileRequest.USER_INFO.path -> request.reply(200, USER_INFO_WITHOUT_PHOTO)

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-retry")
      val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]
      viewModel.onProfileScreenVisible(true)

      val failed = viewModel.awaitState { state ->
        !state.profileLoading && state.profileMessage != null && state.profileRetryable
      }
      assertNull(failed.profile)
      assertTrue(failed.profileRetryable)

      failIdentity.set(false)
      clock.advanceBy(2.minutes)
      viewModel.retryProfile()

      val recovered = viewModel.awaitState { state ->
        !state.profileLoading &&
          state.profile?.name == "Петров Пётр Петрович" &&
          state.profileMessage == null
      }
      assertFalse(recovered.profileRetryable)
      assertNull(recovered.profileMessage)
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun cachedProfilePreservesForbiddenReasonAndDisablesRetry() = runBlocking {
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { request ->
      request.reply(403, """{"message":"access denied"}""")
    }
    val container = createContainer(api = api, clock = clock)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-profile-403")
      container.profileRepository.saveProfile(
        UserProfile(role = AccountType.STUDENT, name = "Кэшированный Студент"),
      )
      val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]
      viewModel.onProfileScreenVisible(true)
      val failed = viewModel.awaitState { state ->
        !state.profileLoading && state.profileMessage != null
      }
      assertEquals("Кэшированный Студент", failed.profile?.name)
      assertEquals("ЭИОС отказала в доступе.", failed.profileMessage)
      assertFalse(failed.profileRetryable)
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun preservesOfflineCachedProfileAndRefreshesAutomaticallyOnReconnect() = runBlocking {
    val profileCalls = AtomicInteger()
    val networkCalls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val networkStatus = MutableNetworkStatusProvider(ScheduleConnection(online = false))
    val api = testApi(coordinator = testCoordinator(clock)) { request ->
      networkCalls.incrementAndGet()
      if (request.url.encodedPath == EiosSessionManager.PROFILE) profileCalls.incrementAndGet()
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_IDENTITY_FULL)
        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS)
        ProfileRequest.USER_INFO.path -> request.reply(200, USER_INFO_WITHOUT_PHOTO)
        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock, networkStatus = networkStatus)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-offline")
      container.profileRepository.saveProfile(
        UserProfile(role = AccountType.STUDENT, name = "Кэшированный Студент"),
      )
      val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]
      viewModel.onProfileScreenVisible(true)

      val offline = viewModel.awaitState { state ->
        state.offline && state.profileMessage != null && !state.profileLoading
      }
      assertEquals("Кэшированный Студент", offline.profile?.name)
      assertFalse(offline.profileRetryable)
      assertEquals(0, networkCalls.get())

      networkStatus.setOnline(true)
      val refreshed = viewModel.awaitState { state ->
        !state.offline &&
          !state.profileLoading &&
          state.profile?.name == "Петров Пётр Петрович" &&
          state.profileMessage == null
      }
      assertTrue(networkCalls.get() > 0)
      assertEquals(1, profileCalls.get())
      assertEquals("Петров Пётр Петрович", refreshed.profile?.name)
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun deduplicatesConcurrentRefreshRequestsIntoSingleNetworkLoad() = runBlocking {
    val loadStarted = CompletableDeferred<Unit>()
    val releaseLoad = CompletableDeferred<Unit>()
    val identityCalls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { request ->
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> {
          identityCalls.incrementAndGet()
          loadStarted.complete(Unit)
          releaseLoad.await()
          request.reply(200, STUDENT_IDENTITY_FULL)
        }

        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS)

        ProfileRequest.USER_INFO.path -> request.reply(200, USER_INFO_WITHOUT_PHOTO)

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-dedupe")
      val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]

      viewModel.refreshProfile(immediate = true, userRequested = false)
      viewModel.refreshProfile(immediate = true, userRequested = false)
      viewModel.retryProfile()
      withTimeout(5_000L) { loadStarted.await() }
      assertEquals(1, identityCalls.get())

      releaseLoad.complete(Unit)
      val loaded = viewModel.awaitState { state ->
        !state.profileLoading && state.profile?.name == "Петров Пётр Петрович"
      }
      assertEquals(1, identityCalls.get())
      assertEquals("Петров Пётр Петрович", loaded.profile?.name)
    } finally {
      releaseLoad.complete(Unit)
      store.clear()
      container.close()
    }
  }

  @Test
  fun sameRoleSwitchAndReloginDiscardThePreviousProfile() = runBlocking {
    val api = testApi(coordinator = testCoordinator(FakeNetworkClock(FIXED_NOW_MILLIS))) {
      it.reply(404, "{}")
    }
    val container = createContainer(api)
    val store = ViewModelStore()
    try {
      val auth = container.authRepository
      auth.session = studentSession("a")
      val model = ViewModelProvider(
        store,
        container.profileViewModelFactory
      )[ProfileViewModel::class.java]
      for (login in listOf("b", "b")) {
        val previous = auth.currentAccount()
        container.profileRepository.saveProfile(UserProfile(AccountType.STUDENT, "Старый профиль"))
        model.awaitState { it.account == previous && it.profile != null }
        auth.session = studentSession(login)
        val next = auth.currentAccount()
        assertTrue(previous?.sessionGeneration != next?.sessionGeneration)
        val changed = model.awaitState { it.account == next }
        assertNull(changed.profile)
        assertTrue(changed.profileStudies.isNullOrEmpty())
      }
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun logoutAndAccountSwitchCancelInFlightLoadAndIsolateAccounts() = runBlocking {
    val loadStarted = CompletableDeferred<Unit>()
    val releaseLoad = CompletableDeferred<Unit>()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val storage = InMemorySettingsStorage()
    val api = testApi(coordinator = testCoordinator(clock)) { request ->
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> {
          loadStarted.complete(Unit)
          releaseLoad.await()
          request.reply(200, STUDENT_IDENTITY_FULL)
        }

        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS)

        ProfileRequest.USER_INFO.path -> request.reply(200, USER_INFO_WITHOUT_PHOTO)

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock, settingsStorage = storage)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("account-a")
      container.settingsRepository.saveSelectedSubgroup(GROUP_ID, 101)
      val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]
      viewModel.onProfileScreenVisible(true)
      withTimeout(5_000L) { loadStarted.await() }

      // Logout while account A's profile load is in flight -> cancels and wipes state.
      container.authRepository.logout()
      releaseLoad.complete(Unit)
      val signedOut = viewModel.awaitState { state -> !state.hasSession && !state.profileLoading }
      assertNull(signedOut.profile)
      assertNull(signedOut.profileStudies)
      assertTrue(container.settingsRepository.selectedSubgroups.value.isEmpty())

      // Switching to account B must never leak account A's profile or subgroups.
      container.authRepository.session = Session(
        login = "teacher-b",
        access = "access-b",
        refresh = "refresh-b",
        teacherName = "Сидоров Сергей Сергеевич",
        accountType = AccountType.TEACHER,
      )
      val accountB = viewModel.awaitState { state ->
        state.hasSession && state.accountType == AccountType.TEACHER
      }
      assertTrue(container.settingsRepository.selectedSubgroups.value.isEmpty())
      assertNull(accountB.profileStudies)
    } finally {
      releaseLoad.complete(Unit)
      store.clear()
      container.close()
    }
  }

  @Test
  fun viewModelStoreClearCancelsOperationsAndPreservesSessionAcrossRecreation() = runBlocking {
    val loadStarted = CompletableDeferred<Unit>()
    val releaseLoad = CompletableDeferred<Unit>()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { request ->
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> {
          loadStarted.complete(Unit)
          releaseLoad.await()
          request.reply(200, STUDENT_IDENTITY_FULL)
        }

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock)
    val firstStore = ViewModelStore()
    val secondStore = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-recreate")
      container.profileRepository.saveProfile(
        UserProfile(role = AccountType.STUDENT, name = "Сохранённый Профиль"),
      )
      val firstModel = ViewModelProvider(firstStore, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]
      firstModel.retryProfile()
      withTimeout(5_000L) { loadStarted.await() }

      // Clearing ViewModelStore cancels active work without losing session or cached profile.
      firstStore.clear()
      releaseLoad.complete(Unit)
      assertEquals("student-recreate", container.authRepository.currentAccount()?.login)

      val recreated = ViewModelProvider(secondStore, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]
      val restored = recreated.awaitState { state ->
        state.hasSession && state.profile?.name == "Сохранённый Профиль"
      }
      assertEquals("Сохранённый Профиль", restored.profile?.name)
      assertFalse(restored.profileLoading)
    } finally {
      releaseLoad.complete(Unit)
      firstStore.clear()
      secondStore.clear()
      container.close()
    }
  }

  @Test
  fun concurrentBackgroundAndImmediateProfileRefreshNeverLosesImmediateApplication() = runBlocking {
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    repeat(8) { round ->
      val identityEntered = CompletableDeferred<Unit>()
      val identityRelease = CompletableDeferred<Unit>()
      val userInfoEntered = CompletableDeferred<Unit>()
      val userInfoRelease = CompletableDeferred<Unit>()
      val api = testApi(coordinator = testCoordinator(clock)) { request ->
        when (request.url.encodedPath) {
          EiosSessionManager.PROFILE -> {
            identityEntered.complete(Unit)
            identityRelease.await()
            request.reply(200, STUDENT_IDENTITY_FULL)
          }

          "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS)

          ProfileRequest.USER_INFO.path -> {
            userInfoEntered.complete(Unit)
            userInfoRelease.await()
            request.reply(200, USER_INFO_WITHOUT_PHOTO)
          }

          else -> request.reply(404, "{}")
        }
      }
      val container = createContainer(api = api, clock = clock)
      val store = ViewModelStore()
      try {
        container.authRepository.session = studentSession("student-race-$round")
        container.profileRepository.saveProfile(
          UserProfile(role = AccountType.STUDENT, name = "Кэшированный Профиль"),
        )
        val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
          ProfileViewModel::class.java,
        ]
        viewModel.onScreenStarted()
        viewModel.awaitState { state -> state.profile?.name == "Кэшированный Профиль" }

        // Synchronize background (immediate=false) and foreground (immediate=true) starts.
        val barrier = CyclicBarrier(2)
        coroutineScope {
          val background = async(Dispatchers.Default) {
            barrier.await()
            viewModel.refreshProfile(immediate = false, userRequested = false)
          }
          val foreground = async(Dispatchers.Default) {
            barrier.await()
            viewModel.refreshProfile(immediate = true, userRequested = true)
          }
          awaitAll(background, foreground)
        }

        withTimeout(5_000L) { identityEntered.await() }
        identityRelease.complete(Unit)
        withTimeout(5_000L) { userInfoEntered.await() }

        // Because immediate=true was requested, identity part MUST apply before userInfo completes.
        val progressive = viewModel.awaitState { state ->
          state.profileLoading && state.profile?.name == "Петров Пётр Петрович"
        }
        assertEquals("Петров Пётр Петрович", progressive.profile?.name)
        assertTrue(progressive.profileLoading)

        userInfoRelease.complete(Unit)
        viewModel.awaitState { state -> !state.profileLoading }
      } finally {
        identityRelease.complete(Unit)
        userInfoRelease.complete(Unit)
        store.clear()
        container.close()
      }
    }
  }

  @Test
  fun unknownRoleCompletesWithoutErrorAndNullToStudentRefinementPreservesInFlightLoad() =
    runBlocking {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val api = testApi(browser = true, coordinator = testCoordinator(clock)) { request ->
        when (request.url.encodedPath) {
          EiosApi.WEB_PROFILE -> {
            started.complete(Unit)
            release.await()
            request.reply(200, BROWSER_PARTIAL_PROFILE_NO_GROUP)
          }

          "/api/security/users/photo" ->
            request.reply(200, """{"success":true,"photoPath":null}""")

          else -> request.reply(404, "{}")
        }
      }
      val container = createContainer(api = api, clock = clock)
      val store = ViewModelStore()
      try {
        val unresolved = Session(
          login = "former-student-vm",
          access = "access-former",
          refresh = "refresh-former",
          teacherName = null,
          accountType = null,
          cookies = browserCookies("access-former", "refresh-former"),
          userId = 88_001L,
        )
        container.authRepository.session = unresolved
        container.profileRepository.saveProfile(
          UserProfile(role = null, name = "Стартовый Кэш", userId = 88_001L),
        )
        val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
          ProfileViewModel::class.java,
        ]
        viewModel.onProfileScreenVisible(true)
        withTimeout(5_000L) { started.await() }

        // Refining null -> STUDENT must keep the cached profile and let the in-flight load finish.
        val unresolvedAccount = checkNotNull(container.authRepository.currentAccount())
        container.authorizedClient.recognizeStudentIfUnresolved(unresolvedAccount)
        val refined = viewModel.awaitState { state ->
          state.accountType == AccountType.STUDENT && state.profile != null
        }
        assertEquals("Стартовый Кэш", refined.profile?.name)

        release.complete(Unit)
        val loaded = viewModel.awaitState { state ->
          !state.profileLoading && state.profile?.name == "Соколов Алексей Петрович"
        }
        assertNull(loaded.profileMessage)
        assertFalse(loaded.profileRetryable)
        assertEquals("09.03.03", loaded.profile?.study?.specialtyCode)
        assertNull(loaded.profile?.study?.groupName)
      } finally {
        release.complete(Unit)
        store.clear()
        container.close()
      }
    }

  @Test
  fun offlineRestorePreservesUnknownRoleProfileWithoutInfiniteLoading() = runBlocking {
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val networkStatus = MutableNetworkStatusProvider(ScheduleConnection(online = false))
    val api = testApi(browser = true, coordinator = testCoordinator(clock)) {
      error("No network expected offline")
    }
    val container = createContainer(api = api, clock = clock, networkStatus = networkStatus)
    val store = ViewModelStore()
    try {
      container.authRepository.session = Session(
        login = "offline-unknown-role",
        access = "access-off",
        refresh = "refresh-off",
        teacherName = null,
        accountType = null,
        userId = 88_002L,
      )
      container.profileRepository.saveProfile(
        UserProfile(
          role = null,
          name = "Офлайн Бывший Студент",
          userId = 88_002L,
          study = ProfileStudySummary(
            groupName = null,
            groupListState = GroupListState.ABSENT,
            specialtyCode = "09.03.03",
          ),
        ),
      )
      val viewModel = ViewModelProvider(store, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]
      viewModel.onProfileScreenVisible(true)

      val offline = viewModel.awaitState { state ->
        state.offline && !state.profileLoading && state.profile != null
      }
      assertNull(offline.accountType)
      assertEquals("Офлайн Бывший Студент", offline.profile?.name)
      assertEquals("09.03.03", offline.profile?.study?.specialtyCode)
      assertFalse(offline.profileRetryable)
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun profileRefreshRespectsInteractiveDeadlineAndReleasesLoadingState() = runBlocking {
    val timer = DeadlineDispatcher(coroutineContext)
    val vmScope = CoroutineScope(SupervisorJob() + timer)
    val entered = CompletableDeferred<Unit>()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi(coordinator = testCoordinator(clock)) { request ->
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_IDENTITY_FULL)

        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS)

        ProfileRequest.USER_INFO.path -> {
          entered.complete(Unit)
          awaitCancellation()
        }

        else -> request.reply(200, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock)
    try {
      container.authRepository.session = studentSession("student-profile-timeout")
      container.profileRepository.saveProfile(
        UserProfile(role = AccountType.STUDENT, name = "Кэшированный Студент"),
      )
      val viewModel = ProfileViewModel(
        studyRepository = container.studyRepository,
        profileRepository = container.profileRepository,
        authRepository = container.authRepository,
        network = container.network,
        networkStatus = container.networkStatus,
        coroutineScope = vmScope,
      )
      viewModel.onProfileScreenVisible(true)
      withTimeout(5_000L) { entered.await() }
      assertTrue(viewModel.uiState.value.profileLoading)

      timer.advanceBy(60_000L)
      val timedOut = viewModel.awaitState { state ->
        !state.profileLoading && state.profileMessage != null
      }
      assertEquals("Петров Пётр Петрович", timedOut.profile?.name)
      assertTrue(timedOut.pendingProfileParts.isEmpty())
      assertTrue(timedOut.profileRetryable)
      assertEquals("Не удалось обновить данные. Попробуйте позже.", timedOut.profileMessage)
    } finally {
      vmScope.cancel()
      container.close()
    }
  }

  @Test
  fun backgroundReconnectWaitsForForegroundBeforeRefreshingProfile() = runBlocking {
    val profileCalls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val networkStatus = MutableNetworkStatusProvider(ScheduleConnection(online = false))
    val api = testApi(coordinator = testCoordinator(clock)) { request ->
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> {
          profileCalls.incrementAndGet()
          request.reply(200, STUDENT_IDENTITY_FULL)
        }

        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS)

        ProfileRequest.USER_INFO.path -> request.reply(200, USER_INFO_WITHOUT_PHOTO)

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock, networkStatus = networkStatus)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-profile-bg")
      container.profileRepository.saveProfile(
        UserProfile(role = AccountType.STUDENT, name = "Кэшированный Студент"),
      )
      val vmScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
      val viewModel = ProfileViewModel(
        studyRepository = container.studyRepository,
        profileRepository = container.profileRepository,
        authRepository = container.authRepository,
        network = container.network,
        networkStatus = container.networkStatus,
        coroutineScope = vmScope,
      )
      try {
        viewModel.onScreenStarted()
        viewModel.onProfileScreenVisible(true)
        viewModel.awaitState { state -> state.offline && !state.profileLoading }
        assertEquals(0, profileCalls.get())

        // Reconnecting while backgrounded must not trigger network requests until foreground.
        viewModel.onScreenStopped()
        networkStatus.setOnline(true)
        viewModel.awaitState { state -> !state.offline }
        assertEquals(0, profileCalls.get())
        assertFalse(viewModel.uiState.value.profileLoading)

        viewModel.onScreenStarted()
        val refreshed = viewModel.awaitState { state ->
          !state.profileLoading && state.profile?.name == "Петров Пётр Петрович"
        }
        assertEquals(1, profileCalls.get())
        assertNull(refreshed.profileMessage)
      } finally {
        vmScope.cancel()
      }
    } finally {
      store.clear()
      container.close()
    }
  }

  private suspend fun ProfileViewModel.awaitState(
    predicate: (ProfileUiState) -> Boolean,
  ): ProfileUiState = withTimeout(5_000L) {
    uiState.first(predicate)
  }

  private fun testCoordinator(clock: FakeNetworkClock): NetworkCoordinator =
    NetworkCoordinator(NetworkPolicy(), clock, jitter = { 0 })

  private fun studentSession(login: String): Session = Session(
    login = login,
    access = "access-$login",
    refresh = "refresh-$login",
    teacherName = null,
    accountType = AccountType.STUDENT,
  )

  private fun browserCookies(access: String, refresh: String): List<String> = listOf(
    "accessToken=$access; Path=/; Secure; HttpOnly",
    "refreshToken=$refresh; Path=/; Secure; HttpOnly",
  )

  private fun createContainer(
    api: EiosApi,
    clock: FakeNetworkClock = FakeNetworkClock(FIXED_NOW_MILLIS),
    networkStatus: NetworkStatusProvider = StaticNetworkStatusProvider(
      ScheduleConnection(online = true),
    ),
    settingsStorage: SettingsStorage? = null,
    readStoredSession: suspend () -> Session? = { null },
  ): AppContainer {
    val policy = NetworkPolicy()
    val network = NetworkCoordinator(policy = policy, clock = clock, jitter = { 0 })
    return AppContainer(
      policy = policy,
      clock = clock,
      network = network,
      networkStatus = networkStatus,
      api = api,
      localData = null,
      settingsStorage = settingsStorage,
      photoCodec = ValidPngPhotoCodec,
      readStoredSession = readStoredSession,
      containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
      viewModelScopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Default) },
    )
  }

  private class MutableNetworkStatusProvider(initial: ScheduleConnection) : NetworkStatusProvider {
    private val state = MutableStateFlow(initial)
    override val connections = state
    override fun current(): ScheduleConnection = state.value

    fun setOnline(online: Boolean) {
      state.value = ScheduleConnection(online = online)
    }
  }

  private object ValidPngPhotoCodec : PhotoCodec {
    override suspend fun validateAndEncode(bytes: ByteArray): String {
      if (bytes.size < VALID_PNG_BYTES.size ||
        !bytes.copyOf(VALID_PNG_BYTES.size).contentEquals(VALID_PNG_BYTES)
      ) {
        throw IOException("Invalid PNG header")
      }
      return Base64.getEncoder().encodeToString(bytes)
    }
  }

  private companion object {
    const val GROUP_ID = 42
    const val FIXED_NOW_MILLIS = 1_796_363_400_000L
    val VALID_PNG_BYTES = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    const val STUDENT_IDENTITY_FULL =
      """{"userType":"обучающийся","lastName":"Петров",""" +
        """"firstName":"Пётр","middleName":"Петрович"}"""
    const val OWN_GROUPS =
      """{"success":true,"currentGroupList":[{"groupId":42,"groupName":"ПИ-251",""" +
        """"facultyId":5,"facultyName":"ИЦ","studyYear":2,"semesterId":101}]}"""
    const val USER_INFO_WITH_PHOTO = """{"userInfo":{"PHOTO_URL":"/photos/student.png"}}"""
    const val USER_INFO_WITHOUT_PHOTO = """{"userInfo":{"PHOTO_URL":null}}"""
    const val BROWSER_PARTIAL_PROFILE_NO_GROUP =
      """{"success":true,"userInfo":{"LAST_NAME":"Соколов","FIRST_NAME":"Алексей",""" +
        """"MIDDLE_NAME":"Петрович","SPEC_CODE":"09.03.03",""" +
        """"GROUP_NAME":null,"GROUP_NAME_LIST":null}}"""
  }
}
