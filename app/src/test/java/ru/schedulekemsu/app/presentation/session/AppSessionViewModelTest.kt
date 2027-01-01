package ru.schedulekemsu.app.presentation.session

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AuthStorageUnavailable
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.LocalAcademicCalendar
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleSnapshot
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.data.network.StaticNetworkStatusProvider
import ru.schedulekemsu.app.data.settings.SettingsStorage
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.operation.ManualScheduleAction
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleAdmission
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleDestination
import ru.schedulekemsu.app.presentation.schedule.own.OwnScheduleViewModel

internal class AppSessionViewModelTest : EiosApiTestSupport() {
  private fun student(login: String = "A") =
    Session(login, "a", "r", null, accountType = AccountType.STUDENT)

  private fun scenario(
    read: suspend () -> Session? = { student() },
    clear: suspend () -> Unit = {},
    subgroups: suspend (String) -> Map<Int, Int> = { emptyMap() },
    check: suspend (AppContainer, ViewModelStore, AppSessionViewModel) -> Unit,
  ) = runBlocking {
    val policy = NetworkPolicy()
    val clock = FakeNetworkClock(1_000_000L)
    val container = AppContainer(
      policy,
      clock,
      NetworkCoordinator(policy, clock, jitter = { 0 }),
      StaticNetworkStatusProvider(ScheduleConnection(online = false)),
      testApi { error("Offline session startup must not request the network") },
      readStoredSession = read,
      clearAccountStorage = clear,
      settingsStorage = object : SettingsStorage {
        override suspend fun selectedSubgroups(login: String) = subgroups(login)

        override suspend fun setSelectedSubgroup(login: String, groupId: Int, subgroupId: Int?) =
          error("Unexpected write")

        override suspend fun cacheUsage(login: String): CacheUsage = error("Unexpected measurement")

        override suspend fun clearCachedData(login: String) = Unit
      },
      viewModelScopeFactory = { CoroutineScope(SupervisorJob() + Dispatchers.Unconfined) },
    )
    val store = ViewModelStore()
    try {
      val shell = ViewModelProvider(
        store,
        container.appSessionViewModelFactory
      )[AppSessionViewModel::class.java]
      withTimeout(5_000) { check(container, store, shell) }
    } finally {
      store.clear()
      container.close()
    }
  }

  @Test
  fun emptyStartupReadsOnlyOnceAndNeverAdmitsWork() {
    var reads = 0
    scenario(read = {
      reads++
      null
    }) { graph, store, shell ->
      val state = shell.appState.first { it.ready }
      assertFalse(state.hasSession)
      assertFalse(state.authStorageUnavailable)
      assertSame(
        shell,
        ViewModelProvider(store, graph.appSessionViewModelFactory)[AppSessionViewModel::class.java]
      )
      ViewModelProvider(
        store,
        graph.ownScheduleViewModelFactory
      )[OwnScheduleViewModel::class.java].onScreenStarted()
      assertEquals(1, reads)
      assertEquals(ScheduleAdmission.Closed, graph.scheduleOperations.admission.value)
    }
  }

  @Test
  fun unavailableSessionReadRetriesOnlyOnRequest() {
    var reads = 0
    scenario(read = {
      if (++reads == 1) {
        throw AuthStorageUnavailable()
      }
      student()
    }) { graph, _, shell ->
      assertTrue(shell.appState.first { it.ready }.authStorageUnavailable)
      assertEquals(ScheduleAdmission.Closed, graph.scheduleOperations.admission.value)
      shell.retrySessionRestore()
      assertTrue(shell.appState.first { it.hasSession }.preparingSchedule)
      assertEquals(2, reads)
    }
  }

  @Test
  fun failedLocalPreparationRetriesWithoutRereadingCredentials() {
    var reads = 0
    var selections = 0
    scenario(
      read = {
        reads++
        student()
      },
      subgroups = {
        if (++selections == 1) {
          throw AuthStorageUnavailable()
        }
        mapOf(42 to 101)
      }
    ) { graph, store, shell ->
      val schedule = ViewModelProvider(
        store,
        graph.ownScheduleViewModelFactory
      )[OwnScheduleViewModel::class.java]
      schedule.onScreenStarted()
      assertTrue(shell.appState.first { it.ready }.authStorageUnavailable)
      assertFalse(schedule.uiState.value.schedule.hasSession)
      assertEquals(ScheduleAdmission.Closed, graph.scheduleOperations.admission.value)
      shell.retrySessionRestore()
      val restored = schedule.uiState.map { it.schedule }.first {
        it.hasSession &&
          it.savedSubgroups[42] == 101
      }
      assertTrue(restored.offline)
      assertEquals(1, reads)
      assertEquals(2, selections)
      val snapshot =
        ScheduleSnapshot(
          42,
          "Group",
          ScheduleKind.GROUP,
          null,
          JsonObject(emptyMap()),
          "",
          personal = true
        )
      val table = TimeTable(snapshot, emptyList())
      graph.cacheStore.seedLocalCache(listOf(table), LocalAcademicCalendar(null, emptyMap()))
      shell.appState.first { it.hasSession && !it.preparingSchedule }
      schedule.onScreenStopped()
      schedule.onScreenStarted()
      val offline = schedule.uiState.map { it.schedule }.first { it.visibleSchedule == table }
      assertTrue(offline.offline)
      val account = checkNotNull(shell.appState.value.account)
      val target = ScheduleDestination(Any(), account, ScheduleSection.OWN, null, null, 1)
      assertTrue(graph.scheduleOperations.defer(ManualScheduleAction(target, null, 1)))
      graph.settingsRepository.clearCachedData(account.login)
      assertNull(graph.scheduleOperations.take(target))
      assertFalse(shell.appState.value.preparingSchedule)
    }
  }

  @Test
  fun lateStoredAccountCannotReplaceNewLogin() {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    scenario(read = {
      entered.complete(Unit)
      release.await()
      student()
    }) { graph, _, shell ->
      entered.await()
      graph.authRepository.session = student("B")
      val owner = graph.authRepository.currentAccount()
      release.complete(Unit)
      assertEquals(owner, shell.appState.first { it.ready }.account)
      assertEquals(owner, graph.authRepository.currentAccount())
    }
  }

  @Test
  fun studentRefinementKeepsAdmissionAndDoesNotRereadSubgroups() {
    var selections = 0
    scenario(
      read = { Session("A", "a", "r", null) },
      subgroups = {
        selections++
        mapOf(42 to 101)
      }
    ) { graph, _, shell ->
      val before = checkNotNull(shell.appState.first { it.hasSession }.account)
      val access = graph.scheduleOperations.admission.value
      graph.sessionManager.recognizeStudent(before)
      val student = shell.appState.first { it.account?.role == AccountType.STUDENT }
      assertTrue(before.matchesScheduleAccount(student.account))
      assertSame(access, graph.scheduleOperations.admission.value)
      assertEquals(1, selections)
    }
  }

  @Test
  fun lateSubgroupsCannotPrepareAnotherGeneration() {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    scenario(subgroups = { login ->
      if (login == "A" && !entered.isCompleted) {
        entered.complete(Unit)
        release.await()
        mapOf(42 to 101)
      } else {
        mapOf(42 to 202)
      }
    }) { graph, _, shell ->
      entered.await()
      assertFalse(shell.appState.value.ready)
      assertEquals(ScheduleAdmission.Closed, graph.scheduleOperations.admission.value)
      val first = checkNotNull(graph.authRepository.currentAccount())
      graph.authRepository.session = student()
      release.complete(Unit)
      val next = checkNotNull(shell.appState.first { it.hasSession }.account)
      assertNotEquals(first.sessionGeneration, next.sessionGeneration)
      assertEquals(mapOf(42 to 202), graph.settingsRepository.selectedSubgroups.value)
      graph.authRepository.session = student("B")
      val other = shell.appState.first { it.account?.login == "B" }
      assertTrue(other.preparingSchedule)
      val access = graph.scheduleOperations.admission.value as ScheduleAdmission.Prepared
      assertEquals(other.account, access.account)
    }
  }

  @Test
  fun logoutCancelsReadBeforeStorageCleanup() {
    val entered = CompletableDeferred<Unit>()
    val stopped = CompletableDeferred<Unit>()
    scenario(
      read = {
        entered.complete(Unit)
        try {
          awaitCancellation()
        } finally {
          stopped.complete(Unit)
        }
      },
      clear = { assertTrue(stopped.isCompleted) }
    ) { graph, _, shell ->
      entered.await()
      shell.logout()
      shell.appState.first { it.ready && !it.logoutPending }
      assertTrue(stopped.isCompleted)
      assertNull(graph.authRepository.currentAccount())
      assertEquals(ScheduleAdmission.Closed, graph.scheduleOperations.admission.value)
    }
  }

  @Test
  fun logoutRevokesPendingBeforeCleanupAndRetriesWithoutSession() {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    var clears = 0
    scenario(clear = {
      if (++clears == 1) {
        entered.complete(Unit)
        release.await()
        throw AuthStorageUnavailable()
      }
    }) { graph, _, shell ->
      val account = checkNotNull(shell.appState.first { it.hasSession }.account)
      val target = ScheduleDestination(Any(), account, ScheduleSection.OWN, null, null, 1)
      val action = ManualScheduleAction(target, null, 1)
      val operations = graph.scheduleOperations
      assertTrue(operations.defer(action))
      shell.logout()
      entered.await()
      shell.logout()
      assertTrue(shell.appState.value.logoutPending)
      assertFalse(shell.appState.value.hasSession)
      assertNull(operations.take(target))
      assertFalse(operations.defer(action))
      assertEquals(1, clears)
      release.complete(Unit)
      val failed = shell.appState.first { it.logoutPending && !it.sessionBusy }
      assertFalse(failed.sessionMessage.isNullOrEmpty())
      assertNull(graph.authRepository.currentAccount())
      shell.logout()
      shell.appState.first { it.ready && !it.logoutPending }
      assertEquals(2, clears)
    }
  }

  @Test
  fun concurrentRetrySessionRestoreRunsOnceAndLogoutIsNotClobberedByInFlightPrepare() {
    // Part 1: Concurrent retrySessionRestore calls must start only one restore attempt.
    val retryEntered = CompletableDeferred<Unit>()
    val retryRelease = CompletableDeferred<Unit>()
    val readCalls = AtomicInteger()
    scenario(read = {
      when (readCalls.incrementAndGet()) {
        1 -> throw AuthStorageUnavailable()

        else -> {
          retryEntered.complete(Unit)
          retryRelease.await()
          student("A")
        }
      }
    }) { _, _, shell ->
      val failed = shell.appState.first {
        it.ready && it.authStorageUnavailable && !it.sessionBusy
      }
      assertTrue(failed.authStorageUnavailable)

      val barrier = CyclicBarrier(2)
      coroutineScope {
        val first = async(Dispatchers.Default) {
          barrier.await()
          shell.retrySessionRestore()
        }
        val second = async(Dispatchers.Default) {
          barrier.await()
          shell.retrySessionRestore()
        }
        awaitAll(first, second)
      }
      withTimeout(5_000L) { retryEntered.await() }
      retryRelease.complete(Unit)
      val restored = shell.appState.first { it.hasSession && !it.sessionBusy }
      assertEquals("A", restored.account?.login)
      assertEquals(2, readCalls.get())
    }

    // Part 2: Logout started while prepare() is reading subgroups must stay logoutPending.
    val subgroupsEntered = CompletableDeferred<Unit>()
    val subgroupsRelease = CompletableDeferred<Unit>()
    val clearEntered = CompletableDeferred<Unit>()
    val clearRelease = CompletableDeferred<Unit>()
    scenario(
      read = { null },
      subgroups = {
        withContext(NonCancellable) {
          subgroupsEntered.complete(Unit)
          subgroupsRelease.await()
        }
        mapOf(42 to 101)
      },
      clear = {
        clearEntered.complete(Unit)
        clearRelease.await()
      },
    ) { graph, _, shell ->
      shell.appState.first { it.ready && !it.hasSession }
      graph.authRepository.session = student("A")
      withTimeout(5_000L) { subgroupsEntered.await() }

      shell.logout()
      shell.appState.first { it.logoutPending && it.sessionBusy }
      subgroupsRelease.complete(Unit)
      withTimeout(5_000L) { clearEntered.await() }
      assertTrue(shell.appState.value.logoutPending)
      clearRelease.complete(Unit)

      val signedOut = shell.appState.first { it.ready && !it.logoutPending && !it.hasSession }
      assertFalse(signedOut.hasSession)
      assertNull(graph.authRepository.currentAccount())
    }
  }
}
