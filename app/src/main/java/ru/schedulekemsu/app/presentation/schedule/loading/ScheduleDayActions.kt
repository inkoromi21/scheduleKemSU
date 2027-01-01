package ru.schedulekemsu.app.presentation.schedule.loading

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
import ru.schedulekemsu.app.data.schedule.cache.LocalScheduleCache
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.external.ExternalScheduleRepository
import ru.schedulekemsu.app.domain.calendar.ScheduleDateQuery
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.failureFor
import ru.schedulekemsu.app.mondayOf
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayRequest
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlot
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlotKey
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.operation.ManualScheduleAction
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleTask
import ru.schedulekemsu.app.presentation.schedule.withDayResult
import ru.schedulekemsu.app.presentation.schedule.withRefreshWarning
import ru.schedulekemsu.app.presentation.schedule.withScheduleFailure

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
    val isCurrentFor: (ScheduleDisplay) -> Boolean,
  )

  private fun isAdmissionCurrent(account: AccountIdentity): Boolean =
    loads.operations.isAdmitted(account)

  private fun cacheFor(account: AccountIdentity): LocalScheduleCache? =
    cacheStore.localCache.value.takeIf { it.owner?.matchesScheduleAccount(account) == true }

  private fun isParticipantOriginCurrent(
    state: ScheduleDisplay,
    origin: ScheduleDisplay,
    sourceKey: Pair<ScheduleKind, Int>,
    account: AccountIdentity,
    isCurrent: () -> Boolean,
  ): Boolean {
    val activeAccount = authRepository.currentAccount() ?: return false
    return isCurrent() &&
      state.hasSession &&
      !state.logoutPending &&
      !state.cacheClearing &&
      account.matchesScheduleAccount(activeAccount) &&
      state.account?.matchesScheduleAccount(activeAccount) == true &&
      state.section == origin.section &&
      state.scheduleVisit == origin.scheduleVisit &&
      state.visibleSchedule?.choice?.key == sourceKey
  }

  private fun canPublishCachedDay(
    state: ScheduleDisplay,
    origin: ScheduleDisplay,
    key: Pair<ScheduleKind, Int>,
    activeAccount: AccountIdentity,
    cache: LocalScheduleCache,
  ): AccountIdentity? {
    val latestAccount = authRepository.currentAccount() ?: return null
    val valid = state.hasSession &&
      state.section == ScheduleSection.OWN &&
      !state.cacheClearing &&
      !state.logoutPending &&
      state.scheduleVisit?.id == origin.scheduleVisit?.id &&
      state.refreshableSchedule?.key == key &&
      state.selectedDay == origin.selectedDay &&
      activeAccount.matchesScheduleAccount(latestAccount) &&
      state.account?.matchesScheduleAccount(latestAccount) == true &&
      isAdmissionCurrent(latestAccount) &&
      cache.owner?.matchesScheduleAccount(latestAccount) == true &&
      cacheStore.localCache.value.owner?.matchesScheduleAccount(latestAccount) == true
    return latestAccount.takeIf { valid }
  }

  private fun canPublishRefreshResult(
    state: ScheduleDisplay,
    context: ScheduleRefreshContext,
    activeAccount: AccountIdentity,
    cache: LocalScheduleCache?,
  ): AccountIdentity? {
    val latestAccount = authRepository.currentAccount() ?: return null
    val valid = activeAccount.matchesScheduleAccount(latestAccount) &&
      context.isCurrentFor(state) &&
      state.hasSession &&
      !state.logoutPending &&
      !state.cacheClearing &&
      state.account?.matchesScheduleAccount(latestAccount) == true &&
      state.refreshableSchedule?.key == context.choice.key &&
      (cache == null || cache.owner?.matchesScheduleAccount(latestAccount) == true)
    return latestAccount.takeIf { valid }
  }

  fun restoreSessionForRefresh(slot: ScheduleRefreshSlot?, day: Int): Boolean {
    if (!authRepository.authorization.value.phase.waitsForUser) {
      return false
    }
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
          val activeAccount = authRepository.currentAccount()
            ?.takeIf { account.matchesScheduleAccount(it) }
          val cached = activeAccount?.let(::cacheFor)?.schedules.orEmpty()
          directoryRepository.relatedSchedules(name, kind, origin.saved + cached)
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        emptyList()
      }
      coroutineContext.ensureActive()
      if (!isParticipantOriginCurrent(screen.value, origin, source.key, account, isCurrent)) {
        return@launchTracked
      }
      val target = choices.singleOrNull()
      if (target != null) {
        navigate(generation, ScheduleNavigationRequest.OpenSchedule(target, day))
      } else {
        screen.update { state ->
          if (!isParticipantOriginCurrent(state, origin, source.key, account, isCurrent)) {
            state
          } else {
            state.copy(message = "Не удалось однозначно определить расписание для «$name».")
          }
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
      val catalog = if (kind == ScheduleKind.GROUP) {
        Catalog.GROUPS
      } else {
        Catalog.TEACHERS
      }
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
    val activeAccount = authRepository.currentAccount()
      ?.takeIf { current.account?.matchesScheduleAccount(it) == true }
      ?: return
    if (!current.hasSession ||
      current.section != ScheduleSection.OWN ||
      current.cacheClearing ||
      current.logoutPending ||
      current.refreshableSchedule?.key != key ||
      !isAdmissionCurrent(activeAccount)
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
    if (applyCachedScheduleDay(current, key, selectedDay, activeAccount)) {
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

  private fun applyCachedScheduleDay(
    origin: ScheduleDisplay,
    key: Pair<ScheduleKind, Int>,
    selectedDay: Int,
    activeAccount: AccountIdentity,
  ): Boolean {
    val cache = cacheFor(activeAccount) ?: return false
    val cached = cache.scheduleFor(key) ?: return false
    if (!ScheduleDateQuery.isDayCovered(cached, selectedDay, cache.calendar)) {
      return false
    }
    screen.update { state ->
      val latestAccount = canPublishCachedDay(state, origin, key, activeAccount, cache)
        ?: return@update state
      state.withAccount(latestAccount).copy(
        schedule = cached,
        academicPeriod = cache.academicPeriod,
        observedWeeks = cache.observedWeeks,
      )
    }
    return true
  }

  fun refreshVisibleSchedule(selectedDay: Int, missingDay: Boolean) {
    val current = screen.value
    if (!canRefreshSchedule(current)) {
      return
    }
    val choice = current.refreshableSchedule ?: return retryInitialSchedule()
    val slot = if (missingDay) {
      ScheduleRefreshSlot.DAY
    } else {
      ScheduleRefreshSlot.MANUAL
    }
    if (restoreSessionForRefresh(slot, selectedDay)) {
      return
    }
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
    val cachedSchedules = cacheStore.localCache.value
      .takeIf { it.owner?.matchesScheduleAccount(account) == true }
      ?.schedules
      .orEmpty()
    val knownPersonal = (listOfNotNull(current.visibleSchedule) + current.saved + cachedSchedules)
      .any { it.choice.key == key && it.snapshot.personal }
    val requestToken = Any()
    val isCurrentFor: (ScheduleDisplay) -> Boolean = { state ->
      loads.operations.owns(loads.owner, slot.task, requestToken, loads.destination(state))
    }
    val context = ScheduleRefreshContext(
      choice = choice,
      selectedDay = selectedDay,
      target = target,
      slot = slot,
      userRequested = userRequested,
      knownPersonal = knownPersonal,
      account = account,
      failedOperation = resolveFailedOperation(slot, knownPersonal, choice.kind),
      isCurrent = { isCurrentFor(screen.value) },
      isCurrentFor = isCurrentFor,
    )
    val operation = if (knownPersonal) {
      NetworkOperation.PERSONAL_SCHEDULE
    } else {
      null
    }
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
    val activeAccount = authRepository.currentAccount() ?: return false
    if (!current.hasSession ||
      current.account?.matchesScheduleAccount(activeAccount) != true ||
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
      val timeout = if (silent) {
        180_000L
      } else {
        60_000L
      }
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
    val activeAccount = authRepository.currentAccount()
      ?.takeIf { context.account.matchesScheduleAccount(it) }
      ?: return
    val cache = cacheStore.localCache.value
      .takeIf { it.owner?.matchesScheduleAccount(activeAccount) == true }
    val cached = cache?.scheduleFor(key)
    val calendar = cache?.calendar ?: screen.value.academicCalendar
    val freshCovered = ScheduleDateQuery.isDayCovered(table, context.selectedDay, calendar)
    val cachedCovered = ScheduleDateQuery.isDayCovered(cached, context.selectedDay, calendar)
    val saved = if (freshCovered && !cachedCovered) {
      table
    } else {
      cached ?: table
    }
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
    screen.update { state ->
      val latestAccount = canPublishRefreshResult(state, context, activeAccount, cache)
        ?: return@update state
      val updated = state.withAccount(latestAccount).copy(
        schedule = saved,
        saved = (listOf(saved) + state.saved).distinctBy { item -> item.choice.key },
        academicPeriod = cache?.academicPeriod ?: state.academicPeriod,
        observedWeeks = cache?.observedWeeks ?: state.observedWeeks,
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
    screen.update { state ->
      if (!context.isCurrentFor(state)) {
        state
      } else {
        state.withScheduleFailure(
          context.target,
          context.selectedDay,
          context.slot,
          failure.message,
        )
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
