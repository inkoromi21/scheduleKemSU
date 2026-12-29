package ru.schedulekemsu.app

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.presentation.search.ScheduleSearchCategory
import ru.schedulekemsu.app.presentation.search.SearchUiState
import ru.schedulekemsu.app.presentation.search.SearchViewModel

internal class ScheduleRepositoryDirectoryTest : EiosApiTestSupport() {
  private val account = Session("tester", "access", null, null, accountType = AccountType.STUDENT)
  private val clock = FakeNetworkClock(1_000_000)
  private val network = NetworkCoordinator(clock = clock, jitter = { 0 })
  private val networkStatus = MutableNetworkStatusProvider(online = true)
  private var online: Boolean
    get() = networkStatus.online
    set(value) {
      networkStatus.online = value
    }
  private val faculties = (1..5).joinToString(",", """{"result":[""", "]}") { id ->
    """{"Id":$id,"Faculty":"И-$id"}"""
  }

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

  private fun container(handler: suspend (Request) -> Response): AppContainer = AppContainer(
    policy = NetworkPolicy(),
    clock = clock,
    network = network,
    networkStatus = networkStatus,
    api = testApi(coordinator = network, responder = handler),
  ).also { appContainer ->
    appContainer.authRepository.session = account
  }

  private fun detachedScope(context: CoroutineContext): CoroutineScope =
    CoroutineScope(SupervisorJob() + context.minusKey(Job))

  private fun createSearch(
    scope: CoroutineScope,
    appContainer: AppContainer,
    readLocal: suspend (ScheduleKind) -> List<ScheduleDirectoryEntry> =
      appContainer.directoryRepository::scheduleDirectory,
  ): SearchViewModel = SearchViewModel(
    directoryRepository = appContainer.directoryRepository,
    authRepository = appContainer.authRepository,
    network = appContainer.network,
    networkStatus = appContainer.networkStatus,
    cacheClearState = appContainer.settingsRepository.cacheClearState,
    accountStorageContextProvider = { EmptyCoroutineContext },
    readLocal = readLocal,
    coroutineScope = scope,
  )

  private suspend fun SearchViewModel.finish() {
    while (requests.activeRequests().isNotEmpty()) {
      requests.activeRequests().forEach { job -> job.join() }
      yield()
    }
    awaitUi { state -> state.directoryLoading.isEmpty() }
  }

  private suspend fun SearchViewModel.awaitUi(
    predicate: (SearchUiState) -> Boolean,
  ): SearchUiState = withTimeout(5_000L) { uiState.first(predicate) }

  @Test
  fun participantBudgetIncludesLocalLookupAndLeavesSharedJobRunning() = runBlocking {
    val timer = DeadlineDispatcher(coroutineContext)
    val vmScope = detachedScope(timer)
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val appContainer = container {
      entered.complete(Unit)
      release.await()
      Response(200, """{"teacherList":[]}""")
    }
    try {
      val viewModel = createSearch(vmScope, appContainer)
      val producer = viewModel.requests.loadDirectory(Catalog.TEACHERS, NetworkPriority.SYNC)!!
      entered.await()
      val waiting = CompletableDeferred<Unit>()
      val lookup = async(timer) {
        runCatching {
          awaitScheduleResult {
            timer.advanceBy(40_000)
            waiting.complete(Unit)
            appContainer.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS)
          }
        }.exceptionOrNull()
      }
      waiting.await()
      timer.advanceBy(20_000)
      assertTrue(lookup.await() is EiosTransientFailure)
      assertTrue(producer.isActive)
      release.complete(Unit)
      producer.join()
      viewModel.finish()
      assertTrue(viewModel.uiState.value.directoryErrors.isEmpty())
    } finally {
      vmScope.cancel()
    }
  }

  @Test
  fun foregroundTimeoutKeepsCompletedFacultiesAndRetryFinishesSnapshot() = runBlocking {
    val timer = DeadlineDispatcher(coroutineContext)
    val vmScope = detachedScope(timer)
    val blocked = CompletableDeferred<Unit>()
    val calls = ConcurrentLinkedQueue<Int>()
    val appContainer = container { request ->
      val id = request.url.parameters["facultyId"]?.toInt()
      if (id == null) {
        Response(200, faculties)
      } else {
        calls.add(id)
        if (id == 5 && blocked.complete(Unit)) {
          awaitCancellation()
        }
        Response(200, """{"result":[{"Id":$id,"GroupName":"Г-$id"}]}""")
      }
    }
    try {
      val viewModel = createSearch(vmScope, appContainer)
      val job = viewModel.requests.loadDirectory(Catalog.GROUPS)!!
      blocked.await()
      timer.advanceBy(59_999)
      assertTrue(job.isActive)
      timer.advanceBy(1)
      job.join()
      viewModel.finish()
      assertEquals(
        NetworkFailureKind.TIMEOUT,
        NetworkFailure.classify(viewModel.requests.lastFailure(Catalog.GROUPS)!!).kind,
      )
      assertTrue(
        viewModel.uiState.value.directories.getValue(Catalog.GROUPS)
          .any { entry -> entry.choice.id == 1 },
      )
      viewModel.requests.loadDirectory(Catalog.GROUPS)!!.join()
      viewModel.finish()
      assertEquals(1, calls.count { id -> id == 1 })
      assertEquals(2, calls.count { id -> id == 5 })
      assertEquals(5, viewModel.uiState.value.directories.getValue(Catalog.GROUPS).size)
      assertFalse(appContainer.directoryRepository.loadScheduleDirectory(Catalog.GROUPS))
    } finally {
      vmScope.cancel()
    }
  }

  @Test
  fun manualRetryPromotesExistingWorkAndSharesOneWaiter() = runBlocking {
    val scope = detachedScope(coroutineContext)
    val entered = CompletableDeferred<NetworkWork>()
    val release = CompletableDeferred<Unit>()
    val calls = AtomicInteger()
    val graph = container {
      calls.incrementAndGet()
      Response(200, """{"teacherList":[]}""")
    }
    try {
      val model = createSearch(scope, graph) { kind ->
        entered.complete(checkNotNull(kotlinx.coroutines.currentCoroutineContext()[NetworkWork]))
        release.await()
        graph.directoryRepository.scheduleDirectory(kind)
      }
      val requests = model.requests
      val producer = checkNotNull(requests.loadDirectory(Catalog.TEACHERS, NetworkPriority.SYNC))
      val work = withTimeout(5_000L) { entered.await() }
      assertEquals(NetworkPriority.SYNC, work.priority)
      model.retry(ScheduleSearchCategory.TEACHERS)
      assertEquals(NetworkPriority.INTERACTIVE, work.priority)
      val waiter = checkNotNull(requests.loadDirectory(Catalog.TEACHERS))
      assertTrue(waiter !== producer)
      assertSame(waiter, requests.loadDirectory(Catalog.TEACHERS))
      release.complete(Unit)
      waiter.join()
      model.finish()
      assertEquals(1, calls.get())
      assertTrue(model.uiState.value.directoryErrors.isEmpty())
    } finally {
      release.complete(Unit)
      scope.cancel()
      graph.close()
    }
  }

  @Test
  fun interactiveDeadlineDoesNotCancelBackgroundOwner() = runBlocking {
    val timer = DeadlineDispatcher(coroutineContext)
    val vmScope = detachedScope(timer)
    val entered = CompletableDeferred<Unit>()
    val calls = AtomicInteger()
    val appContainer = container {
      calls.incrementAndGet()
      entered.complete(Unit)
      awaitCancellation()
    }
    try {
      val viewModel = createSearch(vmScope, appContainer)
      val producer = viewModel.requests.loadDirectory(Catalog.TEACHERS, NetworkPriority.SYNC)!!
      entered.await()
      val waiter = viewModel.requests.loadDirectory(Catalog.TEACHERS)!!
      yield()
      timer.advanceBy(60_000)
      waiter.join()
      assertTrue(producer.isActive)
      viewModel.awaitUi { state ->
        state.directoryLoading.isEmpty() && Catalog.TEACHERS in state.directoryErrors
      }
      timer.advanceBy(119_999)
      assertTrue(producer.isActive)
      timer.advanceBy(1)
      producer.join()
      assertEquals(1, calls.get())
      assertEquals(
        NetworkFailureKind.TIMEOUT,
        NetworkFailure.classify(viewModel.requests.lastFailure(Catalog.TEACHERS)!!).kind,
      )
      assertTrue(viewModel.requests.activeRequests().isEmpty())
    } finally {
      vmScope.cancel()
    }
  }

  @Test
  fun diagnosticsOnlyExposeKnownShapeAndCounts() {
    val json = kotlinx.serialization.json.Json.parseToJsonElement(
      """{"success":true,"SyntheticUser_123":"secret","result":[{"SyntheticUser_123":1,"message":"secret"}]}""",
    ) as kotlinx.serialization.json.JsonObject
    val summary = diagnosticSummary(json)
    val shape = diagnosticShape(json).joinToString()
    assertTrue(summary.contains("success"))
    assertTrue(summary.contains("unknown=1"))
    assertTrue(shape.contains("root.result[].message: primitive"))
    assertFalse((summary + shape).contains("SyntheticUser_123"))
    assertFalse((summary + shape).contains("secret"))
  }

  @Test
  fun reconnectDuringFailedPublicationRetriesOnce() = verifyReconnect(false)

  @Test
  fun reconnectDuringSuccessfulPublicationDoesNotReload() = verifyReconnect(true)

  @Test
  fun accountChangeDropsPendingReconnect() = verifyReconnect(false, switchAccount = true)

  private fun verifyReconnect(success: Boolean, switchAccount: Boolean = false) = runBlocking {
    val vmScope = detachedScope(coroutineContext)
    val publishing = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val calls = AtomicInteger()
    val appContainer = container { request ->
      if (request.url.encodedPath.endsWith("/facultyList")) {
        Response(200, """{"result":[]}""")
      } else if (calls.incrementAndGet() == 1 && !success) {
        Response(200, "{}")
      } else {
        Response(200, """{"teacherList":[]}""")
      }
    }
    var reads = 0
    try {
      val viewModel = createSearch(
        scope = vmScope,
        appContainer = appContainer,
        readLocal = { kind ->
          if (kind == ScheduleKind.TEACHER && ++reads == 2) {
            online = false
            publishing.complete(Unit)
            release.await()
          }
          appContainer.directoryRepository.scheduleDirectory(kind)
        },
      )
      viewModel.openSearch()
      publishing.await()
      val first = viewModel.requests.activeRequests()
      online = true
      repeat(2) { viewModel.refreshVisibleDirectories() }
      assertEquals(1, calls.get())
      if (switchAccount) {
        viewModel.requests.cancelIf { true }
        appContainer.authRepository.session =
          Session("other", "next", null, null, accountType = AccountType.STUDENT)
      }
      release.complete(Unit)
      first.forEach { job -> job.join() }
      viewModel.finish()
      assertEquals(if (success || switchAccount) 1 else 2, calls.get())
      assertTrue(viewModel.uiState.value.directoryErrors.isEmpty())
    } finally {
      vmScope.cancel()
    }
  }

  @Test
  fun failedForcedUpdateSurvivesCacheHitUntilSuccessfulRetry() = runBlocking {
    val vmScope = detachedScope(coroutineContext)
    val calls = AtomicInteger()
    val appContainer = container {
      if (calls.incrementAndGet() == 2) {
        Response(200, "{}")
      } else {
        Response(200, """{"teacherList":[{"prepId":7,"fio":"Test"}]}""")
      }
    }
    try {
      val viewModel = createSearch(vmScope, appContainer)
      val catalog = Catalog.TEACHERS
      viewModel.requests.loadDirectory(catalog)!!.join()
      viewModel.requests.loadDirectory(catalog, force = true)!!.join()
      viewModel.finish()
      val warning = viewModel.uiState.value.directoryErrors.getValue(catalog)
      assertEquals("Не удалось получить данные ЭИОС.", warning)
      assertEquals(7, viewModel.uiState.value.directories.getValue(catalog).single().choice.id)
      clock.advanceBy(1.hours)
      viewModel.requests.loadDirectory(catalog)!!.join()
      viewModel.finish()
      assertEquals(2, calls.get())
      assertEquals(warning, viewModel.uiState.value.directoryErrors[catalog])
      viewModel.retry(ScheduleSearchCategory.TEACHERS)
      viewModel.finish()
      assertNull(viewModel.requests.lastFailure(catalog))
      assertTrue(viewModel.uiState.value.directoryErrors.isEmpty())
      assertEquals(3, calls.get())
    } finally {
      vmScope.cancel()
    }
  }

  @Test
  fun partialLoadPublishesLastBatchAndOnlyRetriesMissingFaculty() = runBlocking {
    val vmScope = detachedScope(coroutineContext)
    val calls = ConcurrentLinkedQueue<Int>()
    val appContainer = container { request ->
      val id = request.url.parameters["facultyId"]?.toInt()
      if (id == null) {
        Response(200, faculties)
      } else {
        calls.add(id)
        if (id == 2 && calls.count { called -> called == 2 } == 1) {
          Response(200, "{}")
        } else {
          Response(200, """{"result":[{"Id":$id,"GroupName":"Г-$id"}]}""")
        }
      }
    }
    try {
      val viewModel = createSearch(vmScope, appContainer)
      viewModel.requests.loadDirectory(Catalog.GROUPS)!!.join()
      viewModel.finish()
      val partial = viewModel.uiState.value.directories.getValue(Catalog.GROUPS)
      assertEquals(setOf(1, 3, 4, 5), partial.map { entry -> entry.choice.id }.toSet())
      assertTrue(partial.all { entry -> entry.faculty == "И-${entry.choice.id}" })
      assertTrue(viewModel.requests.lastFailure(Catalog.GROUPS)?.cause is SerializationException)
      assertTrue(Catalog.GROUPS in viewModel.uiState.value.directoryErrors)
      viewModel.retry(ScheduleSearchCategory.GROUPS)
      viewModel.finish()
      assertEquals(listOf(1, 2, 2, 3, 4, 5), calls.sorted())
      assertEquals(5, viewModel.uiState.value.directories.getValue(Catalog.GROUPS).size)
      assertNull(viewModel.requests.lastFailure(Catalog.GROUPS))
      assertTrue(viewModel.uiState.value.directoryErrors.isEmpty())
      assertFalse(appContainer.directoryRepository.loadScheduleDirectory(Catalog.GROUPS))
    } finally {
      vmScope.cancel()
    }
  }

  @Test
  fun reopeningRecoversTeachersAndHonorsEmptyGroupsAndTtl() = runBlocking {
    val vmScope = detachedScope(coroutineContext)
    val secondScope = detachedScope(coroutineContext)
    val teachers = AtomicInteger()
    val institutes = AtomicInteger()
    val appContainer = container { request ->
      when (request.url.encodedPath.substringAfterLast('/')) {
        "teacherList" -> when (teachers.incrementAndGet()) {
          1, 3 -> Response(200, "{}")
          2 -> Response(200, """{"teacherList":[{"prepId":7,"fio":"Иванов"}]}""")
          else -> Response(200, """{"teacherList":[]}""")
        }

        "facultyList" -> {
          institutes.incrementAndGet()
          Response(200, """{"result":[]}""")
        }

        else -> error("Unexpected directory request")
      }
    }
    try {
      var viewModel = createSearch(vmScope, appContainer)
      assertEquals(0, teachers.get() + institutes.get())
      suspend fun reopen(target: SearchViewModel = viewModel) {
        target.closeSearch()
        target.openSearch()
        target.finish()
      }
      reopen()
      assertEquals(setOf(Catalog.TEACHERS), viewModel.uiState.value.directoryErrors.keys)
      assertTrue(viewModel.uiState.value.directories.getValue(Catalog.GROUPS).isEmpty())
      viewModel.updateQuery("Ива")
      reopen()
      assertEquals("Ива", viewModel.uiState.value.query)
      assertTrue(viewModel.uiState.value.directoryErrors.isEmpty())
      clock.advanceBy(23.hours)
      reopen()
      assertEquals(2, teachers.get())
      assertEquals(1, institutes.get())
      clock.advanceBy(1.hours)
      online = false
      // Simulate a fresh SearchViewModel reading cached directories offline.
      vmScope.cancel()
      viewModel = createSearch(secondScope, appContainer)
      reopen()
      assertEquals(2, teachers.get())
      assertEquals(
        7,
        viewModel.uiState.value.directories.getValue(Catalog.TEACHERS).single().choice.id,
      )
      online = true
      viewModel.refreshVisibleDirectories()
      viewModel.finish()
      assertEquals(3, teachers.get())
      assertTrue(Catalog.TEACHERS in viewModel.uiState.value.directoryErrors)
      assertEquals(
        7,
        viewModel.uiState.value.directories.getValue(Catalog.TEACHERS).single().choice.id,
      )
      reopen()
      assertTrue(viewModel.uiState.value.directories.getValue(Catalog.TEACHERS).isEmpty())
      assertTrue(viewModel.uiState.value.directoryErrors.isEmpty())
      assertEquals(4, teachers.get())
      assertEquals(2, institutes.get())
    } finally {
      vmScope.cancel()
      secondScope.cancel()
    }
  }

  @Test
  fun restoredSessionOnlyRefreshesVisibleSearch() = runBlocking {
    val vmScope = detachedScope(coroutineContext)
    val calls = AtomicInteger()
    val appContainer = container {
      calls.incrementAndGet()
      Response(200, """{"teacherList":[],"result":[]}""")
    }
    try {
      val viewModel = createSearch(vmScope, appContainer)
      appContainer.authRepository.session = account.withPasswordRejected()
      yield()
      viewModel.openSearch()
      viewModel.finish()
      assertEquals(0, calls.get())
      viewModel.closeSearch()
      appContainer.authRepository.session = account
      yield()
      viewModel.refreshVisibleDirectories()
      viewModel.finish()
      assertEquals(0, calls.get())
      viewModel.openSearch()
      viewModel.finish()
      assertEquals(2, calls.get())
      assertTrue(viewModel.uiState.value.directoryErrors.isEmpty())
    } finally {
      vmScope.cancel()
    }
  }

  @Test
  fun signedOutAccountCannotPublishLateFailure() = runBlocking {
    val vmScope = detachedScope(coroutineContext)
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val appContainer = container {
      entered.complete(Unit)
      release.await()
      Response(200, """{"teacherList":[{"prepId":1,"fio":"Старый"}]}""")
    }
    try {
      val viewModel = createSearch(vmScope, appContainer)
      val job = viewModel.requests.loadDirectory(Catalog.TEACHERS)!!
      entered.await()
      appContainer.authRepository.session = null
      yield()
      release.complete(Unit)
      job.join()
      viewModel.finish()
      assertTrue(viewModel.uiState.value.directories.isEmpty())
      assertTrue(viewModel.uiState.value.directoryLoading.isEmpty())
      assertTrue(viewModel.uiState.value.directoryErrors.isEmpty())
    } finally {
      vmScope.cancel()
    }
  }

  @Test
  fun forbiddenStopsBeforeNextFacultyBatch() = runBlocking {
    val ids = ConcurrentLinkedQueue<Int>()
    val appContainer = container { request ->
      val id = request.url.parameters["facultyId"]?.toInt()
      if (id == null) {
        Response(200, faculties)
      } else {
        ids.add(id)
        Response(403, "{}")
      }
    }
    val error = runCatching {
      appContainer.directoryRepository.loadScheduleDirectory(Catalog.GROUPS)
    }.exceptionOrNull()
    assertTrue(error is EiosError)
    assertTrue(ids.isNotEmpty() && ids.all { id -> id <= 3 })
  }

  @Test
  fun rateLimitBlocksFurtherDirectoryRequests() = runBlocking {
    val calls = AtomicInteger()
    val appContainer = container {
      calls.incrementAndGet()
      Response(429, "{}", retryAfter = "900")
    }
    assertTrue(
      runCatching {
        appContainer.directoryRepository.loadScheduleDirectory(Catalog.GROUPS)
      }.isFailure,
    )
    val failure = runCatching {
      appContainer.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS)
    }.exceptionOrNull()
    assertTrue(failure is NetworkPaused)
    assertEquals(1, calls.get())
  }

  @Test
  fun tabsAndRepeatedLoadShareJobAndCancellationReleasesIt() = runBlocking {
    val vmScope = detachedScope(coroutineContext)
    val entered = CompletableDeferred<Unit>()
    val calls = AtomicInteger()
    val appContainer = container {
      calls.incrementAndGet()
      entered.complete(Unit)
      awaitCancellation()
    }
    try {
      val viewModel = createSearch(vmScope, appContainer)
      val job = viewModel.requests.loadDirectory(Catalog.TEACHERS)!!
      entered.await()
      viewModel.updateCategory(ScheduleSearchCategory.GROUPS)
      viewModel.updateCategory(ScheduleSearchCategory.TEACHERS)
      viewModel.closeSearch()
      assertSame(job, viewModel.requests.loadDirectory(Catalog.TEACHERS))
      job.cancelAndJoin()
      viewModel.finish()
      assertEquals(1, calls.get())
      assertTrue(viewModel.requests.activeRequests().isEmpty())
      assertTrue(viewModel.uiState.value.directoryLoading.isEmpty())
      assertTrue(viewModel.uiState.value.directoryErrors.isEmpty())
    } finally {
      vmScope.cancel()
    }
  }

  @Test
  fun cancelledParentNeverStartsOrLeavesLoading() = runBlocking {
    val appContainer = container { error("No request expected") }
    val cancelledScope = CoroutineScope(Job().apply { cancel() })
    val viewModel = createSearch(cancelledScope, appContainer)
    val job = viewModel.requests.loadDirectory(Catalog.TEACHERS)!!
    job.join()
    assertTrue(job.isCancelled)
    assertTrue(viewModel.requests.activeRequests().isEmpty())
    assertTrue(viewModel.uiState.value.directoryLoading.isEmpty())
  }

  @Test
  fun accountChangeRejectsLatePublicationAndOldCleanup() = runBlocking {
    val vmScope = detachedScope(coroutineContext)
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val calls = AtomicInteger()
    val appContainer = container {
      if (calls.incrementAndGet() == 1) {
        entered.complete(Unit)
        release.await()
      }
      Response(200, """{"teacherList":[{"prepId":7,"fio":"Иванов"}]}""")
    }
    try {
      val viewModel = createSearch(vmScope, appContainer)
      val old = viewModel.requests.loadDirectory(Catalog.TEACHERS)!!
      entered.await()
      viewModel.awaitUi { Catalog.TEACHERS in it.directoryLoading }
      viewModel.requests.cancelIf { true }
      viewModel.awaitUi { it.directoryLoading.isEmpty() }
      appContainer.authRepository.session =
        Session("second", "next", null, null, accountType = AccountType.STUDENT)
      yield()
      val replacement = viewModel.requests.loadDirectory(Catalog.TEACHERS)!!
      release.complete(Unit)
      old.join()
      replacement.join()
      viewModel.finish()
      assertTrue(old.isCancelled)
      assertEquals(2, calls.get())
      assertTrue(viewModel.uiState.value.directoryErrors.isEmpty())
      assertTrue(viewModel.uiState.value.directoryLoading.isEmpty())
      assertEquals(
        7,
        viewModel.uiState.value.directories.getValue(Catalog.TEACHERS).single().choice.id,
      )
    } finally {
      vmScope.cancel()
    }
  }
}
