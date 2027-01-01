package ru.schedulekemsu.app.data.study

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.LocalData
import ru.schedulekemsu.app.OwnGroup
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.ProfileStudy
import ru.schedulekemsu.app.data.auth.SessionChangeEvent
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.number
import ru.schedulekemsu.app.numberOrNull
import ru.schedulekemsu.app.objects
import ru.schedulekemsu.app.requiredText
import ru.schedulekemsu.app.text

/** The single group snapshot belongs to one login and session generation. */
internal class StudyRepository(
  private val authorizedClient: EiosAuthorizedClient,
  private val requestGate: ScheduleRequestGate,
  private val local: LocalData? = null,
  private val onSemesterChanged: () -> Unit = {},
) {
  internal class Snapshot(
    val epoch: Any = Any(),
    val account: AccountIdentity? = null,
    val ownGroups: List<OwnGroup> = emptyList(),
  )

  private val groups = AtomicReference(Snapshot())
  val profileStudyChanges: Flow<Int> = local?.profileStudyChanges ?: emptyFlow()

  fun onSessionChanged(event: SessionChangeEvent) {
    if (event != SessionChangeEvent.STUDENT_ROLE_RESOLVED) {
      clearMemoryCache()
    }
  }

  fun clearMemoryCache() {
    groups.set(Snapshot())
  }

  fun currentSnapshot(): Snapshot {
    val snapshot = groups.get()
    val current = authorizedClient.currentAccount()
    return if (snapshot.account?.matchesScheduleAccount(current) == true) {
      snapshot
    } else {
      Snapshot()
    }
  }

  fun currentOwnGroups(): List<OwnGroup> = currentSnapshot().ownGroups

  private fun isCurrent(account: AccountIdentity, start: Snapshot): Boolean =
    groups.get().epoch === start.epoch && authorizedClient.isSameAccount(account)

  private fun ensureCurrent(account: AccountIdentity, start: Snapshot) {
    if (!isCurrent(account, start)) {
      throw EiosSessionUnavailable()
    }
  }

  suspend fun readCachedGroups(account: AccountIdentity): List<OwnGroup> {
    val start = groups.get()
    ensureCurrent(account, start)
    val cached = local?.readOwnGroups(account.login).orEmpty()
    ensureCurrent(account, start)
    return cached
  }

  /** A delayed disk read must never overwrite a newer network snapshot or undo a clear. */
  suspend fun restoreOwnGroups(account: AccountIdentity) {
    val start = groups.get()
    val cached = readCachedGroups(account)
    if (cached.isNotEmpty() && start.ownGroups.isEmpty()) {
      groups.compareAndSet(start, Snapshot(start.epoch, account, cached))
    }
    ensureCurrent(account, start)
  }

  suspend fun readProfileStudies(login: String): List<ProfileStudy>? {
    val account = authorizedClient.currentAccount()
      ?.takeIf { current -> current.login == login && current.role == AccountType.STUDENT }
      ?: return null
    val start = groups.get()
    val studies = local?.readProfileStudies(login).orEmpty()
    return studies.takeIf { isCurrent(account, start) }
  }

  /** Browser profiles only consume local evidence, even on a forced profile refresh. */
  suspend fun loadProfileGroups(
    account: AccountIdentity,
    refresh: Boolean,
    browser: Boolean,
    stillCurrent: () -> Boolean,
  ) {
    val start = groups.get()
    if (!refresh || browser) {
      if (currentOwnGroups().isEmpty()) {
        restoreOwnGroups(account)
      }
      val cached = currentOwnGroups()
      if (cached.isNotEmpty() || browser) {
        ProfileDiagnostics.logStudyYears(cached)
        return
      }
    }
    if (!stillCurrent()) {
      throw EiosSessionUnavailable()
    }
    ensureCurrent(account, start)
    loadOwnGroups(account)
  }

  /** Capture the owner before dispatch. Gate handles request sharing, LocalData serializes writes. */
  suspend fun loadOwnGroups(
    account: AccountIdentity = authorizedClient.currentAccount() ?: throw EiosSessionUnavailable(),
  ): List<Choice> {
    val start = groups.get()
    val storageContext = local?.accountContext
    ensureCurrent(account, start)
    return withContext(Dispatchers.IO) {
      ensureCurrent(account, start)
      val items = requestGate.read(Catalog.OWN.method).objects(Catalog.OWN.list)
      ensureCurrent(account, start)
      val updated = parseGroups(items)
      ProfileDiagnostics.logStudyYears(updated)
      if (local != null && storageContext != null) {
        local.withCapturedGeneration(storageContext) {
          ensureCurrent(account, start)
          local.saveOwnGroups(account.login, updated)
        }
      }
      publishGroups(account, start, updated)
      updated.map { group -> Choice(group.id, group.name, Catalog.OWN.kind) }.sortedBy(Choice::name)
    }
  }

  /** Only the winning publication may notify the calendar about a confirmed transition. */
  private fun publishGroups(account: AccountIdentity, start: Snapshot, updated: List<OwnGroup>) {
    val next = Snapshot(start.epoch, account, updated)
    while (true) {
      val previous = groups.get()
      ensureCurrent(account, start)
      if (groups.compareAndSet(previous, next)) {
        if (previous.account?.matchesScheduleAccount(account) == true &&
          hasSemesterChanged(previous.ownGroups, updated)
        ) {
          ensureCurrent(account, start)
          onSemesterChanged()
        }
        ensureCurrent(account, start)
        return
      }
    }
  }

  private fun parseGroups(items: List<JsonObject>): List<OwnGroup> = items.map { item ->
    OwnGroup(
      id = item.number("groupId"),
      name = item.requiredText("groupName"),
      instituteId = item.numberOrNull("facultyId"),
      instituteName = item.text("facultyName"),
      studyYear = item.numberOrNull("studyYear"),
      semesterId = item.numberOrNull("semesterId"),
    )
  }

  private fun hasSemesterChanged(previous: List<OwnGroup>, updated: List<OwnGroup>): Boolean =
    updated.any { candidate ->
      candidate.semesterId != null && previous.any { existing ->
        existing.id == candidate.id &&
          existing.semesterId != null &&
          existing.semesterId != candidate.semesterId
      }
    }
}
