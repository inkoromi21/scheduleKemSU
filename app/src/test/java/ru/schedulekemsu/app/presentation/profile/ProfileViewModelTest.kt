package ru.schedulekemsu.app.presentation.profile

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import io.ktor.utils.io.ByteReadChannel
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.Lesson
import ru.schedulekemsu.app.LessonAudience
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.Response
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.ScheduleDay
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleSnapshot
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.data.profile.PhotoCodec
import ru.schedulekemsu.app.data.settings.SettingsStorage
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.presentation.schedule.own.OwnScheduleViewModel
import ru.schedulekemsu.app.presentation.session.AppSessionViewModel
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
  fun selectingSubgroupPropagatesToOwnScheduleViewModelWithoutViewModelCoupling() = runBlocking {
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val storage = InMemorySettingsStorage()
    val api = testApi(coordinator = testCoordinator(clock)) { request ->
      request.reply(404, "{}")
    }
    val container = createContainer(
      api = api,
      clock = clock,
      settingsStorage = storage,
      readStoredSession = { studentSession("student-subgroup") },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      val scheduleModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
        OwnScheduleViewModel::class.java,
      ]
      val profileModel = ViewModelProvider(store, container.profileViewModelFactory)[
        ProfileViewModel::class.java,
      ]

      withTimeout(5_000L) {
        shell.appState.first { app -> app.ready && app.hasSession }
      }
      val anchorMonday = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
      container.cacheStore.seedLocalCache(
        listOf(personalGroupWithSubgroups(anchorMonday)),
        LocalAcademicCalendar(null, emptyMap()),
      )
      scheduleModel.onScreenStarted()

      val readyProfile = profileModel.awaitState { state ->
        state.personalSchedules.any { table -> table.choice.id == GROUP_ID }
      }
      assertEquals(
        mapOf(101 to "1 подгруппа", 102 to "2 подгруппа"),
        readyProfile.personalSchedules.single().subgroupNamesById,
      )

      // Selecting subgroup 102 via ProfileViewModel updates BOTH ProfileUiState AND ScheduleDisplay!
      profileModel.selectSubgroup(GROUP_ID, 102)
      val savedProfile = profileModel.awaitState { state ->
        state.savedSubgroups[GROUP_ID] == 102 && state.subgroupWrites.isEmpty()
      }
      assertEquals("Выбор подгруппы сохранён.", savedProfile.subgroupMessage)

      val reflectedSchedule = withTimeout(5_000L) {
        scheduleModel.uiState.map { it.schedule }.first { state ->
          state.savedSubgroups[GROUP_ID] ==
            102
        }
      }
      assertEquals(102, reflectedSchedule.savedSubgroups[GROUP_ID])
      assertEquals(mapOf(GROUP_ID to 102), storage.byLogin["student-subgroup"])

      // Resetting back to all lessons (null) clears subgroup across both ViewModels.
      profileModel.selectSubgroup(GROUP_ID, null)
      val clearedSchedule = withTimeout(5_000L) {
        scheduleModel.uiState.map {
          it.schedule
        }.first { state -> GROUP_ID !in state.savedSubgroups }
      }
      assertNull(clearedSchedule.savedSubgroups[GROUP_ID])
      assertNull(profileModel.uiState.value.savedSubgroups[GROUP_ID])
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
      assertTrue(signedOut.savedSubgroups.isEmpty())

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
      assertTrue(accountB.savedSubgroups.isEmpty())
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

  private fun personalGroupWithSubgroups(anchorMonday: Int): TimeTable {
    val snapshot = ScheduleSnapshot(
      id = GROUP_ID,
      name = "ПИ-251",
      kind = ScheduleKind.GROUP,
      week = Week.ODD,
      body = JsonObject(emptyMap()),
      savedAt = "2026-12-01T10:00:00.000",
      personal = true,
      referenceDay = anchorMonday,
      referenceWeek = 1,
      firstDay = anchorMonday,
      lastDay = anchorMonday + 6,
      receivedAt = FIXED_NOW_MILLIS,
    )
    val lessons = listOf(
      Lesson(
        number = 1,
        time = "08:30–10:00",
        week = Week.BOTH,
        subject = "Информатика",
        audience = LessonAudience.Subgroups(mapOf(101 to "1 подгруппа", 102 to "2 подгруппа")),
      ),
    )
    return TimeTable(
      snapshot = snapshot,
      days = listOf(ScheduleDay(name = "Понедельник", lessons = lessons, number = 1)),
    )
  }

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

  private class InMemorySettingsStorage : SettingsStorage {
    val byLogin = ConcurrentHashMap<String, Map<Int, Int>>()

    override suspend fun selectedSubgroups(login: String): Map<Int, Int> = byLogin[login].orEmpty()

    override suspend fun setSelectedSubgroup(
      login: String,
      groupId: Int,
      subgroupId: Int?,
    ): Map<Int, Int> {
      val updated = byLogin[login].orEmpty().let { existing ->
        if (subgroupId == null) existing - groupId else existing + (groupId to subgroupId)
      }
      byLogin[login] = updated
      return updated
    }

    override suspend fun cacheUsage(login: String): CacheUsage = CacheUsage(0L, 0L, 0L, 0L)

    override suspend fun clearCachedData(login: String) = Unit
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
  }
}
