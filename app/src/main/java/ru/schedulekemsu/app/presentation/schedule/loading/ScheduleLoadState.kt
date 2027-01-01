package ru.schedulekemsu.app.presentation.schedule.loading

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.awaitScheduleResult
import ru.schedulekemsu.app.cacheReadFailure
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayRequest
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlot
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlotKey
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleDestination
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleOperations
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleTask
import ru.schedulekemsu.app.presentation.schedule.operation.ScheduleWork
import ru.schedulekemsu.app.presentation.schedule.withPersonalSyncFinished
import ru.schedulekemsu.app.presentation.schedule.withScheduleRefreshFinished
import ru.schedulekemsu.app.presentation.schedule.withScheduleRefreshSlotStarted

internal val ScheduleRefreshSlot.task: ScheduleTask
  get() = if (this == ScheduleRefreshSlot.DAY) {
    ScheduleTask.DAY
  } else {
    ScheduleTask.MANUAL
  }

/** Screen-local indicator transitions. No jobs or authorization data are retained here. */
internal class ScheduleLoadState(
  val screen: MutableStateFlow<ScheduleDisplay>,
  val operations: ScheduleOperations,
) {
  val owner = Any()

  fun cancelTask(task: ScheduleTask) {
    operations.cancel(owner, matches = { it == task })
  }

  fun launchTracked(
    scope: CoroutineScope,
    task: ScheduleTask,
    context: CoroutineContext = EmptyCoroutineContext,
    action: suspend CoroutineScope.(() -> Boolean) -> Unit,
  ) {
    val destination = if (task.visible) {
      destination() ?: return
    } else {
      null
    }
    val account = destination?.account ?: screen.value.account
    val work = ScheduleWork(owner, task, account, destination)
    val token = Any()
    val job = scope.launch(context, start = CoroutineStart.LAZY) {
      val isCurrent = { operations.owns(owner, task, token, destination()) }
      if (isCurrent()) {
        action(isCurrent)
      }
    }
    operations.start(work, token, job)
  }

  fun destination(state: ScheduleDisplay = screen.value): ScheduleDestination? {
    if (!state.hasSession || state.logoutPending || state.cacheClearing) {
      return null
    }
    return ScheduleDestination(
      owner,
      state.account ?: return null,
      state.section,
      state.scheduleVisit?.id,
      state.refreshableSchedule?.key,
      state.selectedDay,
    )
  }

  fun startRefresh(
    key: ScheduleRefreshSlotKey,
    target: ScheduleDayRequest,
    userRequested: Boolean,
    token: Any,
    job: Job,
  ) {
    val origin = destination() ?: return job.cancel()
    val task = key.slot.task
    val work = ScheduleWork(owner, task, origin.account, origin, target)
    operations.start(
      work,
      token,
      job,
      onStart = {
        screen.update {
          it.withScheduleRefreshSlotStarted(key.scheduleKey, target, key.slot, userRequested)
        }
      }
    ) {
      screen.update { it.withScheduleRefreshFinished(key.scheduleKey, target, key.slot) }
    }
  }

  fun startOpening(key: Pair<ScheduleKind, Int>, token: Any, job: Job) {
    val origin = destination() ?: return job.cancel()
    val work = ScheduleWork(owner, ScheduleTask.OPEN, origin.account, origin)
    operations.start(
      work,
      token,
      job,
      onStart = {
        screen.update { it.copy(openingSchedules = it.openingSchedules + key) }
      }
    ) {
      screen.update { it.copy(openingSchedules = it.openingSchedules - key) }
    }
  }

  fun startSync(token: Any, job: Job, account: AccountIdentity? = screen.value.account) {
    val work = ScheduleWork(owner, ScheduleTask.SYNC, account)
    operations.start(
      work,
      token,
      job,
      onStart = {
        screen.update {
          it.copy(sync = it.sync.copy(owner = token, error = null))
        }
      }
    ) {
      screen.update { it.withPersonalSyncFinished(token) }
    }
  }

  fun cancelVisible() = operations.cancel(
    owner,
    discardPending = true,
    matches = { it.visible },
    reset = { screen.update { it.withoutVisibleLoads() } },
  )

  fun cancelAll(revoke: Boolean = false) = operations.cancel(
    owner,
    revoke = revoke,
    discardPending = true,
    reset = {
      screen.update {
        it.withoutVisibleLoads().copy(sync = it.sync.copy(owner = null))
      }
    },
  )

  private fun ScheduleDisplay.withoutVisibleLoads() = copy(
    openingSchedules = emptySet(),
    manualRefreshes = emptyMap(),
    dayLoads = emptyMap(),
  )
}

/** A local failure belongs only to the visit that initiated the read. */
internal suspend fun MutableStateFlow<ScheduleDisplay>.readOpeningCache(
  isCurrent: (ScheduleDisplay) -> Boolean,
  read: suspend () -> Unit,
) {
  try {
    awaitScheduleResult { read() }
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (error: Exception) {
    currentCoroutineContext().ensureActive()
    if (!isCurrent(value)) {
      return
    }
    val failure = error.cacheReadFailure(value.visibleSchedule != null).record()
    update {
      if (!isCurrent(it)) {
        it
      } else {
        it.copy(scheduleVisit = it.scheduleVisit?.copy(cacheReadWarning = failure.message))
      }
    }
  }
}
