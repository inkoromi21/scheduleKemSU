package ru.schedulekemsu.app.data.settings

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.auth.SessionChangeEvent
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.AppThemeMode
import ru.schedulekemsu.app.reply

internal class SettingsRepositoryTest : EiosApiTestSupport() {
  @Test
  fun readsAndUpdatesThemeAndPreservesItAcrossLogoutAndRecreation() = runBlocking {
    val appearanceStore = InMemoryAppearanceStore()
    val api = testApi { error("No network expected") }
    val bundle = createBundle(api, appearanceStore = appearanceStore)

    assertEquals(AppThemeMode.SYSTEM, bundle.settingsRepository.theme.value)
    assertEquals(AppThemeMode.SYSTEM, appearanceStore.theme.value)

    bundle.settingsRepository.setTheme(AppThemeMode.DARK)
    assertEquals(AppThemeMode.DARK, bundle.settingsRepository.theme.value)
    assertEquals(AppThemeMode.DARK, appearanceStore.theme.value)

    bundle.authRepository.logout()
    assertEquals(AppThemeMode.DARK, bundle.settingsRepository.theme.value)

    // Recreating SettingsRepository over the same AppearanceStore preserves chosen theme.
    val recreated = createBundle(api, appearanceStore = appearanceStore)
    assertEquals(AppThemeMode.DARK, recreated.settingsRepository.theme.value)

    recreated.settingsRepository.setTheme(AppThemeMode.LIGHT)
    assertEquals(AppThemeMode.LIGHT, recreated.settingsRepository.theme.value)
  }

  @Test
  fun savesReadsAndClearsSubgroupsOnLogoutWithAccountIsolationAndRelogin() = runBlocking {
    val api = testApi { error("No network expected") }
    val storage = FakeSettingsStorage()
    val bundle = createBundle(api, storage = storage)

    assertEquals(emptyMap<Int, Int>(), bundle.settingsRepository.selectedSubgroups())

    val savedA = bundle.settingsRepository.saveSelectedSubgroup(groupId = 11, subgroupId = 101)
    assertEquals(mapOf(11 to 101), savedA)
    assertEquals(mapOf(11 to 101), bundle.settingsRepository.selectedSubgroups())

    // Logout removes persisted subgroup choices including account key (SEC-03).
    bundle.authRepository.logout()
    assertTrue(storage.subgroupsByLogin.isEmpty())
    assertEquals(emptyMap<Int, Int>(), bundle.settingsRepository.selectedSubgroups())

    // Second account starts clean and stores its own isolated subgroup choice.
    bundle.authRepository.session =
      Session("student-2", "access-2", null, null, accountType = AccountType.STUDENT)
    assertEquals(emptyMap<Int, Int>(), bundle.settingsRepository.selectedSubgroups())
    bundle.settingsRepository.saveSelectedSubgroup(groupId = 11, subgroupId = 202)
    assertEquals(mapOf(11 to 202), bundle.settingsRepository.selectedSubgroups())

    // Logout and re-login under original login must NOT resurrect deleted subgroups.
    bundle.authRepository.logout()
    assertTrue(storage.subgroupsByLogin.isEmpty())

    bundle.authRepository.session =
      Session("student-1", "access-relogin", null, null, accountType = AccountType.STUDENT)
    assertEquals(emptyMap<Int, Int>(), bundle.settingsRepository.selectedSubgroups())

    // Saving and explicitly clearing subgroup updates map cleanly.
    bundle.settingsRepository.saveSelectedSubgroup(groupId = 11, subgroupId = 303)
    assertEquals(mapOf(11 to 303), bundle.settingsRepository.selectedSubgroups())
    val cleared = bundle.settingsRepository.saveSelectedSubgroup(groupId = 11, subgroupId = null)
    assertEquals(emptyMap<Int, Int>(), cleared)
  }

  @Test
  fun clearCachedDataPreservesSessionThemeSubgroupsAndFavoritesWhileInvalidatingCaches() =
    runBlocking {
      val api = testApi { request ->
        when (request.url.encodedPath) {
          "/api/schedule/integration/teacherList" -> request.reply(
            200,
            """{"teacherList":[{"prepId":7,"fio":"Иванов И. И."}]}""",
          )

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val storage = FakeSettingsStorage(legacyFavoritesPresent = true)
      val bundle = createBundle(api, storage = storage)

      bundle.settingsRepository.setTheme(AppThemeMode.DARK)
      bundle.settingsRepository.saveSelectedSubgroup(groupId = 42, subgroupId = 101)
      bundle.profileRepository.saveProfile(UserProfile(AccountType.STUDENT, "Студент"))
      assertTrue(bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS))

      val usage = bundle.settingsRepository.cacheUsage("student-1")
      assertNotNull(usage)
      assertEquals(128L, usage?.personal)

      // Wrong login returns null usage and rejects clearCachedData.
      assertNull(bundle.settingsRepository.cacheUsage("other-student"))
      assertTrue(
        runCatching {
          bundle.settingsRepository.clearCachedData("other-student")
        }.exceptionOrNull() is EiosSessionUnavailable,
      )

      bundle.settingsRepository.clearCachedData("student-1")

      // Session, theme, subgroups, and favorites survive regular cache clear.
      assertEquals("student-1", bundle.authRepository.account.value?.login)
      assertEquals(AppThemeMode.DARK, bundle.settingsRepository.theme.value)
      assertEquals(mapOf(42 to 101), bundle.settingsRepository.selectedSubgroups())
      assertTrue(storage.legacyFavoritesPresent)

      // In-memory repository caches are cleared and disk cache clear was invoked.
      assertEquals(1, storage.cacheClearCount.get())
      assertNull(bundle.profileRepository.cachedProfile())
      assertTrue(bundle.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER).isEmpty())
    }

  @Test
  fun clearCachedDataInvalidatesInFlightProfileAndDirectoryOperationsBeforeCommit() = runBlocking {
    val ownGroupsEntered = CompletableDeferred<Unit>()
    val ownGroupsRelease = CompletableDeferred<Unit>()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> {
          ownGroupsEntered.complete(Unit)
          ownGroupsRelease.await()
          request.reply(
            200,
            """{"success":true,"currentGroupList":[{"groupId":42,"groupName":"ПИ-251",""" +
              """"facultyId":5,"facultyName":"ИЦ","studyYear":2,"semesterId":101}]}""",
          )
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val storage = FakeSettingsStorage()
    val bundle = createBundle(api, storage = storage)

    val staleError = coroutineScope {
      val loadJob = async {
        runCatching { bundle.studyRepository.loadOwnGroups() }.exceptionOrNull()
      }
      ownGroupsEntered.await()
      bundle.settingsRepository.clearCachedData("student-1")
      ownGroupsRelease.complete(Unit)
      loadJob.await()
    }

    assertTrue(
      "Expected CancellationException or EiosSessionUnavailable, got $staleError",
      staleError is CancellationException || staleError is EiosSessionUnavailable,
    )
    assertTrue(bundle.studyRepository.currentOwnGroups().isEmpty())
  }

  @Test
  fun rejectsStaleSubgroupWriteWhenAccountChangesOrLogsOutMidOperation() = runBlocking {
    val writeEntered = CompletableDeferred<Unit>()
    val writeRelease = CompletableDeferred<Unit>()
    val api = testApi { error("No network expected") }
    val storage = FakeSettingsStorage(
      onSubgroupWrite = {
        writeEntered.complete(Unit)
        writeRelease.await()
      },
    )
    val bundle = createBundle(api, storage = storage)

    val failure = coroutineScope {
      val staleWrite = async {
        runCatching {
          bundle.settingsRepository.saveSelectedSubgroup(groupId = 11, subgroupId = 101)
        }.exceptionOrNull()
      }
      writeEntered.await()
      bundle.authRepository.session =
        Session("student-2", "access-2", null, null, accountType = AccountType.STUDENT)
      writeRelease.complete(Unit)
      staleWrite.await()
    }
    assertTrue(failure is EiosSessionUnavailable)

    // New session can still write its own subgroup choice without interference.
    val cleanStorage = FakeSettingsStorage()
    val freshBundle = createBundle(api, storage = cleanStorage)
    freshBundle.authRepository.session =
      Session("student-2", "access-2", null, null, accountType = AccountType.STUDENT)
    assertEquals(
      mapOf(11 to 505),
      freshBundle.settingsRepository.saveSelectedSubgroup(groupId = 11, subgroupId = 505),
    )
  }

  @Test
  fun clearWaitsForSubgroupWriteAndRejectsQueuedWriteAfterRelogin() = runBlocking {
    val release = CompletableDeferred<Unit>()
    val storage = FakeSettingsStorage(onSubgroupWrite = { release.await() })
    val bundle = createBundle(testApi { error("No network expected") }, storage = storage)
    val settings = bundle.settingsRepository
    withTimeout(5_000L) {
      val write = async(start = CoroutineStart.UNDISPATCHED) {
        settings.saveSelectedSubgroup(11, 101)
      }
      val clear = async(start = CoroutineStart.UNDISPATCHED) {
        settings.clearCachedData("student-1")
      }
      assertFalse(clear.isCompleted)
      assertEquals(0, storage.cacheClearCount.get())
      release.complete(Unit)
      assertEquals(mapOf(11 to 101), write.await())
      clear.await()
      assertEquals(1, storage.cacheClearCount.get())
      assertEquals(mapOf(11 to 101), settings.selectedSubgroups())

      val queued = bundle.cacheStore.withStorageLock {
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
          runCatching { settings.saveSelectedSubgroup(11, 202) }.exceptionOrNull()
        }
        assertFalse(pending.isCompleted)
        bundle.authRepository.session =
          Session("student-1", "another", null, null, accountType = AccountType.STUDENT)
        pending
      }
      assertTrue(queued.await() is EiosSessionUnavailable)
      assertEquals(mapOf(11 to 101), storage.subgroupsByLogin["student-1"])
    }
  }

  @Test
  fun concurrentSubgroupReadAndWriteNeverLoseNewerSelection() = runBlocking {
    val api = testApi { error("No network expected") }

    // Direction 1: read enters storage before write; write must wait and remain final.
    val readEntered = CompletableDeferred<Unit>()
    val readRelease = CompletableDeferred<Unit>()
    val readFirstStorage = FakeSettingsStorage(
      onSubgroupRead = {
        readEntered.complete(Unit)
        readRelease.await()
      },
    ).apply {
      subgroupsByLogin["student-1"] = mapOf(11 to 101)
    }
    val readFirstBundle = createBundle(api, storage = readFirstStorage)
    withTimeout(5_000L) {
      val readJob = async(Dispatchers.Default) {
        readFirstBundle.settingsRepository.selectedSubgroups()
      }
      readEntered.await()
      val writeJob = async(start = CoroutineStart.UNDISPATCHED) {
        readFirstBundle.settingsRepository.saveSelectedSubgroup(groupId = 11, subgroupId = 202)
      }
      assertFalse(writeJob.isCompleted)
      readRelease.complete(Unit)
      assertEquals(mapOf(11 to 101), readJob.await())
      assertEquals(mapOf(11 to 202), writeJob.await())
      assertEquals(mapOf(11 to 202), readFirstBundle.settingsRepository.selectedSubgroups.value)
      assertEquals(mapOf(11 to 202), readFirstStorage.subgroupsByLogin["student-1"])
    }

    // Direction 2: write enters storage before read; read must wait and observe newer choice.
    val writeEntered = CompletableDeferred<Unit>()
    val writeRelease = CompletableDeferred<Unit>()
    val writeFirstStorage = FakeSettingsStorage(
      onSubgroupWrite = {
        writeEntered.complete(Unit)
        writeRelease.await()
      },
    ).apply {
      subgroupsByLogin["student-1"] = mapOf(11 to 101)
    }
    val writeFirstBundle = createBundle(api, storage = writeFirstStorage)
    withTimeout(5_000L) {
      val writeJob = async(Dispatchers.Default) {
        writeFirstBundle.settingsRepository.saveSelectedSubgroup(groupId = 11, subgroupId = 303)
      }
      writeEntered.await()
      val readJob = async(start = CoroutineStart.UNDISPATCHED) {
        writeFirstBundle.settingsRepository.selectedSubgroups()
      }
      assertFalse(readJob.isCompleted)
      writeRelease.complete(Unit)
      assertEquals(mapOf(11 to 303), writeJob.await())
      assertEquals(mapOf(11 to 303), readJob.await())
      assertEquals(mapOf(11 to 303), writeFirstBundle.settingsRepository.selectedSubgroups.value)
    }
  }

  @Test
  fun sessionChangeBetweenStorageAndPublishNeverLeaksPreviousAccountSubgroups() = runBlocking {
    val api = testApi { error("No network expected") }

    // Scenario 1: onSessionChanged fires before sessionManager updates (AuthRepository.session order).
    val readEntered = CompletableDeferred<Unit>()
    val readRelease = CompletableDeferred<Unit>()
    val signalStorage = FakeSettingsStorage(
      onSubgroupRead = {
        readEntered.complete(Unit)
        readRelease.await()
      },
    ).apply {
      subgroupsByLogin["student-1"] = mapOf(11 to 101)
    }
    val signalBundle = createBundle(api, storage = signalStorage)
    withTimeout(5_000L) {
      val readJob = async(Dispatchers.Default) {
        signalBundle.settingsRepository.selectedSubgroups()
      }
      readEntered.await()
      signalBundle.settingsRepository.onSessionChanged(SessionChangeEvent.SESSION_REPLACED)
      readRelease.complete(Unit)
      assertEquals(emptyMap<Int, Int>(), readJob.await())
      assertEquals(emptyMap<Int, Int>(), signalBundle.settingsRepository.selectedSubgroups.value)
    }

    // Scenario 2: A -> B switch mid-read must not publish A's subgroups.
    val switchEntered = CompletableDeferred<Unit>()
    val switchRelease = CompletableDeferred<Unit>()
    val switchStorage = FakeSettingsStorage(
      onSubgroupRead = {
        switchEntered.complete(Unit)
        switchRelease.await()
      },
    ).apply {
      subgroupsByLogin["student-1"] = mapOf(11 to 101)
    }
    val switchBundle = createBundle(api, storage = switchStorage)
    withTimeout(5_000L) {
      val readJob = async(Dispatchers.Default) {
        switchBundle.settingsRepository.selectedSubgroups()
      }
      switchEntered.await()
      switchBundle.authRepository.session =
        Session("student-2", "access-2", null, null, accountType = AccountType.STUDENT)
      switchRelease.complete(Unit)
      assertEquals(emptyMap<Int, Int>(), readJob.await())
      assertEquals(emptyMap<Int, Int>(), switchBundle.settingsRepository.selectedSubgroups.value)
    }

    // Scenario 3: A -> A same-login relogin mid-write rejects stale publication.
    val reloginEntered = CompletableDeferred<Unit>()
    val reloginRelease = CompletableDeferred<Unit>()
    val reloginStorage = FakeSettingsStorage(
      onSubgroupWrite = {
        reloginEntered.complete(Unit)
        reloginRelease.await()
      },
    )
    val reloginBundle = createBundle(api, storage = reloginStorage)
    withTimeout(5_000L) {
      val writeJob = async(Dispatchers.Default) {
        runCatching {
          reloginBundle.settingsRepository.saveSelectedSubgroup(groupId = 11, subgroupId = 404)
        }.exceptionOrNull()
      }
      reloginEntered.await()
      reloginBundle.authRepository.session =
        Session("student-1", "access-relogin", null, null, accountType = AccountType.STUDENT)
      reloginRelease.complete(Unit)
      assertTrue(writeJob.await() is EiosSessionUnavailable)
      assertEquals(emptyMap<Int, Int>(), reloginBundle.settingsRepository.selectedSubgroups.value)
    }

    // Scenario 4: logout mid-read clears and prevents stale publication.
    val logoutEntered = CompletableDeferred<Unit>()
    val logoutRelease = CompletableDeferred<Unit>()
    val logoutStorage = FakeSettingsStorage(
      onSubgroupRead = {
        logoutEntered.complete(Unit)
        logoutRelease.await()
      },
    ).apply {
      subgroupsByLogin["student-1"] = mapOf(11 to 101)
    }
    val logoutBundle = createBundle(api, storage = logoutStorage)
    withTimeout(5_000L) {
      val readJob = async(Dispatchers.Default) {
        logoutBundle.settingsRepository.selectedSubgroups()
      }
      logoutEntered.await()
      logoutBundle.authRepository.logout()
      logoutRelease.complete(Unit)
      assertEquals(emptyMap<Int, Int>(), readJob.await())
      assertEquals(emptyMap<Int, Int>(), logoutBundle.settingsRepository.selectedSubgroups.value)
    }
  }

  private class FakeSettingsStorage(
    var legacyFavoritesPresent: Boolean = false,
    private val onSubgroupRead: suspend () -> Unit = {},
    private val onSubgroupWrite: suspend () -> Unit = {},
  ) : SettingsStorage {
    val subgroupsByLogin = ConcurrentHashMap<String, Map<Int, Int>>()
    val cacheClearCount = AtomicInteger()

    fun clearOnLogout() {
      subgroupsByLogin.clear()
      legacyFavoritesPresent = false
    }

    override suspend fun selectedSubgroups(login: String): Map<Int, Int> {
      onSubgroupRead()
      return subgroupsByLogin[login].orEmpty()
    }

    override suspend fun setSelectedSubgroup(
      login: String,
      groupId: Int,
      subgroupId: Int?,
    ): Map<Int, Int> {
      onSubgroupWrite()
      val current = subgroupsByLogin[login].orEmpty()
      val updated = if (subgroupId == null) {
        current - groupId
      } else {
        current + (groupId to subgroupId)
      }
      subgroupsByLogin[login] = updated
      return updated
    }

    override suspend fun cacheUsage(login: String): CacheUsage =
      CacheUsage(shared = 256L, personal = 128L, photos = 32L, temporary = 16L)

    override suspend fun clearCachedData(login: String) {
      cacheClearCount.incrementAndGet()
    }
  }

  private data class TestBundle(
    val authRepository: AuthRepository,
    val directoryRepository: DirectoryRepository,
    val studyRepository: StudyRepository,
    val profileRepository: ProfileRepository,
    val cacheStore: ScheduleCacheStore,
    val settingsRepository: SettingsRepository,
  )

  private fun createBundle(
    api: EiosApi,
    appearanceStore: AppearanceStore = InMemoryAppearanceStore(),
    storage: FakeSettingsStorage = FakeSettingsStorage(),
  ): TestBundle {
    val clock = FakeNetworkClock(1_000_000L)
    val sessions = EiosSessionManager(api) {}
    val authRepository = AuthRepository(
      sessionManager = sessions,
      clearAccountStorage = { storage.clearOnLogout() },
    )
    val authorizedClient = SessionAuthorizedClient(sessions)
    val requestGate = ScheduleRequestGate(authorizedClient = authorizedClient, clock = clock)
    val directoryRepository = DirectoryRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      authorization = authRepository.authorization,
      directoryPause = api::paused,
      clock = clock,
    )
    val cacheStore = ScheduleCacheStore(authorizedClient)
    val calendarRepository = AcademicCalendarRepository(
      authorizedClient,
      requestGate,
      cacheStore,
      clock,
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
      clock = clock,
      photoCodec = AndroidPhotoCodec,
    )
    val settingsRepository = SettingsRepository(
      cacheStore = cacheStore,
      authorizedClient = authorizedClient,
      appearanceStore = appearanceStore,
      storage = storage,
      clearMemoryCaches = {
        directoryRepository.clearMemoryCache()
        studyRepository.clearMemoryCache()
        profileRepository.clearMemoryCache()
        cacheStore.clearMemoryCache()
        requestGate.resetScope()
      },
    )
    authRepository.addSessionChangeListener(requestGate::onSessionChanged)
    authRepository.addSessionChangeListener(directoryRepository::onSessionChanged)
    authRepository.addSessionChangeListener(studyRepository::onSessionChanged)
    authRepository.addSessionChangeListener(profileRepository::onSessionChanged)
    authRepository.addSessionChangeListener(cacheStore::onSessionChanged)
    authRepository.addSessionChangeListener(settingsRepository::onSessionChanged)
    authRepository.session =
      Session("student-1", "access-1", null, null, accountType = AccountType.STUDENT)
    return TestBundle(
      authRepository = authRepository,
      directoryRepository = directoryRepository,
      studyRepository = studyRepository,
      profileRepository = profileRepository,
      cacheStore = cacheStore,
      settingsRepository = settingsRepository,
    )
  }
}
