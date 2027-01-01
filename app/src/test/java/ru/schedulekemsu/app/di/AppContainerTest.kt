package ru.schedulekemsu.app.di

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.data.settings.InMemoryAppearanceStore
import ru.schedulekemsu.app.data.settings.SettingsStorage
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.AppThemeMode
import ru.schedulekemsu.app.presentation.auth.AuthViewModel
import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
import ru.schedulekemsu.app.presentation.profile.SubgroupViewModel
import ru.schedulekemsu.app.presentation.schedule.own.OwnScheduleViewModel
import ru.schedulekemsu.app.presentation.search.SearchViewModel
import ru.schedulekemsu.app.presentation.session.AppSessionViewModel
import ru.schedulekemsu.app.presentation.settings.SettingsViewModel
import ru.schedulekemsu.app.reply

internal class AppContainerTest : EiosApiTestSupport() {
  @Test
  fun wiresSingleSharedInfrastructureAndDeduplicatesAcrossAllRepositories() = runBlocking {
    val teacherStarted = CompletableDeferred<Unit>()
    val teacherRelease = CompletableDeferred<Unit>()
    val teacherCalls = AtomicInteger()
    val clock = FakeNetworkClock(1_000_000L)
    val policy = NetworkPolicy(maxConcurrentRequests = 2)
    val network = NetworkCoordinator(policy = policy, clock = clock, jitter = { 0 })
    val api = testApi(coordinator = network) { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> {
          teacherCalls.incrementAndGet()
          teacherStarted.complete(Unit)
          teacherRelease.await()
          request.reply(200, """{"teacherList":[{"prepId":7,"fio":"Иванов И. И."}]}""")
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val container = createContainer(api = api, policy = policy, clock = clock, network = network)
    try {
      assertSame(network, container.network)
      assertSame(api, container.api)
      val directory =
        container.ownScheduleRepository.dependency("directoryRepository") as DirectoryRepository
      assertSame(container.directoryRepository, directory)
      assertSame(
        container.settingsRepository,
        container.localSessionRestorer.dependency("settingsRepository"),
      )
      assertSharedOwners(container)

      container.authRepository.session =
        Session("student-1", "access-1", null, null, accountType = AccountType.STUDENT)

      // Read through the container and the directory injected into personal schedules.
      val results = coroutineScope {
        val direct = async { container.directoryRepository.catalog(Catalog.TEACHERS) }
        val viaOwnSchedule = async { directory.catalog(Catalog.TEACHERS) }
        teacherStarted.await()
        teacherRelease.complete(Unit)
        awaitAll(direct, viaOwnSchedule)
      }
      assertEquals(1, teacherCalls.get())
      assertEquals(results[0], results[1])

      // Session logout clears in-memory state across all wired repositories cleanly.
      assertTrue(container.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS))
      container.profileRepository.saveProfile(UserProfile(AccountType.STUDENT, "Студент"))
      container.authRepository.logout()
      assertNull(container.profileRepository.cachedProfile())
      assertTrue(container.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER).isEmpty())
    } finally {
      container.close()
    }
  }

  @Test
  fun localSessionRestorerRestoresStoredSessionOnceAndSharesThemeAndSubgroups() = runBlocking {
    val storageReads = AtomicInteger()
    val storedSession = Session(
      login = "student-restore",
      access = "access-restore",
      refresh = "refresh-restore",
      teacherName = null,
      accountType = AccountType.STUDENT,
    )
    val settingsStorage = InMemorySettingsStorage(
      initialSubgroups = mapOf("student-restore" to mapOf(42 to 101)),
    )
    val appearance = InMemoryAppearanceStore(AppThemeMode.DARK)
    val api = testApi { error("No network expected during local restore") }
    val container = createContainer(
      api = api,
      appearance = appearance,
      settingsStorage = settingsStorage,
      readStoredSession = {
        storageReads.incrementAndGet()
        storedSession
      },
    )
    try {
      val firstRestore = container.localSessionRestorer.restoreLocalData()
      assertNotNull(firstRestore)
      assertSame(storedSession, container.sessionManager.session)
      assertEquals(storedSession.login, container.authorizedClient.currentAccount()?.login)
      assertEquals("student-restore", firstRestore?.account?.login)
      assertEquals(mapOf(42 to 101), firstRestore?.selectedSubgroups)
      assertEquals(AppThemeMode.DARK, container.settingsRepository.theme.value)
      assertEquals(container.authRepository.currentAccount(), firstRestore?.account)
      assertEquals(1, storageReads.get())

      // Second restoration call reuses the already-restored session without re-reading disk.
      val secondRestore = container.localSessionRestorer.restoreLocalData()
      assertNotNull(secondRestore)
      assertEquals(firstRestore?.account, secondRestore?.account)
      assertEquals("student-restore", secondRestore?.account?.login)
      assertEquals(1, storageReads.get())
    } finally {
      container.close()
    }
  }

  @Test
  fun createsOwnScheduleViewModelViaExplicitFactoryWithoutAndroidContextOrServiceLocator() =
    runBlocking {
      val networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true))
      val appearance = InMemoryAppearanceStore(AppThemeMode.LIGHT)
      val api = testApi { error("No network expected") }
      val container = createContainer(
        api = api,
        networkStatus = networkStatus,
        appearance = appearance,
      )
      try {
        val viewModel = container.ownScheduleViewModelFactory.create(
          OwnScheduleViewModel::class.java
        )
        assertNotNull(viewModel)
        assertSame(container.scheduleOperations, viewModel.dependency("scheduleOperations"))
        assertSame(container.ownScheduleRepository, viewModel.dependency("ownScheduleRepository"))
        assertSame(
          container.externalScheduleRepository,
          viewModel.dayActions.dependency("externalScheduleRepository"),
        )
        assertSame(container.cacheStore, viewModel.dependency("cacheStore"))
        assertSame(
          container.directoryRepository,
          viewModel.dayActions.dependency("directoryRepository")
        )
        assertSame(container.settingsRepository, viewModel.dependency("settingsRepository"))
        val shell = container.appSessionViewModelFactory.create(AppSessionViewModel::class.java)
        assertSame(container.localSessionRestorer, shell.dependency("localSessionRestorer"))
        assertSame(container.authRepository, shell.dependency("authRepository"))
        assertSame(container.scheduleOperations, shell.dependency("scheduleOperations"))
        assertSame(container.settingsRepository, shell.dependency("settingsRepository"))
        assertSame(container.cacheStore, shell.dependency("cacheStore"))
        assertTrue(container.networkStatus.connections.first().online)

        val unsupported = runCatching {
          container.ownScheduleViewModelFactory.create(DummyViewModel::class.java)
        }.exceptionOrNull()
        assertTrue(unsupported is IllegalArgumentException)

        val settingsViewModel = container.settingsViewModelFactory.create(
          SettingsViewModel::class.java,
        )
        assertNotNull(settingsViewModel)
        assertSame(container.settingsRepository, settingsViewModel.dependency("settingsRepository"))
        assertEquals(AppThemeMode.LIGHT, settingsViewModel.theme.value)
        container.settingsRepository.setTheme(AppThemeMode.DARK)
        assertEquals(AppThemeMode.DARK, settingsViewModel.theme.value)
        val unsupportedSettings = runCatching {
          container.settingsViewModelFactory.create(DummyViewModel::class.java)
        }.exceptionOrNull()
        assertTrue(unsupportedSettings is IllegalArgumentException)

        val authViewModel = container.authViewModelFactory.create(AuthViewModel::class.java)
        assertNotNull(authViewModel)
        assertSame(container.authRepository, authViewModel.dependency("authRepository"))
        assertEquals(
          container.authRepository.authorization.value,
          authViewModel.uiState.value.authorization,
        )
        val unsupportedAuth = runCatching {
          container.authViewModelFactory.create(DummyViewModel::class.java)
        }.exceptionOrNull()
        assertTrue(unsupportedAuth is IllegalArgumentException)

        val profileViewModel = container.profileViewModelFactory.create(
          ProfileViewModel::class.java,
        )
        val subgroups = container.subgroupViewModelFactory.create(SubgroupViewModel::class.java)
        assertSame(container.settingsRepository, subgroups.dependency("settingsRepository"))
        assertSame(container.ownScheduleRepository, subgroups.dependency("ownScheduleRepository"))
        assertSame(container.authRepository, subgroups.dependency("authRepository"))
        val unsupportedSubgroups = runCatching {
          container.subgroupViewModelFactory.create(DummyViewModel::class.java)
        }.exceptionOrNull()
        assertTrue(unsupportedSubgroups is IllegalArgumentException)
        assertNotNull(profileViewModel)
        assertSame(container.profileRepository, profileViewModel.dependency("profileRepository"))
        assertSame(container.studyRepository, profileViewModel.dependency("studyRepository"))
        assertEquals(
          container.authRepository.authorization.value,
          profileViewModel.uiState.value.authorization,
        )
        val unsupportedProfile = runCatching {
          container.profileViewModelFactory.create(DummyViewModel::class.java)
        }.exceptionOrNull()
        assertTrue(unsupportedProfile is IllegalArgumentException)

        val searchViewModel = container.searchViewModelFactory.create(
          SearchViewModel::class.java,
        )
        assertNotNull(searchViewModel)
        val requests = searchViewModel.requests
        assertSame(container.directoryRepository, requests.dependency("directoryRepository"))
        assertSame(container.network, requests.dependency("network"))
        assertSame(container.authRepository, requests.dependency("authRepository"))
        val another = container.searchViewModelFactory.create(SearchViewModel::class.java)
        assertTrue(another.requests !== requests)
        assertEquals(
          container.authRepository.authorization.value,
          searchViewModel.uiState.value.authorization,
        )
        val unsupportedSearch = runCatching {
          container.searchViewModelFactory.create(DummyViewModel::class.java)
        }.exceptionOrNull()
        assertTrue(unsupportedSearch is IllegalArgumentException)
      } finally {
        container.close()
      }
    }

  @Test
  fun clearsCachesAcrossAllRepositoriesAndMaintainsAccountIsolation() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> request.reply(
          200,
          """{"teacherList":[{"prepId":1,"fio":"Петров П. П."}]}""",
        )

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val settingsStorage = InMemorySettingsStorage()
    val container = createContainer(
      api = api,
      settingsStorage = settingsStorage,
      clearAccountStorage = { settingsStorage.clearAllSubgroups() },
    )
    try {
      container.authRepository.session =
        Session("account-a", "access-a", null, null, accountType = AccountType.STUDENT)
      container.settingsRepository.saveSelectedSubgroup(42, 101)
      container.profileRepository.saveProfile(UserProfile(AccountType.STUDENT, "Аккаунт А"))
      assertTrue(container.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS))

      container.settingsRepository.clearCachedData("account-a")
      assertNull(container.profileRepository.cachedProfile())
      assertTrue(container.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER).isEmpty())
      assertEquals(mapOf(42 to 101), container.settingsRepository.selectedSubgroups())

      // Switching account clears subgroups and isolates profile/directory caches.
      container.authRepository.logout()
      container.authRepository.session =
        Session("account-b", "access-b", null, null, accountType = AccountType.STUDENT)
      assertEquals("account-b", container.authorizedClient.currentAccount()?.login)
      assertTrue(container.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER).isEmpty())
      assertEquals(emptyMap<Int, Int>(), container.settingsRepository.selectedSubgroups())
      assertNull(container.profileRepository.cachedProfile())
    } finally {
      container.close()
    }
  }

  // Inspect actual injection without exposing mutable owners through production accessors.
  private fun Any.dependency(name: String): Any =
    checkNotNull(javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this))

  private fun assertSharedOwners(container: AppContainer) {
    assertSame(container.network, container.api.dependency("coordinator"))
    assertSame(container.api, container.sessionManager.dependency("api"))
    assertSame(container.sessionManager, container.authRepository.dependency("sessionManager"))
    assertSame(container.sessionManager, container.authorizedClient.dependency("sessionManager"))
    val own = container.ownScheduleRepository
    val external = container.externalScheduleRepository
    val loader = own.dependency("tableLoader")
    val synchronizer = own.dependency("semesterSynchronizer")
    assertSame(loader, external.dependency("tableLoader"))
    assertSame(synchronizer, external.dependency("semesterSynchronizer"))
    assertSame(loader, synchronizer.dependency("tableLoader"))
    assertSame(container.calendarRepository, loader.dependency("calendarRepository"))
    assertSame(container.studyRepository, loader.dependency("studyRepository"))
    listOf(
      own,
      external,
      synchronizer,
      container.calendarRepository,
      container.settingsRepository,
      container.localSessionRestorer,
    ).forEach { consumer ->
      assertSame(container.cacheStore, consumer.dependency("cacheStore"))
    }
    listOf(
      own,
      external,
      loader,
      synchronizer,
      container.calendarRepository,
      container.studyRepository,
      container.directoryRepository,
    ).forEach { consumer ->
      assertSame(container.requestGate, consumer.dependency("requestGate"))
    }
    listOf(
      own,
      loader,
      container.requestGate,
      container.calendarRepository,
      container.studyRepository,
      container.profileRepository,
      container.cacheStore,
      container.directoryRepository,
      container.settingsRepository,
      container.localSessionRestorer,
    ).forEach { consumer ->
      assertSame(container.authorizedClient, consumer.dependency("authorizedClient"))
    }
  }

  private class DummyViewModel : androidx.lifecycle.ViewModel()

  private class InMemorySettingsStorage(
    initialSubgroups: Map<String, Map<Int, Int>> = emptyMap(),
  ) : SettingsStorage {
    private val subgroups = ConcurrentHashMap(initialSubgroups)

    fun clearAllSubgroups() {
      subgroups.clear()
    }

    override suspend fun selectedSubgroups(login: String): Map<Int, Int> =
      subgroups[login].orEmpty()

    override suspend fun setSelectedSubgroup(
      login: String,
      groupId: Int,
      subgroupId: Int?,
    ): Map<Int, Int> {
      val current = subgroups[login].orEmpty()
      val updated = if (subgroupId == null) {
        current - groupId
      } else {
        current + (groupId to subgroupId)
      }
      subgroups[login] = updated
      return updated
    }

    override suspend fun cacheUsage(login: String): CacheUsage = CacheUsage(0L, 0L, 0L, 0L)

    override suspend fun clearCachedData(login: String) = Unit
  }

  private fun createContainer(
    api: EiosApi,
    policy: NetworkPolicy = NetworkPolicy(),
    clock: FakeNetworkClock = FakeNetworkClock(1_000_000L),
    network: NetworkCoordinator = NetworkCoordinator(
      policy = policy,
      clock = clock,
      jitter = { 0 },
    ),
    networkStatus: StaticNetworkStatusProvider = StaticNetworkStatusProvider(),
    appearance: InMemoryAppearanceStore = InMemoryAppearanceStore(),
    settingsStorage: SettingsStorage = InMemorySettingsStorage(),
    readStoredSession: suspend () -> Session? = { null },
    clearAccountStorage: suspend () -> Unit = {},
  ): AppContainer = AppContainer(
    policy = policy,
    clock = clock,
    network = network,
    networkStatus = networkStatus,
    api = api,
    localData = null,
    appearanceStore = appearance,
    settingsStorage = settingsStorage,
    readStoredSession = readStoredSession,
    clearAccountStorage = clearAccountStorage,
    containerScope = kotlinx.coroutines.CoroutineScope(
      kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
    ),
    viewModelScopeFactory = {
      kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.Default,
      )
    },
  )
}
