package ru.schedulekemsu.app.presentation.schedule.external

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosAuthPhase
import ru.schedulekemsu.app.EiosRecoveryCodeRequired
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleNavigationRequest
import ru.schedulekemsu.app.ScheduleNavigationTarget
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.awaitScheduleResult
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.NetworkStatusProvider
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.external.ExternalScheduleRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayActions
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlot
import ru.schedulekemsu.app.presentation.schedule.ScheduleUiState
import ru.schedulekemsu.app.presentation.schedule.ScheduleVisit
import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
import ru.schedulekemsu.app.presentation.schedule.loading.readOpeningCache
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleAdmission
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleOperations
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleTask
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleWork
import ru.schedulekemsu.app.presentation.schedule.withOpenedSchedule
import ru.schedulekemsu.app.sanitizeRouteDay

internal const val EXTERNAL_DAY = "external.selectedDay"

internal data class ExternalScheduleUiState(val schedule: ScheduleUiState, val active: Boolean)

/** One instance per navigation entry. Only the epoch day is saved by this owner. */
internal class ExternalScheduleViewModel(
  val target: ScheduleNavigationTarget,
  private val accountOwner: AccountIdentity,
  private val savedState: SavedStateHandle,
  private val scheduleOperations: ScheduleOperations,
  private val authRepository: AuthRepository,
  private val externalScheduleRepository: ExternalScheduleRepository,
  private val cacheStore: ScheduleCacheStore,
  directoryRepository: DirectoryRepository,
  settingsRepository: SettingsRepository,
  networkStatus: NetworkStatusProvider,
  private val accountStorageContextProvider: () -> CoroutineContext,
  diagnosticLog: (String) -> Unit,
  scope: CoroutineScope?,
) : ViewModel(scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) {
  private val connections = networkStatus.connections
    .stateIn(viewModelScope, SharingStarted.Eagerly, networkStatus.current())
  private val active = MutableStateFlow(false)
  private val screen = MutableStateFlow(ScheduleUiState())
  private val loads = ScheduleLoadState(screen, scheduleOperations)
  private var warmedVisitId: Long? = null
  private var cacheGeneration: Long? = null
  private var needsOpen = true
  private val navigationRequestChannel =
    Channel<Pair<Long, ScheduleNavigationRequest>>(Channel.BUFFERED)
  val navigationRequests = navigationRequestChannel.receiveAsFlow()
    .mapNotNull { (generation, request) ->
      request.takeIf {
        active.value &&
          authRepository.currentAccount()?.sessionGeneration == generation
      }
    }

  val uiState = combine(
    screen,
    active,
    authRepository.authorization,
    settingsRepository.selectedSubgroups
  ) {
      current,
      visible,
      authorization,
      subgroups
    ->
    ExternalScheduleUiState(
      current.copy(
        authorization = authorization,
        savedSubgroups = if (current.hasSession) subgroups else emptyMap()
      ),
      visible && current.hasSession,
    )
  }.stateIn(viewModelScope, SharingStarted.Eagerly, ExternalScheduleUiState(screen.value, false))

  val dayActions = ScheduleDayActions(
    scope = viewModelScope,
    loads = loads,
    authRepository = authRepository,
    cacheStore = cacheStore,
    directoryRepository = directoryRepository,
    externalScheduleRepository = externalScheduleRepository,
    online = { connections.value.online },
    accountStorageContextProvider = accountStorageContextProvider,
    retryInitialSchedule = ::retry,
    warmOpenedSemester = ::warmOpenedSemester,
    refreshCalendar = { account, current ->
      try {
        cacheStore.refreshLocalCalendar {
          current() &&
            account.matchesScheduleAccount(authRepository.currentAccount())
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        // Keep the last known calendar.
      }
    },
    navigate = { generation, request ->
      if (active.value) {
        navigationRequestChannel.trySend(generation to request)
      }
    },
    diagnosticLog = diagnosticLog,
  )

  init {
    require(
      target.visitId > 0 && target.choice.kind in setOf(ScheduleKind.GROUP, ScheduleKind.TEACHER)
    )
    viewModelScope.launch {
      uiState.collect { visit ->
        val state = visit.schedule
        if (visit.active && state.visibleSchedule?.snapshot?.personal == false &&
          state.openingSchedules.isEmpty() && state.isDayCovered(state.selectedDay)
        ) {
          warmOpenedSemester(target.choice, state.selectedDay)
        }
      }
    }
    viewModelScope.launch {
      combine(scheduleOperations.admission, authRepository.state, connections, ::Triple)
        .collect { (access, auth, connection) ->
          val account = auth.account
          if (account == null || !accountOwner.matchesScheduleAccount(account) ||
            access !is ScheduleAdmission.Prepared || !access.account.matchesScheduleAccount(
              account
            ) ||
            access != scheduleOperations.admission.value ||
            account != authRepository.currentAccount()
          ) {
            loads.cancelAll()
            screen.value = ScheduleUiState()
            needsOpen = true
            warmedVisitId = null
            return@collect
          }
          if (cacheGeneration != access.generation || !screen.value.hasSession) {
            cacheGeneration = access.generation
            needsOpen = true
            warmedVisitId = null
            install(account)
          }
          screen.update {
            val current = it.withAccount(account)
            if (current.offline && connection.online) {
              current.copy(offline = false, dayMessages = emptyMap(), dayLoadFailures = emptySet())
            } else {
              current.copy(offline = !connection.online)
            }
          }
          if (active.value) activate()
        }
    }
  }

  private fun install(account: AccountIdentity) {
    val cache = cacheStore.localCache.value.takeIf {
      it.owner?.matchesScheduleAccount(account) ==
        true
    }
    val day = selectedDay
    savedState[EXTERNAL_DAY] = day
    screen.value = ScheduleUiState(
      hasSession = true,
      account = account,
      saved = cache?.schedules.orEmpty(),
      academicPeriod = cache?.academicPeriod,
      observedWeeks = cache?.observedWeeks.orEmpty(),
      offline = !connections.value.online,
    ).withOpenedSchedule(
      target.choice,
      cache?.scheduleFor(target.choice.key),
      ScheduleVisit(target.visitId, day)
    )
  }

  val selectedDay: Int
    get() = sanitizeRouteDay(savedState[EXTERNAL_DAY]) ?: target.day ?: kemerovoDay()

  fun activate() {
    active.value = true
    if (needsOpen && screen.value.hasSession) {
      needsOpen = false
      readOpenedSchedule(target.choice)
    }
    if (authRepository.authorization.value.phase != EiosAuthPhase.READY) return
    val destination = loads.destination() ?: return
    val action = scheduleOperations.take(destination) ?: return
    dayActions.refreshVisibleSchedule(action.requestedDay, action.slot == ScheduleRefreshSlot.DAY)
  }

  fun cover(search: Boolean) {
    active.value = false
    dayActions.cancelParticipantLookup()
    while (navigationRequestChannel.tryReceive().isSuccess) {
      /* Drop events from the hidden source. */
    }
    if (search) scheduleOperations.discard(loads.owner) else cancelVisible()
  }

  private fun cancelVisible() {
    if (screen.value.openingSchedules.isNotEmpty()) needsOpen = true
    if (scheduleOperations.active(loads.owner).any { it.task == ScheduleTask.WARM }) {
      warmedVisitId = null
    }
    loads.cancelVisible()
  }

  override fun onCleared() {
    active.value = false
    loads.cancelAll()
    navigationRequestChannel.close()
    super.onCleared()
  }

  fun selectDay(day: Int) {
    if (!active.value || !screen.value.hasSession || screen.value.selectedDay == day) return
    cancelVisible()
    savedState[EXTERNAL_DAY] = day
    screen.update { it.withScheduleVisitDay(target.visitId, day) }
    if (needsOpen) activate()
  }

  fun showRecoveryNotice(message: String) {
    if (active.value && screen.value.hasSession) screen.update { it.copy(message = message) }
  }

  fun retry() {
    if (active.value && screen.value.hasSession) {
      dayActions.refreshVisibleSchedule(screen.value.selectedDay, false)
    }
  }

  private fun hasActiveScheduleRefresh(key: Pair<ScheduleKind, Int>): Boolean =
    scheduleOperations.active(loads.owner).any { it.target?.key == key }

  private suspend fun persistSchedules(
    fresh: List<TimeTable>,
    stillCurrent: () -> Boolean = { true },
  ): List<TimeTable> = cacheStore.persistSchedules(
    fresh = fresh,
    stillCurrent = stillCurrent,
    canWrite = { !screen.value.logoutPending && !screen.value.cacheClearing },
  )

  private fun isOpening(key: Pair<ScheduleKind, Int>): Boolean =
    scheduleOperations.active(loads.owner).any {
      (it.task == ScheduleTask.OPEN || it.task == ScheduleTask.WARM) && it.destination?.key == key
    }

  private fun readOpenedSchedule(choice: Choice) {
    val key = choice.key
    if (isOpening(key) || hasActiveScheduleRefresh(key)) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    val current = screen.value
    if (!current.hasSameAccount(account) || current.openedSchedule?.key != key) {
      return
    }
    val token = Any()
    val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
      var shared: TimeTable? = null
      fun currentVisit(state: ScheduleUiState) =
        scheduleOperations.owns(loads.owner, ScheduleTask.OPEN, token, loads.destination(state)) &&
          state.openedSchedule?.key == key && !hasActiveScheduleRefresh(key)
      screen.readOpeningCache(::currentVisit) {
        val loaded = externalScheduleRepository.readCachedForOpen(
          choice = choice,
          stillCurrent = { currentVisit(screen.value) },
        ) ?: return@readOpeningCache
        shared = loaded
        screen.update {
          if (!currentVisit(it)) {
            it
          } else {
            it.copy(
              schedule = loaded,
              saved = (listOf(loaded) + it.saved).distinctBy { table -> table.choice.key },
            )
          }
        }
      }
      if (!currentVisit(screen.value)) {
        return@launch
      }
      val table = shared ?: screen.value.visibleSchedule?.takeIf { it.choice.key == key }
      dayActions.refreshOpenedIfStale(
        choice,
        table,
        screen.value.selectedDay
      )
    }
    loads.startOpening(key, token, job)
  }

  private fun publishCoverage(stillCurrent: () -> Boolean) {
    val downloaded = cacheStore.localCache.value.scheduleFor(target.choice.key) ?: return
    screen.update { state ->
      val shown = state.schedule ?: return@update state
      if (!stillCurrent()) return@update state
      val merged = if (shown.snapshot.periodKey == downloaded.snapshot.periodKey) {
        shown.withMissingWeeksFrom(downloaded)
      } else {
        downloaded
      }
      state.copy(
        schedule = merged,
        saved = (listOf(downloaded) + state.saved).distinctBy { it.choice.key },
      )
    }
  }

  private fun warmOpenedSemester(choice: Choice, selectedDay: Int) {
    if (!active.value || !externalScheduleRepository.supportsPerWeekDownload) {
      return
    }
    val current = screen.value
    val visit = current.scheduleVisit ?: return
    val key = choice.key
    if (current.selectedDay != selectedDay || warmedVisitId == visit.id ||
      isOpening(key) ||
      hasActiveScheduleRefresh(key) ||
      !connections.value.online ||
      authRepository.authorization.value.phase.waitsForUser ||
      !current.hasSameAccount(authRepository.currentAccount())
    ) {
      return
    }
    startWarmup(choice, selectedDay, visit)
  }

  private fun startWarmup(choice: Choice, selectedDay: Int, visit: ScheduleVisit) {
    val key = choice.key
    val account = authRepository.currentAccount() ?: return
    warmedVisitId = visit.id
    val token = Any()
    val destination = loads.destination() ?: return
    val job = viewModelScope.launch(
      NetworkWork(NetworkPriority.PREFETCH) + accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
    ) {
      try {
        val start = cacheStore.capture()
        val cached = cacheStore.localCache.value.scheduleFor(key)
        val stillCurrent = {
          cacheStore.isCalendarCurrent(start) &&
            scheduleOperations.owns(loads.owner, ScheduleTask.WARM, token, loads.destination()) &&
            !hasActiveScheduleRefresh(key)
        }
        val semester = awaitScheduleResult(180_000L) {
          externalScheduleRepository.loadOpenedSemester(choice, cached, selectedDay, stillCurrent)
        }
        if (!stillCurrent()) {
          return@launch
        }
        persistSchedules(semester.tables, stillCurrent)
        if (stillCurrent()) {
          publishCoverage(stillCurrent)
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: EiosRecoveryCodeRequired) {
        // Recovery starts on a manual schedule refresh.
      } catch (_: Exception) {
        // A missing date can still be requested directly.
      }
    }
    val work = ScheduleWork(loads.owner, ScheduleTask.WARM, account, destination)
    scheduleOperations.start(work, token, job)
  }
}
