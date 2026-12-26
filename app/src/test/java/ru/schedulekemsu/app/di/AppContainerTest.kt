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
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleViewModel
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.data.settings.InMemoryAppearanceStore
import ru.schedulekemsu.app.data.settings.SettingsStorage
import ru.schedulekemsu.app.domain.model.AppThemeMode
import ru.schedulekemsu.app.presentation.auth.AuthViewModel
import ru.schedulekemsu.app.presentation.profile.ProfileViewModel
import ru.schedulekemsu.app.presentation.search.SearchViewModel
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
      assertSame(container.directoryRepository, container.legacyRepository.directoryRepository)
      assertSame(container.settingsRepository, container.legacyRepository.settingsRepository)

      container.authRepository.session =
        Session("student-1", "access-1", null, null, accountType = AccountType.STUDENT)

      // Parallel catalog reads through DirectoryRepository and legacy facade share one RequestGate.
      val results = coroutineScope {
        val direct = async { container.directoryRepository.catalog(Catalog.TEACHERS) }
        val viaFacade = async { container.legacyRepository.catalog(Catalog.TEACHERS) }
        teacherStarted.await()
        teacherRelease.complete(Unit)
        awaitAll(direct, viaFacade)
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
      assertEquals("student-restore", firstRestore?.session?.login)
      assertEquals(mapOf(42 to 101), firstRestore?.selectedSubgroups)
      assertEquals(AppThemeMode.DARK, container.settingsRepository.theme.value)
      assertEquals(1, storageReads.get())

      // Second restoration call reuses the already-restored session without re-reading disk.
      val secondRestore = container.localSessionRestorer.restoreLocalData()
      assertNotNull(secondRestore)
      assertEquals("student-restore", secondRestore?.session?.login)
      assertEquals(1, storageReads.get())
    } finally {
      container.close()
    }
  }

  @Test
  fun createsScheduleViewModelViaExplicitFactoryWithoutAndroidContextOrServiceLocator() =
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
        val viewModel = container.scheduleViewModelFactory.create(ScheduleViewModel::class.java)
        assertNotNull(viewModel)
        assertTrue(container.networkStatus.connections.first().online)

        val unsupported = runCatching {
          container.scheduleViewModelFactory.create(DummyViewModel::class.java)
        }.exceptionOrNull()
        assertTrue(unsupported is IllegalArgumentException)

        val settingsViewModel = container.settingsViewModelFactory.create(
          SettingsViewModel::class.java,
        )
        assertNotNull(settingsViewModel)
        assertEquals(AppThemeMode.LIGHT, settingsViewModel.theme.value)
        container.settingsRepository.setTheme(AppThemeMode.DARK)
        assertEquals(AppThemeMode.DARK, settingsViewModel.theme.value)
        val unsupportedSettings = runCatching {
          container.settingsViewModelFactory.create(DummyViewModel::class.java)
        }.exceptionOrNull()
        assertTrue(unsupportedSettings is IllegalArgumentException)

        val authViewModel = container.authViewModelFactory.create(AuthViewModel::class.java)
        assertNotNull(authViewModel)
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
        assertNotNull(profileViewModel)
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
      assertEquals(emptyMap<Int, Int>(), container.settingsRepository.selectedSubgroups())
      assertNull(container.profileRepository.cachedProfile())
    } finally {
      container.close()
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
      val updated = if (subgroupId == null) current - groupId else current + (groupId to subgroupId)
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
