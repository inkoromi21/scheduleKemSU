package ru.schedulekemsu.app.presentation.schedule.operation

import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.receiveAsFlow
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayRequest
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlot
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection

/** Admission is published only after the account's local data is ready. */
internal sealed interface ScheduleAdmission {
  data object Closed : ScheduleAdmission
  data object SigningOut : ScheduleAdmission
  data object Clearing : ScheduleAdmission
  data class Prepared(
    val account: AccountIdentity,
    val generation: Long,
    val synchronize: Boolean,
  ) : ScheduleAdmission
}

internal enum class ScheduleTask {
  RECONNECT,
  LOCAL,
  SYNC,
  PARTICIPANT,
  OPEN,
  WARM,
  MANUAL,
  DAY;

  val refresh: Boolean get() = this == MANUAL || this == DAY
  val visible: Boolean get() = refresh || this == OPEN || this == WARM || this == PARTICIPANT
}

/** The owner is an opaque identity, never an Activity or a ViewModel. */
internal data class ScheduleDestination(
  val owner: Any,
  val account: AccountIdentity,
  val section: ScheduleSection,
  val visitId: Long?,
  val key: Pair<ScheduleKind, Int>?,
  val day: Int,
) {
  fun matches(current: ScheduleDestination): Boolean =
    owner === current.owner && account.matchesScheduleAccount(current.account) &&
      section == current.section && visitId == current.visitId && key == current.key &&
      day == current.day
}

internal data class ScheduleWork(
  val owner: Any,
  val task: ScheduleTask,
  val account: AccountIdentity?,
  val destination: ScheduleDestination? = null,
  val target: ScheduleDayRequest? = null,
) {
  fun sameSlot(other: ScheduleWork): Boolean =
    owner === other.owner && task == other.task && destination?.key == other.destination?.key
}

/** A null slot means retry the initial personal synchronization. Never persisted. */
internal data class ManualScheduleAction(
  val destination: ScheduleDestination,
  val slot: ScheduleRefreshSlot?,
  val requestedDay: Int,
)

/**
 * One admission point per application graph. Only short bookkeeping and indicator changes
 * run under the registry monitor. Jobs belong to the caller's scope.
 */
internal class ScheduleOperations(
  private val registry: OwnedJobRegistry<ScheduleWork>,
  private val currentAccount: () -> AccountIdentity?,
  private val cacheGeneration: () -> Long?,
) {
  private val access = MutableStateFlow<ScheduleAdmission>(ScheduleAdmission.Closed)
  val admission = access.asStateFlow()
  private val settledGeneration = MutableStateFlow<Long?>(null)
  val settledPersonalSchedule = settledGeneration.asStateFlow()
  private val requests = Channel<Unit>(Channel.CONFLATED)
  val recoveryRequests = requests.receiveAsFlow().filter {
    synchronized(registry) { pending?.let { allowed(it.destination.account) } == true }
  }
  private var pending: ManualScheduleAction? = null
  private val foreground = mutableSetOf<Pair<ScheduleKind, Int>>()

  fun admit(account: AccountIdentity, synchronize: Boolean = false) = synchronized(registry) {
    val generation = cacheGeneration() ?: return
    if (access.value != ScheduleAdmission.SigningOut &&
      account.matchesScheduleAccount(currentAccount())
    ) {
      val previous = (access.value as? ScheduleAdmission.Prepared)?.account?.sessionGeneration
      if (previous != null && previous != account.sessionGeneration) {
        settledGeneration.value = null
      }
      access.value = ScheduleAdmission.Prepared(account, generation, synchronize)
    }
  }

  /** Marks the initial personal sync attempt settled for this session generation. */
  fun markPersonalScheduleSettled(account: AccountIdentity) = synchronized(registry) {
    if (allowed(account)) {
      settledGeneration.value = account.sessionGeneration
    }
  }

  fun isAdmitted(account: AccountIdentity?): Boolean = synchronized(registry) {
    allowed(account)
  }

  private fun allowed(account: AccountIdentity?): Boolean {
    val prepared = access.value as? ScheduleAdmission.Prepared ?: return false
    return account != null && prepared.account.matchesScheduleAccount(account) &&
      account.matchesScheduleAccount(currentAccount()) && prepared.generation == cacheGeneration()
  }

  /** Install before cancellation, including when completion runs inline during registration. */
  fun start(
    work: ScheduleWork,
    token: Any,
    job: Job,
    onStart: () -> Unit = {},
    onFinish: () -> Unit = {},
  ) {
    val displaced = synchronized(registry) {
      val active = registry.keys()
      if (!canStart(work, active)) {
        null
      } else {
        val replaced = registry.clear(work::sameSlot)
        trackPriority(work, active)
        registry.register(work, token, job, onStart) {
          if (work.task == ScheduleTask.SYNC) {
            foreground.clear()
          }
          onFinish()
        }
        replaced
      }
    }
    if (displaced == null) {
      job.cancel()
      return
    }
    displaced.forEach { it.cancel() }
    job.start()
  }

  private fun canStart(work: ScheduleWork, active: Set<ScheduleWork>): Boolean {
    if (!allowed(work.account)) {
      return false
    }
    if (work.destination != null &&
      (work.destination.owner !== work.owner || work.destination.account != work.account)
    ) {
      return false
    }
    if (work.task == ScheduleTask.SYNC) {
      return active.none { it.task == ScheduleTask.SYNC } && pending == null
    }
    if (work.task.refresh) {
      val destination = work.destination ?: return false
      if (work.target == null || destination.key != work.target.key) {
        return false
      }
      return active.none {
        it.task.refresh && it.owner === work.owner && it.target == work.target &&
          it.destination?.matches(destination) == true && registry.job(it)?.isCancelled == false
      }
    }
    return true
  }

  private fun trackPriority(work: ScheduleWork, active: Set<ScheduleWork>) {
    if (work.task == ScheduleTask.SYNC) {
      foreground.clear()
      active.mapNotNullTo(foreground) { it.target?.key }
    } else if (work.target != null && active.any { it.task == ScheduleTask.SYNC }) {
      foreground += work.target.key
    }
  }

  fun syncCanPublish(key: Pair<ScheduleKind, Int>): Boolean =
    synchronized(registry) { key !in foreground }

  fun active(owner: Any): List<ScheduleWork> = registry.keys().filter { it.owner === owner }

  fun syncJob(): Job? = synchronized(registry) {
    registry.keys().firstOrNull { it.task == ScheduleTask.SYNC }?.let(registry::job)
  }

  fun owns(owner: Any, task: ScheduleTask, token: Any, current: ScheduleDestination?): Boolean =
    synchronized(registry) {
      active(owner).any { work ->
        work.task == task && registry.isOwner(work, token) && allowed(work.account) &&
          registry.job(work)?.isActive == true &&
          (work.destination == null || (current != null && work.destination.matches(current)))
      }
    }

  /** Revoke before cancellation so late completion cannot release a replacement's slot. */
  fun cancel(
    owner: Any?,
    revoke: Boolean = false,
    discardPending: Boolean = false,
    closed: ScheduleAdmission = ScheduleAdmission.Closed,
    matches: (ScheduleTask) -> Boolean = { true },
    reset: () -> Unit = {},
  ): List<Job> {
    val removed = synchronized(registry) {
      if (revoke) {
        access.value = closed
        settledGeneration.value = null
      }
      if (revoke || (discardPending && pending?.destination?.owner === owner)) {
        pending = null
      }
      val jobs = registry.clear { revoke || (it.owner === owner && matches(it.task)) }
      if (syncJob() == null) {
        foreground.clear()
      }
      reset()
      jobs
    }
    removed.forEach { it.cancel() }
    return removed
  }

  fun revokeAll(closed: ScheduleAdmission = ScheduleAdmission.Closed): List<Job> {
    require(closed !is ScheduleAdmission.Prepared)
    return cancel(null, revoke = true, closed = closed)
  }

  fun defer(action: ManualScheduleAction): Boolean {
    synchronized(registry) {
      if (!allowed(action.destination.account)) {
        return false
      }
      pending = action
    }
    requests.trySend(Unit)
    return true
  }

  fun discardPending() = synchronized(registry) { pending = null }

  fun discard(owner: Any) = synchronized(registry) {
    if (pending?.destination?.owner === owner) {
      pending = null
    }
  }

  fun awaits(current: ScheduleDestination): Boolean = synchronized(registry) {
    pending?.destination?.matches(current) == true && allowed(current.account)
  }

  /** A different owner cannot consume or erase the pending operation. */
  fun take(current: ScheduleDestination): ManualScheduleAction? = synchronized(registry) {
    val action = pending ?: return null
    if (action.destination.owner !== current.owner) {
      return null
    }
    pending = null
    action.takeIf { it.destination.matches(current) && allowed(current.account) }
  }
}
