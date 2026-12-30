package ru.schedulekemsu.app.presentation.search

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.DeadlineDispatcher
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.GroupDestination
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleRoute
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleViewModel
import ru.schedulekemsu.app.presentation.schedule.own.OwnScheduleViewModel
import ru.schedulekemsu.app.presentation.session.AppSessionViewModel
import ru.schedulekemsu.app.reply

internal class SearchViewModelTest : EiosApiTestSupport() {
  @Test
  fun lazyLoadsDirectoriesOnlyOnOpenPreservesCompletenessAndFiltersCategories() = runBlocking {
    val teacherCalls = AtomicInteger()
    val facultyCalls = AtomicInteger()
    val groupCalls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val network = testCoordinator(clock)
    val api = testApi(coordinator = network) { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> {
          teacherCalls.incrementAndGet()
          request.reply(
            200,
            """{"teacherList":[
              {"prepId":1,"fio":"Пирогова Мария"},
              {"prepId":2,"fio":"Зотов Артём"},
              {"prepId":3,"fio":"Петров П.П."}
            ]}""",
          )
        }

        "/api/schedule/integration/facultyList" -> {
          facultyCalls.incrementAndGet()
          request.reply(
            200,
            """{"result":[
              {"Id":10,"Faculty":"Институт цифры"},
              {"Id":20,"Faculty":"Институт биологии"}
            ]}""",
          )
        }

        "/api/schedule/integration/groupList" -> {
          groupCalls.incrementAndGet()
          when (request.url.parameters["facultyId"]) {
            "10" -> request.reply(
              200,
              """{"result":[
                {"Id":42,"GroupName":"ПИ-251"},
                {"Id":43,"GroupName":"ПИ-252"}
              ]}""",
            )

            "20" -> request.reply(
              200,
              """{"result":[{"Id":55,"GroupName":"БИ-251"}]}""",
            )

            else -> request.reply(404, "{}")
          }
        }

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock, network = network)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-search")
      val viewModel = ViewModelProvider(store, container.searchViewModelFactory)[
        SearchViewModel::class.java,
      ]

      // Lazy loading: no network calls until openSearch() is invoked.
      assertEquals(0, teacherCalls.get() + facultyCalls.get() + groupCalls.get())
      assertFalse(viewModel.uiState.value.visible)

      viewModel.openSearch()
      val loadedTeachers = viewModel.awaitState { state ->
        state.visible &&
          state.directoryLoading.isEmpty() &&
          state.resultsReady &&
          state.results.singleOrNull()?.flat?.size == 3
      }
      assertEquals(1, teacherCalls.get())
      assertEquals(1, facultyCalls.get())
      assertEquals(2, groupCalls.get())
      assertEquals(
        listOf("Зотов Артём", "Петров П.П.", "Пирогова Мария"),
        loadedTeachers.results.single().flat.map { entry -> entry.choice.name },
      )

      // Yo/Ye and case-insensitive teacher filtering.
      viewModel.updateQuery("артем")
      val filteredTeacher = viewModel.awaitState { state ->
        state.query == "артем" &&
          state.resultsReady &&
          state.results.singleOrNull()?.flat?.map { entry -> entry.choice.id } == listOf(2)
      }
      assertEquals("Зотов Артём", filteredTeacher.results.single().flat.single().choice.name)

      // Switching category to GROUPS keeps groups grouped by institute and complete.
      viewModel.updateQuery("")
      viewModel.updateCategory(ScheduleSearchCategory.GROUPS)
      val allGroups = viewModel.awaitState { state ->
        state.category == ScheduleSearchCategory.GROUPS &&
          state.resultsReady &&
          state.results.singleOrNull()?.institutes?.size == 2
      }
      assertEquals(
        listOf("Институт биологии", "Институт цифры"),
        allGroups.results.single().institutes.keys.toList(),
      )
      assertEquals(
        listOf("ПИ-251", "ПИ-252"),
        allGroups.results.single().institutes.getValue("Институт цифры").map { entry ->
          entry.choice.name
        },
      )

      // Filter groups by space/hyphen tolerant query.
      viewModel.updateQuery("пи 251")
      val matchedGroup = viewModel.awaitState { state ->
        state.query == "пи 251" &&
          state.resultsReady &&
          state.results.singleOrNull()?.institutes?.values?.flatten()?.size == 1
      }
      assertEquals(
        42,
        matchedGroup.results.single().institutes.getValue("Институт цифры").single().choice.id,
      )

      val recreatedStore = ViewModelStore()
      try {
        val recreated = ViewModelProvider(recreatedStore, container.searchViewModelFactory)[
          SearchViewModel::class.java,
        ]
        val saved = viewModel.saveFilters()
        assertEquals(listOf("пи 251", "GROUPS"), saved)
        recreated.restoreFilters(saved)
        recreated.awaitState { state ->
          state.query == "пи 251" && state.category == ScheduleSearchCategory.GROUPS
        }
        assertFalse(recreated.uiState.value.visible)
        assertTrue(recreated.requests.activeRequests().isEmpty())
      } finally {
        recreatedStore.clear()
      }

      // Close and reopen within 24h TTL preserves query/category and issues 0 extra requests.
      viewModel.closeSearch()
      viewModel.awaitState { state -> !state.visible }
      clock.advanceBy(23.hours)
      viewModel.openSearch()
      viewModel.awaitState { state -> state.visible && state.directoryLoading.isEmpty() }
      assertEquals("пи 251", viewModel.uiState.value.query)
      assertEquals(ScheduleSearchCategory.GROUPS, viewModel.uiState.value.category)
      assertEquals(1, teacherCalls.get())
      assertEquals(1, facultyCalls.get())
      assertEquals(2, groupCalls.get())
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun directoryTimeoutStopsLoadingKeepsPartialGroupsSearchableAndRecoversOnRetry() = runBlocking {
    val timer = DeadlineDispatcher(coroutineContext)
    val vmScope = CoroutineScope(SupervisorJob() + timer)
    val faculty10Calls = AtomicInteger()
    val faculty20Calls = AtomicInteger()
    val faculty20Blocked = CompletableDeferred<Unit>()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val policy = NetworkPolicy(maxConcurrentRequests = 1)
    val network = testCoordinator(clock, policy)
    val api = testApi(coordinator = network) { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" ->
          request.reply(200, """{"teacherList":[{"prepId":1,"fio":"Иванов Иван"}]}""")

        "/api/schedule/integration/facultyList" -> request.reply(
          200,
          """{"result":[""" +
            """{"Id":10,"Faculty":"Институт автоматики"},""" +
            """{"Id":20,"Faculty":"Институт цифры"}]}""",
        )

        "/api/schedule/integration/groupList" -> when (request.url.parameters["facultyId"]) {
          "10" -> {
            faculty10Calls.incrementAndGet()
            request.reply(200, """{"result":[{"Id":42,"GroupName":"ПИ-251"}]}""")
          }

          "20" -> {
            if (faculty20Calls.incrementAndGet() == 1) {
              faculty20Blocked.complete(Unit)
              awaitCancellation()
            }
            request.reply(200, """{"result":[{"Id":55,"GroupName":"БИ-251"}]}""")
          }

          else -> request.reply(404, "{}")
        }

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock, network = network, policy = policy)
    try {
      container.authRepository.session = studentSession("student-timeout")
      val viewModel = SearchViewModel(
        directoryRepository = container.directoryRepository,
        authRepository = container.authRepository,
        network = container.network,
        networkStatus = container.networkStatus,
        cacheClearState = container.settingsRepository.cacheClearState,
        filterDispatcher = Dispatchers.Unconfined,
        coroutineScope = vmScope,
      )
      viewModel.openSearch()
      faculty20Blocked.await()
      timer.advanceBy(60_000L)
      val afterTimeout = viewModel.awaitState { state ->
        state.directoryLoading.isEmpty() && Catalog.GROUPS in state.directoryErrors
      }
      assertFalse(afterTimeout.isLoading)
      assertEquals(
        "Не удалось обновить данные. Попробуйте позже.",
        afterTimeout.directoryErrors[Catalog.GROUPS],
      )

      // Partial groups remain searchable while the timeout warning is shown.
      viewModel.updateCategory(ScheduleSearchCategory.GROUPS)
      viewModel.updateQuery("пи 251")
      val partialMatch = viewModel.awaitState { state ->
        state.category == ScheduleSearchCategory.GROUPS &&
          state.resultsReady &&
          state.results.singleOrNull()?.institutes?.values?.flatten()?.map { it.choice.id } ==
          listOf(42)
      }
      assertFalse(partialMatch.isLoading)
      assertEquals("Не удалось обновить данные. Попробуйте позже.", partialMatch.error)

      // Explicit user retry fetches only the missing faculty and clears the error.
      viewModel.updateQuery("")
      viewModel.retry(ScheduleSearchCategory.GROUPS)
      val recovered = viewModel.awaitState { state ->
        state.directoryLoading.isEmpty() &&
          state.directoryErrors.isEmpty() &&
          state.directories[Catalog.GROUPS]?.size == 2
      }
      assertEquals(1, faculty10Calls.get())
      assertEquals(2, faculty20Calls.get())
      assertFalse(recovered.isLoading)
      assertNull(recovered.error)
      assertEquals(
        listOf("БИ-251", "ПИ-251"),
        recovered.directories.getValue(Catalog.GROUPS).map { it.choice.name },
      )
    } finally {
      vmScope.cancel()
      container.close()
    }
  }

  @Test
  fun errorsAndRetryRecoverDirectoryAndOfflineServesCache() = runBlocking<Unit> {
    val teacherCalls = AtomicInteger()
    val thirdTeacherEntered = CompletableDeferred<Unit>()
    val thirdTeacherRelease = CompletableDeferred<Unit>()
    val networkStatus = MutableNetworkStatusProvider(online = true)
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val network = testCoordinator(clock)
    val api = testApi(coordinator = network) { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> {
          val callNumber = teacherCalls.incrementAndGet()
          when (callNumber) {
            1 -> request.reply(500, "{}")

            3 -> {
              thirdTeacherEntered.complete(Unit)
              thirdTeacherRelease.await()
              request.reply(
                200,
                """{"teacherList":[{"prepId":7,"fio":"Иванов Иван"}]}""",
              )
            }

            else -> request.reply(
              200,
              """{"teacherList":[{"prepId":7,"fio":"Иванов Иван"}]}""",
            )
          }
        }

        "/api/schedule/integration/facultyList" -> request.reply(200, """{"result":[]}""")

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(
      api = api,
      clock = clock,
      network = network,
      networkStatus = networkStatus,
    )
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-retry")
      val viewModel = ViewModelProvider(store, container.searchViewModelFactory)[
        SearchViewModel::class.java,
      ]
      viewModel.openSearch()

      val failed = viewModel.awaitStage("initial failure", teacherCalls) { state ->
        state.directoryLoading.isEmpty() && Catalog.TEACHERS in state.directoryErrors
      }
      assertTrue(failed.error != null)
      assertEquals(1, teacherCalls.get())

      clock.advanceBy(2.minutes)
      viewModel.retry(ScheduleSearchCategory.TEACHERS)
      val recovered = viewModel.awaitStage("manual retry", teacherCalls) { state ->
        state.hasReadyTeacher(7)
      }
      assertNull(recovered.error)
      assertEquals(2, teacherCalls.get())

      // Go offline and recreate SearchViewModel: cached directory is served without network.
      store.clear()
      networkStatus.online = false
      val freshStore = ViewModelStore()
      try {
        val offlineVm = ViewModelProvider(freshStore, container.searchViewModelFactory)[
          SearchViewModel::class.java,
        ]
        offlineVm.openSearch()
        val offlineState = offlineVm.awaitStage("offline cache", teacherCalls) { state ->
          state.offline && state.hasReadyTeacher(7)
        }
        assertEquals(2, teacherCalls.get())
        assertTrue(offlineState.offline)
        assertTrue(offlineState.directoryErrors.isEmpty())

        // Reconnect after TTL expires triggers automatic refresh while visible.
        // Coordinate request execution and job completion explicitly instead of polling
        // teacherCalls inside StateFlow.first, which conflates structurally identical UI states.
        clock.advanceBy(25.hours)
        networkStatus.online = true
        withTimeout(5_000L) { thirdTeacherEntered.await() }
        val reconnectJobs = offlineVm.requests.activeRequests()
        assertTrue(reconnectJobs.isNotEmpty())
        thirdTeacherRelease.complete(Unit)
        withTimeout(5_000L) {
          reconnectJobs.forEach { job -> job.join() }
          offlineVm.requests.activeRequests().forEach { job -> job.join() }
        }
        val reconnected = offlineVm.awaitStage("TTL reconnect", teacherCalls) { state ->
          !state.offline && state.hasReadyTeacher(7)
        }
        assertFalse(reconnected.offline)
        assertNull(reconnected.error)
        assertTrue(reconnected.directoryErrors.isEmpty())
        assertTrue(offlineVm.requests.activeRequests().isEmpty())
        assertEquals(3, teacherCalls.get())

        // Reopening while the refreshed TTL cache is still fresh must not trigger another fetch.
        offlineVm.closeSearch()
        offlineVm.awaitStage("close after reconnect", teacherCalls) { state -> !state.visible }
        offlineVm.openSearch()
        withTimeout(5_000L) {
          offlineVm.requests.activeRequests().forEach { job -> job.join() }
        }
        offlineVm.awaitStage("reopen cached", teacherCalls) { state ->
          state.visible && state.hasReadyTeacher(7)
        }
        assertEquals(3, teacherCalls.get())
      } finally {
        thirdTeacherRelease.complete(Unit)
        freshStore.clear()
      }
    } finally {
      thirdTeacherRelease.complete(Unit)
      store.clear()
      container.close()
    }
  }

  @Test
  fun concurrentLoadsDeduplicateAndOnClearedCancelsActiveDirectoryRequests() = runBlocking {
    val entered = CompletableDeferred<Unit>()
    val calls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val network = testCoordinator(clock)
    val api = testApi(coordinator = network) { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> {
          calls.incrementAndGet()
          entered.complete(Unit)
          awaitCancellation()
        }

        "/api/schedule/integration/facultyList" -> request.reply(200, """{"result":[]}""")

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock, network = network)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-cancel")
      val viewModel = ViewModelProvider(store, container.searchViewModelFactory)[
        SearchViewModel::class.java,
      ]
      viewModel.openSearch()
      entered.await()
      val teacherJob = viewModel.requests.loadDirectory(Catalog.TEACHERS)!!
      // Repeated opens and category switches reuse the single in-flight request.
      viewModel.updateCategory(ScheduleSearchCategory.GROUPS)
      viewModel.updateCategory(ScheduleSearchCategory.TEACHERS)
      viewModel.openSearch()
      assertEquals(1, calls.get())

      store.clear()
      teacherJob.join()
      assertTrue(teacherJob.isCancelled)
      assertTrue(viewModel.requests.activeRequests().isEmpty())
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun sameRoleSwitchAndReloginCancelOldRequestsAndResetFilters() = runBlocking {
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val started = kotlinx.coroutines.channels.Channel<Unit>(capacity = 1)
    val network = testCoordinator(clock)
    val api = testApi(coordinator = network) { request ->
      if (request.url.encodedPath.endsWith("/teacherList")) {
        started.send(Unit)
        awaitCancellation()
      }
      request.reply(200, """{"result":[]}""")
    }
    val container = createContainer(api, clock, network)
    val store = ViewModelStore()
    try {
      val auth = container.authRepository
      auth.session = studentSession("a")
      val model = ViewModelProvider(
        store,
        container.searchViewModelFactory
      )[SearchViewModel::class.java]
      for (login in listOf("b", "b")) {
        model.openSearch()
        model.updateQuery("previous")
        model.updateCategory(ScheduleSearchCategory.GROUPS)
        withTimeout(5_000L) { started.receive() }
        val job = checkNotNull(model.requests.loadDirectory(Catalog.TEACHERS))
        model.awaitState { it.visible && it.query == "previous" }
        val owner = checkNotNull(auth.currentAccount())
        auth.session = studentSession(login)
        assertFalse(owner.matchesScheduleAccount(auth.currentAccount()))
        withTimeout(5_000L) { job.join() }
        assertTrue(job.isCancelled)
        val state = model.awaitState { !it.visible && it.query.isEmpty() }
        assertEquals(ScheduleSearchCategory.TEACHERS, state.category)
        assertTrue(state.directories.isEmpty())
        assertTrue(state.directoryErrors.isEmpty())
        assertTrue(state.directoryLoading.isEmpty())
        assertTrue(state.results.isEmpty())
      }
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun accountSwitchAndLogoutResetSearchStateAndIsolateDirectories() = runBlocking {
    val calls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val network = testCoordinator(clock)
    val api = testApi(coordinator = network) { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> {
          val id = calls.incrementAndGet()
          request.reply(
            200,
            """{"teacherList":[{"prepId":$id,"fio":"Преподаватель $id"}]}""",
          )
        }

        "/api/schedule/integration/facultyList" -> request.reply(200, """{"result":[]}""")

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock, network = network)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("account-a")
      val viewModel = ViewModelProvider(store, container.searchViewModelFactory)[
        SearchViewModel::class.java,
      ]
      viewModel.openSearch()
      viewModel.updateQuery("Преподаватель")
      viewModel.updateCategory(ScheduleSearchCategory.GROUPS)
      viewModel.awaitState { state ->
        state.directoryLoading.isEmpty() &&
          state.directories[Catalog.TEACHERS]?.singleOrNull()?.choice?.id == 1
      }

      // Logout resets search visibility, query, category, and loaded directories.
      container.authRepository.logout()
      val signedOut = viewModel.awaitState { state ->
        !state.visible && state.query.isEmpty() && state.directories.isEmpty()
      }
      assertEquals(ScheduleSearchCategory.TEACHERS, signedOut.category)
      assertTrue(signedOut.results.isEmpty())

      // Next account gets clean state and loads its own directory snapshot on open.
      container.authRepository.session = studentSession("account-b")
      viewModel.openSearch()
      val nextAccount = viewModel.awaitState { state ->
        state.visible &&
          state.directoryLoading.isEmpty() &&
          state.directories[Catalog.TEACHERS]?.singleOrNull()?.choice?.id == 2
      }
      assertEquals("", nextAccount.query)
      assertEquals(ScheduleSearchCategory.TEACHERS, nextAccount.category)
      assertEquals(2, calls.get())
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun choosingSearchResultOpensScheduleAndBackRestoresPreviousWithoutViewModelCoupling() =
    runBlocking {
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val network = testCoordinator(clock)
      val api = testApi(coordinator = network) { request ->
        when (request.url.encodedPath) {
          "/api/schedule/integration/teacherList" -> request.reply(
            200,
            """{"teacherList":[{"prepId":18,"fio":"Петров Пётр"}]}""",
          )

          "/api/schedule/integration/facultyList" -> request.reply(
            200,
            """{"result":[{"Id":8,"Faculty":"Институт цифры"}]}""",
          )

          "/api/schedule/integration/groupList" -> request.reply(
            200,
            """{"result":[{"Id":42,"GroupName":"ПИ-251"}]}""",
          )

          else -> request.reply(200, """{"success":true,"result":{}}""")
        }
      }
      val container = createContainer(api = api, clock = clock, network = network)
      val store = ViewModelStore()
      try {
        container.authRepository.session = studentSession("student-open")
        val searchViewModel = ViewModelProvider(store, container.searchViewModelFactory)[
          SearchViewModel::class.java,
        ]
        val shell = ViewModelProvider(store, container.appSessionViewModelFactory)[
          AppSessionViewModel::class.java,
        ]
        val scheduleViewModel = ViewModelProvider(store, container.ownScheduleViewModelFactory)[
          OwnScheduleViewModel::class.java,
        ]
        withTimeout(5_000L) {
          shell.appState.first { app -> app.ready && app.hasSession }
        }

        // Unknown choice is rejected when search is closed or not present in directories.
        val unknown = Choice(999, "Несуществующая", ScheduleKind.GROUP)
        assertFalse(searchViewModel.chooseResult(unknown))

        searchViewModel.openSearch()
        searchViewModel.updateCategory(ScheduleSearchCategory.GROUPS)
        searchViewModel.updateQuery("ПИ-251")
        searchViewModel.awaitState { state ->
          state.directoryLoading.isEmpty() &&
            state.directories[Catalog.GROUPS]?.singleOrNull()?.choice?.id == 42
        }
        assertFalse(searchViewModel.chooseResult(unknown))

        val groupChoice = Choice(42, "ПИ-251", ScheduleKind.GROUP)
        val day = kemerovoDay()
        assertTrue(searchViewModel.chooseResult(groupChoice))
        // Search closes while keeping query and category intact.
        val closedSearch = searchViewModel.awaitState { state -> !state.visible }
        assertEquals("ПИ-251", closedSearch.query)
        assertEquals(ScheduleSearchCategory.GROUPS, closedSearch.category)

        val route = ScheduleRoute.forScheduleChoice(groupChoice, day, 1L) as GroupDestination
        val factory = container.externalScheduleViewModelFactory(
          checkNotNull(route.toScheduleTarget()),
          checkNotNull(container.authRepository.currentAccount()),
          SavedStateHandle(),
        )
        val external = ViewModelProvider(store, factory)[ExternalScheduleViewModel::class.java]
        external.activate()
        val opened = withTimeout(5_000L) { external.uiState.first { it.active }.schedule }
        assertEquals(groupChoice, opened.openedSchedule)

        // Returning to OwnRoute restores own schedule cleanly without hand-rolled stack.
        external.cover(search = false)
        val closed = withTimeout(5_000L) {
          scheduleViewModel.uiState.map { it.schedule }.first { state ->
            state.openedSchedule ==
              null
          }
        }
        assertNull(closed.openedSchedule)
        assertNull(closed.scheduleVisit)
      } finally {
        store.clear()
        container.close()
      }
    }

  @Test
  fun cacheClearResetsLoadedDirectoriesAndReloadsWhenSearchIsVisible() = runBlocking {
    val teacherCalls = AtomicInteger()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val network = testCoordinator(clock)
    val api = testApi(coordinator = network) { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> {
          val id = teacherCalls.incrementAndGet()
          request.reply(200, """{"teacherList":[{"prepId":$id,"fio":"Преподаватель $id"}]}""")
        }

        "/api/schedule/integration/facultyList" -> request.reply(200, """{"result":[]}""")

        else -> request.reply(404, "{}")
      }
    }
    val container = createContainer(api = api, clock = clock, network = network)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("student-cache")
      val viewModel = ViewModelProvider(store, container.searchViewModelFactory)[
        SearchViewModel::class.java,
      ]
      viewModel.openSearch()
      viewModel.awaitState { state ->
        state.directoryLoading.isEmpty() &&
          state.directories[Catalog.TEACHERS]?.singleOrNull()?.choice?.id == 1
      }

      container.settingsRepository.clearCachedData("student-cache")
      val reloaded = viewModel.awaitState { state ->
        state.directoryLoading.isEmpty() &&
          state.directories[Catalog.TEACHERS]?.singleOrNull()?.choice?.id == 2
      }
      assertEquals(2, teacherCalls.get())
      assertEquals(2, reloaded.directories.getValue(Catalog.TEACHERS).single().choice.id)
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun createContainerSharesSingleNetworkCoordinatorWithApi() = runBlocking {
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val network = testCoordinator(clock)
    val api = testApi(coordinator = network) { request ->
      request.reply(200, "{}")
    }
    val container = createContainer(api = api, clock = clock, network = network)
    try {
      val apiCoordinator = EiosApi::class.java.getDeclaredField("coordinator")
        .apply { isAccessible = true }
        .get(container.api)
      assertSame(network, container.network)
      assertSame(container.network, apiCoordinator)
    } finally {
      container.close()
    }
  }

  private suspend fun SearchViewModel.awaitState(
    predicate: (SearchUiState) -> Boolean,
  ): SearchUiState = withTimeout(5_000L) { uiState.first(predicate) }

  private suspend fun SearchViewModel.awaitStage(
    stage: String,
    teacherCalls: AtomicInteger,
    predicate: (SearchUiState) -> Boolean,
  ): SearchUiState = try {
    awaitState(predicate)
  } catch (timeout: TimeoutCancellationException) {
    val state = uiState.value
    val details = "$stage calls=${teacherCalls.get()} offline=${state.offline} " +
      "loading=${state.directoryLoading} errors=${state.directoryErrors.keys} " +
      "ready=${state.resultsReady} jobs=${requests.activeRequests().size}"
    timeout.addSuppressed(AssertionError(details))
    throw timeout
  }

  private fun SearchUiState.hasReadyTeacher(id: Int): Boolean = directoryLoading.isEmpty() &&
    directoryErrors.isEmpty() &&
    resultsReady &&
    results.singleOrNull()?.flat?.singleOrNull()?.choice?.id == id

  private fun studentSession(login: String): Session = Session(
    login = login,
    access = "access-$login",
    refresh = "refresh-$login",
    teacherName = null,
    accountType = AccountType.STUDENT,
  )

  private fun testCoordinator(
    clock: FakeNetworkClock,
    policy: NetworkPolicy = NetworkPolicy(maxConcurrentRequests = 4),
  ): NetworkCoordinator = NetworkCoordinator(
    policy = policy,
    clock = clock,
    jitter = { 0 },
  )

  private fun createContainer(
    api: EiosApi,
    clock: FakeNetworkClock,
    network: NetworkCoordinator,
    networkStatus: NetworkStatusProvider = MutableNetworkStatusProvider(online = true),
    policy: NetworkPolicy = NetworkPolicy(maxConcurrentRequests = 4),
  ): AppContainer = AppContainer(
    policy = policy,
    clock = clock,
    network = network,
    networkStatus = networkStatus,
    api = api,
    localData = null,
    containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    viewModelScopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Default) },
  )

  private class MutableNetworkStatusProvider(online: Boolean) : NetworkStatusProvider {
    private val state = MutableStateFlow(ScheduleConnection(online = online))
    override val connections: StateFlow<ScheduleConnection> = state.asStateFlow()
    var online: Boolean
      get() = state.value.online
      set(value) {
        state.value = ScheduleConnection(online = value)
      }

    override fun current(): ScheduleConnection = state.value
  }

  private companion object {
    const val FIXED_NOW_MILLIS = 1_795_654_800_000L
  }
}
