package ru.schedulekemsu.app.presentation.schedule

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.FailedOperation
import ru.schedulekemsu.app.NetworkOperation
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleNavigationRequest
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.awaitScheduleResult
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.external.ExternalScheduleRepository
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.failureFor
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.presentation.schedule.loading.ScheduleLoadState
import ru.schedulekemsu.app.presentation.schedule.loading.task
import ru.schedulekemsu.app.presentation.schedule.operation.ManualScheduleAction
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleTask

/** Uses the host's scope and its sole screen state. All work belongs to the same load owner. */
internal class ScheduleDayActions(
  private val scope: CoroutineScope,
  private val loads: ScheduleLoadState,
  private val authRepository: AuthRepository,
  private val cacheStore: ScheduleCacheStore,
  private val directoryRepository: DirectoryRepository,
  private val externalScheduleRepository: ExternalScheduleRepository,
  private val online: () -> Boolean,
  private val accountStorageContextProvider: () -> CoroutineContext,
  private val retryInitialSchedule: () -> Unit,
  private val warmOpenedSemester: ((Choice, Int) -> Unit)? = null,
  private val refreshCalendar: suspend (AccountIdentity, () -> Boolean) -> Unit,
  private val navigate: (Long, ScheduleNavigationRequest) -> Unit,
  private val diagnosticLog: (String) -> Unit,
) {
  private val screen get() = loads.screen

  private class ScheduleRefreshContext(
    val choice: Choice,
    val selectedDay: Int,
    val target: ScheduleDayRequest,
    val slot: ScheduleRefreshSlot,
    val userRequested: Boolean,
    val knownPersonal: Boolean,
    val account: AccountIdentity,
    val failedOperation: FailedOperation,
    val isCurrent: () -> Boolean,
  )

  fun restoreSessionForRefresh(slot: ScheduleRefreshSlot?, day: Int): Boolean {
    if (!authRepository.authorization.value.phase.waitsForUser) return false
    val destination = loads.destination() ?: return true
    if (canRefreshSchedule(screen.value)) {
      loads.operations.defer(ManualScheduleAction(destination, slot, day))
    }
    return true
  }

  fun canRefreshSchedule(state: ScheduleDisplay): Boolean =
    state.hasSession && state.section == ScheduleSection.OWN &&
      !state.busy && !state.cacheClearing && !state.logoutPending && online()

  fun cancelParticipantLookup() {
    loads.cancelTask(ScheduleTask.PARTICIPANT)
  }

  /** A unique match may navigate only from the original account, table and visit. */
  fun openLessonParticipant(source: Choice, name: String, day: Int, kind: ScheduleKind) {
    val origin = screen.value
    if (origin.visibleSchedule?.choice?.key != source.key ||
      origin.logoutPending ||
      kind == ScheduleKind.ROOM ||
      kind == source.kind
    ) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    val generation = account.sessionGeneration
    loads.launchTracked(scope, ScheduleTask.PARTICIPANT) { isCurrent ->
      val choices = try {
        lookupParticipant(account, kind) {
          val cached = cacheStore.localCache.value.schedules
          directoryRepository.relatedSchedules(name, kind, origin.saved + cached)
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        emptyList()
      }
      val current = screen.value
      coroutineContext.ensureActive()
      if (!isCurrent() || !account.matchesScheduleAccount(authRepository.currentAccount()) ||
        !current.hasSameAccount(account) ||
        current.logoutPending ||
        current.section != origin.section ||
        current.scheduleVisit != origin.scheduleVisit ||
        current.visibleSchedule?.choice?.key != source.key
      ) {
        return@launchTracked
      }
      val target = choices.singleOrNull()
      if (target != null) {
        navigate(generation, ScheduleNavigationRequest.OpenSchedule(target, day))
      } else {
        screen.update {
          it.copy(message = "Не удалось однозначно определить расписание для «$name».")
        }
      }
    }
  }

  private suspend fun lookupParticipant(
    account: AccountIdentity,
    kind: ScheduleKind,
    matches: suspend () -> List<Choice>,
  ): List<Choice> = awaitScheduleResult {
    val local = matches()
    if (local.isNotEmpty() ||
      !online() ||
      authRepository.authorization.value.phase.waitsForUser
    ) {
      local
    } else {
      val catalog = if (kind == ScheduleKind.GROUP) Catalog.GROUPS else Catalog.TEACHERS
      if (!account.matchesScheduleAccount(authRepository.currentAccount())) {
        return@awaitScheduleResult emptyList()
      }
      withContext(NetworkWork(NetworkPriority.INTERACTIVE) + accountStorageContextProvider()) {
        directoryRepository.loadScheduleDirectory(
          catalog = catalog,
          online = online,
        )
      }
      if (account.matchesScheduleAccount(authRepository.currentAccount())) {
        matches()
      } else {
        emptyList()
      }
    }
  }

  /** Prefer the displayed matrix, then memory. Only an explicit retry bypasses a week failure. */
  fun ensureScheduleDay(choice: Choice, selectedDay: Int, retry: Boolean = false) {
    val current = screen.value
    val key = choice.key
    if (!current.hasSession ||
      current.section != ScheduleSection.OWN ||
      current.cacheClearing ||
      current.logoutPending ||
      current.refreshableSchedule?.key != key ||
      !current.hasSameAccount(authRepository.currentAccount())
    ) {
      return
    }
    val target = ScheduleDayRequest(key, mondayOf(selectedDay))
    if (current.isDayCovered(selectedDay)) {
      if (current.openedSchedule?.key == key) {
        warmOpenedSemester?.invoke(choice, selectedDay)
      }
      return
    }
    if (key in current.openingSchedules ||
      current.dayLoads[key] == target ||
      current.manualRefreshes[key] == target
    ) {
      return
    }
    val cache = cacheStore.localCache.value
    val cached = cache.scheduleFor(key)
    if (ScheduleDateQuery.isDayCovered(cached, selectedDay, cache.calendar)) {
      screen.update {
        it.copy(
          schedule = cached,
          academicPeriod = cache.academicPeriod,
          observedWeeks = cache.observedWeeks,
        )
      }
      return
    }
    if (!online() ||
      authRepository.authorization.value.phase.waitsForUser ||
      (!retry && target in current.dayLoadFailures)
    ) {
      return
    }
    requestScheduleRefresh(choice, selectedDay, ScheduleRefreshSlot.DAY, userRequested = retry)
  }

  fun refreshVisibleSchedule(selectedDay: Int, missingDay: Boolean) {
    val current = screen.value
    if (!canRefreshSchedule(current)) {
      return
    }
    val choice = current.refreshableSchedule ?: return retryInitialSchedule()
    val slot = if (missingDay) ScheduleRefreshSlot.DAY else ScheduleRefreshSlot.MANUAL
    if (restoreSessionForRefresh(slot, selectedDay)) return
    if (missingDay) {
      ensureScheduleDay(choice, selectedDay, retry = true)
    } else {
      requestScheduleRefresh(choice, selectedDay)
    }
  }

  private fun requestScheduleRefresh(
    choice: Choice,
    selectedDay: Int,
    slot: ScheduleRefreshSlot = ScheduleRefreshSlot.MANUAL,
    userRequested: Boolean = true,
  ) {
    val current = screen.value
    val key = choice.key
    val target = ScheduleDayRequest(key, mondayOf(selectedDay))
    val slotKey = ScheduleRefreshSlotKey(key, slot)
    if (!canStartScheduleRefresh(current, key, target, slot)) {
      return
    }
    val account = authRepository.currentAccount() ?: return
    val cachedSchedules = cacheStore.localCache.value.schedules
    val knownPersonal = (listOfNotNull(current.visibleSchedule) + current.saved + cachedSchedules)
      .any { it.choice.key == key && it.snapshot.personal }
    val requestToken = Any()
    val context = ScheduleRefreshContext(
      choice = choice,
      selectedDay = selectedDay,
      target = target,
      slot = slot,
      userRequested = userRequested,
      knownPersonal = knownPersonal,
      account = account,
      failedOperation = resolveFailedOperation(slot, knownPersonal, choice.kind),
      isCurrent = {
        loads.operations.owns(loads.owner, slot.task, requestToken, loads.destination())
      },
    )
    val operation = if (knownPersonal) NetworkOperation.PERSONAL_SCHEDULE else null
    val job = scope.launch(
      NetworkWork(NetworkPriority.INTERACTIVE, operation) + accountStorageContextProvider(),
      start = CoroutineStart.LAZY,
    ) {
      executeScheduleRefresh(context)
    }
    loads.startRefresh(slotKey, target, userRequested, requestToken, job)
  }

  private fun canStartScheduleRefresh(
    current: ScheduleDisplay,
    key: Pair<ScheduleKind, Int>,
    target: ScheduleDayRequest,
    slot: ScheduleRefreshSlot,
  ): Boolean {
    if (!current.hasSession ||
      !current.hasSameAccount(authRepository.currentAccount()) ||
      !online() ||
      current.cacheClearing ||
      current.logoutPending ||
      current.refreshableSchedule?.key != key
    ) {
      return false
    }
    return slot == ScheduleRefreshSlot.DAY || current.dayLoads[key] != target
  }

  private fun resolveFailedOperation(
    slot: ScheduleRefreshSlot,
    knownPersonal: Boolean,
    kind: ScheduleKind?,
  ): FailedOperation = when {
    slot == ScheduleRefreshSlot.DAY -> FailedOperation.DAY
    knownPersonal -> FailedOperation.PERSONAL
    kind == ScheduleKind.TEACHER -> FailedOperation.TEACHER
    else -> FailedOperation.GROUP
  }

  private suspend fun executeScheduleRefresh(context: ScheduleRefreshContext) {
    if (!context.isCurrent()) {
      return
    }
    loads.cancelTask(ScheduleTask.LOCAL)
    try {
      val silent = !context.userRequested && context.slot == ScheduleRefreshSlot.MANUAL
      val timeout = if (silent) 180_000L else 60_000L
      val table = awaitScheduleResult(timeout) {
        val loaded = externalScheduleRepository.refreshSelectedSchedule(
          choice = context.choice,
          knownPersonal = context.knownPersonal,
          selectedDay = context.selectedDay,
          stillCurrent = context.isCurrent,
          canWrite = { !screen.value.logoutPending && !screen.value.cacheClearing },
        ) ?: throw CancellationException("Schedule refresh revoked")
        if (context.isCurrent()) {
          refreshCalendar(context.account, context.isCurrent)
        }
        loaded
      }
      if (!context.isCurrent()) {
        return
      }
      publishScheduleRefreshResult(context, table)
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      kotlinx.coroutines.currentCoroutineContext().ensureActive()
      handleScheduleRefreshFailure(context, error)
    }
  }

  private fun publishScheduleRefreshResult(context: ScheduleRefreshContext, table: TimeTable) {
    val key = context.choice.key
    val cache = cacheStore.localCache.value
    val cached = cache.scheduleFor(key)
    val calendar = cache.calendar
    val freshCovered = ScheduleDateQuery.isDayCovered(table, context.selectedDay, calendar)
    val cachedCovered = ScheduleDateQuery.isDayCovered(cached, context.selectedDay, calendar)
    val saved = if (freshCovered && !cachedCovered) table else cached ?: table
    diagnosticLog(
      "SCHEDULE_DISPLAY kind=${context.choice.kind} " +
        "freshAvailable=$freshCovered " +
        "cachedAvailable=$cachedCovered " +
        "directAvailable=$freshCovered " +
        "selectedDay=${context.selectedDay} targetMonday=${mondayOf(context.selectedDay)} " +
        "slot=${context.slot} userRequested=${context.userRequested} " +
        "weekCount=${table.snapshot.weekIds.size}",
    )
    val savedCovered = cachedCovered || freshCovered
    screen.update {
      if (!context.isCurrent()) {
        return@update it
      }
      val updated = it.copy(
        schedule = saved,
        saved = (listOf(saved) + it.saved).distinctBy { item -> item.choice.key },
        academicPeriod = cache.academicPeriod,
        observedWeeks = cache.observedWeeks,
      )
      val cleared = if (context.slot == ScheduleRefreshSlot.MANUAL) {
        updated.withRefreshWarning(key, null)
      } else {
        updated
      }
      if (savedCovered) {
        cleared.withDayResult(context.target, null)
      } else {
        cleared.withDayResult(context.target, "ЭИОС не вернула расписание на выбранную дату.")
      }
    }
  }

  private fun handleScheduleRefreshFailure(context: ScheduleRefreshContext, error: Exception) {
    if (!context.isCurrent()) {
      return
    }
    val failure = error.failureFor(
      context.failedOperation,
      screen.value.visibleSchedule != null,
      authRepository.authorization.value.phase,
    ).record()
    if (failure.recovery != null) {
      if (context.userRequested) {
        restoreSessionForRefresh(context.slot, context.selectedDay)
      }
      return
    }
    screen.update {
      if (!context.isCurrent()) {
        it
      } else {
        it.withScheduleFailure(context.target, context.selectedDay, context.slot, failure.message)
      }
    }
  }

  fun refreshOpenedIfStale(choice: Choice, table: TimeTable?, selectedDay: Int) {
    if (table == null || table.snapshot.personal) {
      return
    }
    val current = screen.value
    if (!current.hasSession ||
      current.section != ScheduleSection.OWN ||
      current.cacheClearing ||
      current.logoutPending ||
      current.refreshableSchedule?.key != choice.key ||
      !online() ||
      authRepository.authorization.value.phase.waitsForUser ||
      loads.operations.active(loads.owner).any { it.target?.key == choice.key }
    ) {
      return
    }
    val calendar = current.academicCalendar
    if (!externalScheduleRepository.shouldRefreshOnOpen(table, selectedDay, calendar)) {
      return
    }
    requestScheduleRefresh(choice, selectedDay, userRequested = false)
  }
}
