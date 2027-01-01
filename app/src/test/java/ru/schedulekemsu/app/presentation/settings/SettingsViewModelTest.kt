package ru.schedulekemsu.app.presentation.settings

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.data.settings.AppearanceStore
import ru.schedulekemsu.app.data.settings.SettingsStorage
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.AppThemeMode
import ru.schedulekemsu.app.presentation.search.SearchViewModel
import ru.schedulekemsu.app.presentation.session.AppSessionViewModel
import ru.schedulekemsu.app.reply

internal class SettingsViewModelTest : EiosApiTestSupport() {
  @Test
  fun setThemeUpdatesStateHandlesFailureAndSurvivesLogout() = runBlocking {
    val failOnce = AtomicBoolean(true)
    val appearance = FailingAppearanceStore(failOnce = failOnce)
    val container = createContainer(appearanceStore = appearance)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-theme")
      val settingsModel = ViewModelProvider(store, container.settingsViewModelFactory)[
        SettingsViewModel::class.java,
      ]
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      withTimeout(5_000L) {
        shell.appState.first { app -> app.ready && app.hasSession }
      }

      settingsModel.setTheme(AppThemeMode.DARK)
      val failed = settingsModel.awaitState { state -> state.themeMessage != null }
      assertEquals("Не удалось сохранить тему. Попробуйте ещё раз.", failed.themeMessage)
      assertEquals(AppThemeMode.SYSTEM, failed.themeMode)

      settingsModel.setTheme(AppThemeMode.DARK)
      val saved = settingsModel.awaitState { state ->
        state.themeMode == AppThemeMode.DARK && state.themeMessage == null
      }
      assertEquals(AppThemeMode.DARK, saved.themeMode)

      // Logout resets session and per-account state while preserving device theme.
      shell.logout()
      withTimeout(5_000L) {
        shell.appState.first { app -> !app.hasSession && !app.logoutPending }
      }
      assertEquals(AppThemeMode.DARK, settingsModel.uiState.value.themeMode)
      assertNull(settingsModel.uiState.value.cacheUsage)
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun loadCacheUsageMeasuresDeduplicatesHandlesFailureAndResetsOnAccountSwitch() = runBlocking {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val reads = AtomicInteger()
    val failNext = AtomicBoolean(false)
    val storage = FakeSettingsStorage(
      onCacheUsage = {
        val attempt = reads.incrementAndGet()
        if (attempt == 1) {
          entered.complete(Unit)
          release.await()
        }
        if (failNext.getAndSet(false)) {
          throw IOException("Disk unavailable")
        }
        CacheUsage(shared = 100L, personal = 200L, photos = 50L, temporary = 10L)
      },
    )
    val container = createContainer(settingsStorage = storage)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("account-1")
      val viewModel = ViewModelProvider(store, container.settingsViewModelFactory)[
        SettingsViewModel::class.java,
      ]

      viewModel.loadCacheUsage()
      entered.await()
      // Second call while measurement is active must be deduplicated.
      viewModel.loadCacheUsage()
      assertEquals(1, reads.get())
      assertTrue(viewModel.awaitState { state -> state.cacheUsageLoading }.cacheUsageLoading)

      release.complete(Unit)
      val measured = viewModel.awaitState { state ->
        !state.cacheUsageLoading && state.cacheUsage?.total == 310L
      }
      assertEquals(310L, measured.cacheUsage?.total)
      assertNull(measured.cacheMessage)

      // Failure surfaces cache error message without crashing.
      failNext.set(true)
      viewModel.loadCacheUsage()
      val failed = viewModel.awaitState { state ->
        !state.cacheUsageLoading && state.cacheMessage != null
      }
      assertEquals("Не удалось определить размер кеша.", failed.cacheMessage)

      // Switching account clears previous account's cache usage and error message.
      container.authRepository.session = studentSession("account-2")
      val switched = viewModel.awaitState { state ->
        state.cacheUsage == null && state.cacheMessage == null
      }
      assertFalse(switched.cacheUsageLoading)
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun clearCacheCoordinatesReactivelyWithoutViewModelCoupling() = runBlocking {
    val usage = AtomicReference(
      CacheUsage(shared = 500L, personal = 300L, photos = 100L, temporary = 50L),
    )
    val failClear = AtomicBoolean(false)
    val clearedLogins = mutableListOf<String>()
    val teacherCalls = AtomicInteger()
    val storage = FakeSettingsStorage(
      onCacheUsage = { usage.get() },
      onClearCache = { login ->
        clearedLogins += login
        if (failClear.getAndSet(false)) {
          throw IOException("Partial cleanup")
        }
        usage.set(CacheUsage(shared = 0L, personal = 0L, photos = 0L, temporary = 0L))
      },
    )
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> {
          val id = teacherCalls.incrementAndGet()
          request.reply(200, """{"teacherList":[{"prepId":$id,"fio":"Преподаватель $id"}]}""")
        }

        "/api/schedule/integration/facultyList" -> request.reply(200, """{"result":[]}""")

        else -> request.reply(200, """{"success":true,"result":{}}""")
      }
    }
    val container = createContainer(api = api, settingsStorage = storage)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-clear")
      val settingsModel = ViewModelProvider(store, container.settingsViewModelFactory)[
        SettingsViewModel::class.java,
      ]
      val searchModel = ViewModelProvider(store, container.searchViewModelFactory)[
        SearchViewModel::class.java,
      ]
      val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
        AppSessionViewModel::class.java,
      ]
      withTimeout(5_000L) {
        shell.appState.first { app -> app.ready && app.hasSession }
      }

      searchModel.openSearch()
      withTimeout(5_000L) {
        searchModel.uiState.first { state ->
          state.directoryLoading.isEmpty() &&
            state.directories[Catalog.TEACHERS]?.singleOrNull()?.choice?.id == 1
        }
      }

      // Successful cache clear wipes storage, re-measures usage, and reactively reloads Search.
      settingsModel.clearCache()
      val cleared = settingsModel.awaitState { state ->
        !state.cacheClearing &&
          !state.cacheUsageLoading &&
          state.cacheUsage?.total == 0L &&
          state.cacheMessage ==
          "Кеш очищен. Личное расписание будет получено обычным обновлением."
      }
      assertEquals(listOf("student-clear"), clearedLogins)
      assertEquals(0L, cleared.cacheUsage?.total)
      withTimeout(5_000L) {
        searchModel.uiState.first { state ->
          state.directoryLoading.isEmpty() &&
            state.directories[Catalog.TEACHERS]?.singleOrNull()?.choice?.id == 2
        }
      }
      assertEquals(2, teacherCalls.get())

      // Failed cache clear reports partial cleanup error without leaving cacheClearing stuck.
      failClear.set(true)
      settingsModel.clearCache()
      val partialError = settingsModel.awaitState { state ->
        !state.cacheClearing &&
          state.cacheMessage == "Кеш очищен не полностью. Попробуйте ещё раз."
      }
      assertFalse(partialError.cacheClearing)
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun cancellingClearCacheBeforeCriticalSectionDoesNotPublishSuccessOrRemeasure() = runBlocking {
    val measurementEntered = CompletableDeferred<Unit>()
    val measurementRelease = CompletableDeferred<Unit>()
    val measureCalls = AtomicInteger()
    val clearCalls = AtomicInteger()
    val cleanupParent = Job()
    val nextContext = AtomicReference<CoroutineContext>(EmptyCoroutineContext)
    val storage = FakeSettingsStorage(
      onCacheUsage = {
        val call = measureCalls.incrementAndGet()
        if (call == 1) {
          withContext(NonCancellable) {
            measurementEntered.complete(Unit)
            measurementRelease.await()
          }
        }
        CacheUsage(shared = 100L, personal = 50L, photos = 0L, temporary = 10L)
      },
      onClearCache = {
        clearCalls.incrementAndGet()
      },
    )
    val container = createContainer(settingsStorage = storage)
    val viewModel = SettingsViewModel(
      settingsRepository = container.settingsRepository,
      authRepository = container.authRepository,
      accountStorageContextProvider = { nextContext.get() },
      coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )
    try {
      container.authRepository.session = studentSession("student-cancel")
      viewModel.loadCacheUsage()
      withTimeout(5_000L) { measurementEntered.await() }
      viewModel.awaitState { state -> state.cacheUsageLoading }

      // Launch clearCache under a controllable parent Job and cancel while joining measurement.
      nextContext.set(cleanupParent)
      viewModel.clearCache()
      withTimeout(5_000L) {
        cleanupParent.children.first().let { child ->
          child.cancelAndJoin()
        }
      }
      measurementRelease.complete(Unit)
      viewModel.awaitState { state -> !state.cacheUsageLoading }

      assertEquals(0, clearCalls.get())
      assertEquals(1, measureCalls.get())
      assertNull(viewModel.uiState.value.cacheMessage)
      assertFalse(viewModel.uiState.value.cacheClearing)

      // CancellationException thrown by storage must not be reported as success either.
      val failCancelCalls = AtomicInteger()
      val cancelClearStarted = CompletableDeferred<Unit>()
      val cancelClearRelease = CompletableDeferred<Unit>()
      val cancellingStorage = FakeSettingsStorage(
        onClearCache = {
          failCancelCalls.incrementAndGet()
          cancelClearStarted.complete(Unit)
          cancelClearRelease.await()
          throw CancellationException("Obsolete cache operation")
        },
      )
      val cancelContainer = createContainer(settingsStorage = cancellingStorage)
      val cancelParent = Job()
      val cancelVm = SettingsViewModel(
        settingsRepository = cancelContainer.settingsRepository,
        authRepository = cancelContainer.authRepository,
        accountStorageContextProvider = { cancelParent },
        coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
      )
      try {
        cancelContainer.authRepository.session = studentSession("student-cancel-storage")
        cancelVm.clearCache()
        withTimeout(5_000L) { cancelClearStarted.await() }
        val cancelJob = requireNotNull(cancelParent.children.singleOrNull())
        cancelClearRelease.complete(Unit)
        withTimeout(5_000L) { cancelJob.join() }
        assertEquals(1, failCancelCalls.get())
        assertNull(cancelVm.uiState.value.cacheMessage)
        assertFalse(cancelVm.uiState.value.cacheClearing)
      } finally {
        cancelClearRelease.complete(Unit)
        cancelParent.cancel()
        cancelContainer.close()
      }
    } finally {
      measurementRelease.complete(Unit)
      cleanupParent.cancel()
      container.close()
    }
  }

  @Test
  fun accountSwitchCancelsPendingClearAndInProgressCriticalClearStillFinishes() = runBlocking {
    // Part 1: Account switch while waiting on measurement prevents clearCachedData for old account.
    val measurementEntered = CompletableDeferred<Unit>()
    val measurementRelease = CompletableDeferred<Unit>()
    val clearedLogins = mutableListOf<String>()
    val storage = FakeSettingsStorage(
      onCacheUsage = { login ->
        if (login == "account-a") {
          withContext(NonCancellable) {
            measurementEntered.complete(Unit)
            measurementRelease.await()
          }
        }
        CacheUsage(shared = 10L, personal = 20L, photos = 0L, temporary = 0L)
      },
      onClearCache = { login ->
        clearedLogins += login
      },
    )
    val container = createContainer(settingsStorage = storage)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("account-a")
      val viewModel = ViewModelProvider(store, container.settingsViewModelFactory)[
        SettingsViewModel::class.java,
      ]
      viewModel.loadCacheUsage()
      withTimeout(5_000L) { measurementEntered.await() }
      viewModel.clearCache()

      container.authRepository.session = studentSession("account-b")
      viewModel.awaitState { state -> !state.cacheUsageLoading && state.cacheMessage == null }
      measurementRelease.complete(Unit)

      viewModel.clearCache()
      viewModel.awaitState { state ->
        !state.cacheClearing &&
          state.cacheMessage ==
          "Кеш очищен. Личное расписание будет получено обычным обновлением."
      }
      assertEquals(listOf("account-b"), clearedLogins)
    } finally {
      measurementRelease.complete(Unit)
      store.clear()
      container.close()
    }

    // Part 2: Cancelling ViewModel after clearCachedData has started still completes cleanup.
    val clearEntered = CompletableDeferred<Unit>()
    val clearRelease = CompletableDeferred<Unit>()
    val clearCompleted = AtomicBoolean(false)
    val criticalStorage = FakeSettingsStorage(
      onClearCache = {
        clearEntered.complete(Unit)
        clearRelease.await()
        clearCompleted.set(true)
      },
    )
    val criticalContainer = createContainer(settingsStorage = criticalStorage)
    val criticalStore = ViewModelStore()
    try {
      criticalContainer.authRepository.session = studentSession("account-critical")
      val viewModel = ViewModelProvider(criticalStore, criticalContainer.settingsViewModelFactory)[
        SettingsViewModel::class.java,
      ]
      viewModel.clearCache()
      withTimeout(5_000L) { clearEntered.await() }
      assertTrue(criticalContainer.settingsRepository.cacheClearState.value.clearing)

      criticalStore.clear()
      clearRelease.complete(Unit)
      withTimeout(5_000L) {
        criticalContainer.settingsRepository.cacheClearState.first { state -> !state.clearing }
      }
      assertTrue(clearCompleted.get())
    } finally {
      clearRelease.complete(Unit)
      criticalStore.clear()
      criticalContainer.close()
    }
  }

  private suspend fun SettingsViewModel.awaitState(
    predicate: (SettingsUiState) -> Boolean,
  ): SettingsUiState = withTimeout(5_000L) { uiState.first(predicate) }

  private fun studentSession(login: String): Session = Session(
    login = login,
    access = "access-$login",
    refresh = "refresh-$login",
    teacherName = null,
    accountType = AccountType.STUDENT,
  )

  private fun createContainer(
    api: EiosApi = testApi { request -> request.reply(200, "{}") },
    appearanceStore: AppearanceStore = FailingAppearanceStore(failOnce = AtomicBoolean(false)),
    settingsStorage: SettingsStorage = FakeSettingsStorage(),
  ): AppContainer {
    val clock = FakeNetworkClock(1_795_654_800_000L)
    val policy = NetworkPolicy(maxConcurrentRequests = 4)
    val network = NetworkCoordinator(policy = policy, clock = clock, jitter = { 0 })
    return AppContainer(
      policy = policy,
      clock = clock,
      network = network,
      networkStatus = StaticNetworkStatusProvider(ScheduleConnection(online = true)),
      api = api,
      localData = null,
      appearanceStore = appearanceStore,
      settingsStorage = settingsStorage,
      containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
      viewModelScopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Default) },
    )
  }

  private class FailingAppearanceStore(private val failOnce: AtomicBoolean) : AppearanceStore {
    private val state = MutableStateFlow(AppThemeMode.SYSTEM)
    override val theme: StateFlow<AppThemeMode> = state.asStateFlow()

    override suspend fun setTheme(mode: AppThemeMode) {
      if (failOnce.getAndSet(false)) {
        throw IOException("Theme persistence failed")
      }
      state.value = mode
    }
  }

  private class FakeSettingsStorage(
    private val onCacheUsage: suspend (String) -> CacheUsage = {
      CacheUsage(0L, 0L, 0L, 0L)
    },
    private val onClearCache: suspend (String) -> Unit = {},
  ) : SettingsStorage {
    override suspend fun selectedSubgroups(login: String): Map<Int, Int> = emptyMap()

    override suspend fun setSelectedSubgroup(
      login: String,
      groupId: Int,
      subgroupId: Int?,
    ): Map<Int, Int> = emptyMap()

    override suspend fun cacheUsage(login: String): CacheUsage = onCacheUsage(login)

    override suspend fun clearCachedData(login: String) {
      onClearCache(login)
    }
  }
}
