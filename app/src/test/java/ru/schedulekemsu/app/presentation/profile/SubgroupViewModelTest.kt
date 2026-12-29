package ru.schedulekemsu.app.presentation.profile

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.Lesson
import ru.schedulekemsu.app.LessonAudience
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.ScheduleDay
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleNavigationTarget
import ru.schedulekemsu.app.ScheduleSnapshot
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.data.settings.SettingsStorage
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.presentation.schedule.external.ExternalScheduleViewModel
import ru.schedulekemsu.app.presentation.schedule.own.OwnScheduleViewModel
import ru.schedulekemsu.app.presentation.session.AppSessionViewModel
import ru.schedulekemsu.app.reply

internal class SubgroupViewModelTest : EiosApiTestSupport() {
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
      val model = ViewModelProvider(store, container.subgroupViewModelFactory)[
        SubgroupViewModel::class.java,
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
      val factory = container.externalScheduleViewModelFactory(
        ScheduleNavigationTarget(personalGroupWithSubgroups(anchorMonday).choice, anchorMonday, 1L),
        checkNotNull(container.authRepository.currentAccount()),
        SavedStateHandle(),
      )
      val external = ViewModelProvider(store, factory)[ExternalScheduleViewModel::class.java]
      external.activate()

      assertEquals(SubgroupUiState(), model.uiState.value)
      val collection = launch { model.uiState.collect {} }
      try {
        val ready = model.awaitState { state ->
          state.groups.any { table -> table.id == GROUP_ID }
        }
        assertEquals(
          mapOf(101 to "1 подгруппа", 102 to "2 подгруппа"),
          ready.groups.single().names,
        )

        model.selectSubgroup(checkNotNull(ready.account), GROUP_ID, 102)
        val saved = model.awaitState { state ->
          state.savedSubgroups[GROUP_ID] == 102 && state.subgroupWrites.isEmpty()
        }
        assertEquals("Выбор подгруппы сохранён.", saved.subgroupMessage)

        val reflectedSchedule = withTimeout(5_000L) {
          scheduleModel.uiState.map { it.schedule }.first { state ->
            state.savedSubgroups[GROUP_ID] == 102
          }
        }
        assertEquals(102, reflectedSchedule.savedSubgroups[GROUP_ID])
        val reflectedVisit = withTimeout(5_000L) {
          external.uiState.first { it.schedule.savedSubgroups[GROUP_ID] == 102 }
        }
        assertEquals(102, reflectedVisit.schedule.savedSubgroups[GROUP_ID])
        assertEquals(mapOf(GROUP_ID to 102), storage.byLogin["student-subgroup"])
        assertEquals(1, storage.reads.get())

        model.selectSubgroup(checkNotNull(ready.account), GROUP_ID, null)
        val clearedSchedule = withTimeout(5_000L) {
          scheduleModel.uiState.map {
            it.schedule
          }.first { state -> GROUP_ID !in state.savedSubgroups }
        }
        assertNull(clearedSchedule.savedSubgroups[GROUP_ID])
        withTimeout(5_000L) {
          external.uiState.first { GROUP_ID !in it.schedule.savedSubgroups }
        }
        val cleared = model.awaitState {
          GROUP_ID !in it.savedSubgroups && it.subgroupWrites.isEmpty()
        }
        assertNull(cleared.savedSubgroups[GROUP_ID])
      } finally {
        collection.cancel()
      }
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun acceptedWriteSurvivesClosingBlockAndFailurePreservesSelection() = runBlocking {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val calls = AtomicInteger()
    val storage = InMemorySettingsStorage {
      if (calls.incrementAndGet() > 1) throw IOException("write failed")
      entered.complete(Unit)
      release.await()
    }
    val api = testApi(coordinator = testCoordinator(FakeNetworkClock(FIXED_NOW_MILLIS))) {
      it.reply(404, "{}")
    }
    val container = createContainer(api, settingsStorage = storage)
    val store = ViewModelStore()
    try {
      container.authRepository.session = studentSession("a")
      container.cacheStore.seedLocalCache(
        listOf(personalGroupWithSubgroups(mondayOf(kemerovoDay(FIXED_NOW_MILLIS)))),
        LocalAcademicCalendar(null, emptyMap()),
      )
      val model = ViewModelProvider(
        store,
        container.subgroupViewModelFactory
      )[SubgroupViewModel::class.java]
      assertEquals(SubgroupUiState(), model.uiState.value)
      val block = launch { model.uiState.collect {} }
      val ready = model.awaitState { it.groups.isNotEmpty() }
      assertEquals(listOf(null, 101, 102), ready.groups.single().options)
      model.selectSubgroup(checkNotNull(ready.account), GROUP_ID, 999)
      model.selectSubgroup(checkNotNull(ready.account), GROUP_ID, 101)
      withTimeout(5_000L) { entered.await() }
      model.awaitState { GROUP_ID in it.subgroupWrites }
      model.selectSubgroup(checkNotNull(ready.account), GROUP_ID, 102)
      block.cancelAndJoin()
      release.complete(Unit)
      withTimeout(5_000L) {
        container.settingsRepository.selectedSubgroups.first {
          it[GROUP_ID] == 101
        }
      }
      assertEquals(1, calls.get())
      assertEquals(0, storage.reads.get())
      val reopened = launch { model.uiState.collect {} }
      try {
        model.awaitState { it.savedSubgroups[GROUP_ID] == 101 && it.subgroupWrites.isEmpty() }
        model.selectSubgroup(checkNotNull(ready.account), GROUP_ID, 102)
        val failed = model.awaitState { it.subgroupMessage?.startsWith("Не удалось") == true }
        assertEquals(101, failed.savedSubgroups[GROUP_ID])
        assertTrue(failed.subgroupWrites.isEmpty())
        container.authRepository.session = studentSession("a")
        val next = container.authRepository.currentAccount()
        val reset = model.awaitState { it.account == next }
        assertTrue(reset.groups.isEmpty())
        assertTrue(reset.savedSubgroups.isEmpty())
        assertNull(reset.subgroupMessage)
        container.authRepository.logout()
        assertEquals(SubgroupUiState(), model.awaitState { it.account == null })
      } finally {
        reopened.cancel()
      }
    } finally {
      release.complete(Unit)
      store.clear()
      container.close()
    }
  }

  @Test
  fun parallelGroupsKeepBothChoicesAndLateWriteCannotPublishToAnotherStudent() = runBlocking {
    val first = CompletableDeferred<Unit>()
    val resumeFirst = CompletableDeferred<Unit>()
    val last = CompletableDeferred<Unit>()
    val resumeLast = CompletableDeferred<Unit>()
    val calls = AtomicInteger()
    val storage = InMemorySettingsStorage {
      when (calls.incrementAndGet()) {
        1 -> {
          first.complete(Unit)
          resumeFirst.await()
        }

        3 -> {
          last.complete(Unit)
          resumeLast.await()
        }

        else -> Unit
      }
    }
    val api = testApi(coordinator = testCoordinator(FakeNetworkClock(FIXED_NOW_MILLIS))) {
      it.reply(404, "{}")
    }
    val container = createContainer(api, settingsStorage = storage)
    val store = ViewModelStore()
    try {
      val auth = container.authRepository
      auth.session = studentSession("a")
      val owner = checkNotNull(auth.currentAccount())
      val day = mondayOf(kemerovoDay(FIXED_NOW_MILLIS))
      val groups = listOf(personalGroupWithSubgroups(day), personalGroupWithSubgroups(day, 43))
      val calendar = LocalAcademicCalendar(null, emptyMap())
      container.cacheStore.seedLocalCache(groups, calendar)
      val model = ViewModelProvider(
        store,
        container.subgroupViewModelFactory
      )[SubgroupViewModel::class.java]
      val block = launch { model.uiState.collect {} }
      try {
        model.awaitState { it.groups.size == 2 }
        model.selectSubgroup(owner, GROUP_ID, 101)
        withTimeout(5_000L) { first.await() }
        model.selectSubgroup(owner, 43, 102)
        model.awaitState { it.subgroupWrites == setOf(GROUP_ID, 43) }
        resumeFirst.complete(Unit)
        val saved = model.awaitState { it.savedSubgroups.size == 2 && it.subgroupWrites.isEmpty() }
        assertEquals(mapOf(GROUP_ID to 101, 43 to 102), saved.savedSubgroups)
        model.selectSubgroup(owner, GROUP_ID, null)
        withTimeout(5_000L) { last.await() }
        auth.session = studentSession("b")
        val next = checkNotNull(auth.currentAccount())
        container.cacheStore.seedLocalCache(groups, calendar)
        model.awaitState { it.account == next && it.groups.size == 2 }
        model.selectSubgroup(owner, GROUP_ID, 102)
        resumeLast.complete(Unit)
        withTimeout(5_000L) { container.cacheStore.withStorageLock { Unit } }
        assertEquals(3, calls.get())
        assertTrue(model.uiState.value.savedSubgroups.isEmpty())
        assertTrue(model.uiState.value.subgroupWrites.isEmpty())
        assertNull(model.uiState.value.subgroupMessage)
        assertTrue(container.settingsRepository.selectedSubgroups.value.isEmpty())
      } finally {
        block.cancel()
      }
    } finally {
      resumeFirst.complete(Unit)
      resumeLast.complete(Unit)
      store.clear()
      container.close()
    }
  }

  private suspend fun SubgroupViewModel.awaitState(
    predicate: (SubgroupUiState) -> Boolean,
  ): SubgroupUiState = withTimeout(5_000L) {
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

  private fun personalGroupWithSubgroups(anchorMonday: Int, id: Int = GROUP_ID): TimeTable {
    val snapshot = ScheduleSnapshot(
      id = id,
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
      readStoredSession = readStoredSession,
      containerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
      viewModelScopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Default) },
    )
  }

  private companion object {
    const val GROUP_ID = 42
    const val FIXED_NOW_MILLIS = 1_796_363_400_000L
  }
}

internal class InMemorySettingsStorage(private val beforeWrite: suspend () -> Unit = {},) :
  SettingsStorage {
  val byLogin = ConcurrentHashMap<String, Map<Int, Int>>()

  val reads = AtomicInteger()

  override suspend fun selectedSubgroups(login: String): Map<Int, Int> {
    reads.incrementAndGet()
    return byLogin[login].orEmpty()
  }

  override suspend fun setSelectedSubgroup(
    login: String,
    groupId: Int,
    subgroupId: Int?,
  ): Map<Int, Int> {
    beforeWrite()
    val updated = byLogin[login].orEmpty().let { existing ->
      if (subgroupId == null) existing - groupId else existing + (groupId to subgroupId)
    }
    byLogin[login] = updated
    return updated
  }

  override suspend fun cacheUsage(login: String): CacheUsage = CacheUsage(0L, 0L, 0L, 0L)

  override suspend fun clearCachedData(login: String) = Unit
}
