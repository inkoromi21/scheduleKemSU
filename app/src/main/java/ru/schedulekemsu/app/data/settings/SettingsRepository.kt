package ru.schedulekemsu.app.data.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.LocalData
import ru.schedulekemsu.app.data.auth.SessionChangeEvent
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AppThemeMode

internal data class CacheClearState(val clearing: Boolean = false, val generation: Long = 0L)

internal interface SettingsStorage {
  suspend fun selectedSubgroups(login: String): Map<Int, Int>

  suspend fun setSelectedSubgroup(login: String, groupId: Int, subgroupId: Int?): Map<Int, Int>

  suspend fun cacheUsage(login: String): CacheUsage

  suspend fun clearCachedData(login: String)
}

internal class LocalDataSettingsStorage(private val local: LocalData) : SettingsStorage {
  override suspend fun selectedSubgroups(login: String): Map<Int, Int> =
    local.selectedSubgroups(login)

  override suspend fun setSelectedSubgroup(
    login: String,
    groupId: Int,
    subgroupId: Int?,
  ): Map<Int, Int> {
    val captured = local.accountContext
    return local.withCapturedGeneration(captured) {
      local.setSelectedSubgroup(login, groupId, subgroupId)
    }
  }

  override suspend fun cacheUsage(login: String): CacheUsage = local.cacheUsage(login)

  override suspend fun clearCachedData(login: String) {
    val captured = local.accountContext
    local.withCapturedGeneration(captured) {
      local.clearCachedData(login)
    }
  }
}

/**
 * Owns application appearance settings (preserved across logout), per-account subgroup choices
 * (cleared on logout per SEC-03), cache usage inspection, and coordinated cache cleanup.
 */
internal class SettingsRepository(
  private val authorizedClient: EiosAuthorizedClient,
  private val cacheStore: ScheduleCacheStore,
  private val appearanceStore: AppearanceStore = InMemoryAppearanceStore(),
  private val storage: SettingsStorage? = null,
  private val clearMemoryCaches: () -> Unit = {},
) {
  constructor(
    authorizedClient: EiosAuthorizedClient,
    cacheStore: ScheduleCacheStore,
    local: LocalData?,
    appearanceStore: AppearanceStore = InMemoryAppearanceStore(),
    clearMemoryCaches: () -> Unit = {},
  ) : this(
    authorizedClient = authorizedClient,
    cacheStore = cacheStore,
    appearanceStore = appearanceStore,
    storage = local?.let(::LocalDataSettingsStorage),
    clearMemoryCaches = clearMemoryCaches,
  )

  private data class SubgroupsGuard(val epoch: Any, val account: AccountIdentity)

  private val subgroupsState = MutableStateFlow<Map<Int, Int>>(emptyMap())
  private var subgroupsEpoch = Any()
  private var subgroupsOwner: AccountIdentity? = null
  private val cacheClearStateFlow = MutableStateFlow(CacheClearState())

  val theme: StateFlow<AppThemeMode> = appearanceStore.theme
  val selectedSubgroups: StateFlow<Map<Int, Int>> = subgroupsState.asStateFlow()
  val cacheClearState: StateFlow<CacheClearState> = cacheClearStateFlow.asStateFlow()

  // Session notifications cannot suspend or wait on storageLock. Rotate the epoch atomically.
  fun onSessionChanged(event: SessionChangeEvent) {
    when (event) {
      SessionChangeEvent.STUDENT_ROLE_RESOLVED -> Unit

      SessionChangeEvent.SESSION_REPLACED,
      SessionChangeEvent.LOGGED_OUT,
      -> synchronized(subgroupsState) {
        subgroupsEpoch = Any()
        subgroupsOwner = null
        subgroupsState.value = emptyMap()
      }
    }
  }

  suspend fun setTheme(mode: AppThemeMode) {
    appearanceStore.setTheme(mode)
  }

  /**
   * Reads and publishes subgroup selections serialized by [ScheduleCacheStore.withStorageLock]
   * so an older read cannot overwrite a newer [saveSelectedSubgroup] or leak across sessions.
   */
  suspend fun selectedSubgroups(): Map<Int, Int> {
    val guard = synchronized(subgroupsState) {
      val account = authorizedClient.currentAccount() ?: return emptyMap()
      SubgroupsGuard(subgroupsEpoch, account)
    }
    return cacheStore.withStorageLock {
      if (!isSubgroupsCurrent(guard)) {
        return@withStorageLock emptyMap()
      }
      if (storage == null) {
        return@withStorageLock readMemorySubgroups(guard)
      }
      val selected = storage.selectedSubgroups(guard.account.login)
      publishSubgroups(guard, selected) ?: emptyMap()
    }
  }

  /**
   * Persists and publishes a subgroup choice under [ScheduleCacheStore.withStorageLock],
   * rejecting stale writes after logout or account replacement.
   */
  suspend fun saveSelectedSubgroup(
    groupId: Int,
    subgroupId: Int?,
    expected: AccountIdentity? = authorizedClient.currentAccount(),
  ): Map<Int, Int> {
    val guard = expected?.let(::captureSubgroupsGuard) ?: throw EiosSessionUnavailable()
    return cacheStore.withStorageLock {
      if (!isSubgroupsCurrent(guard)) {
        throw EiosSessionUnavailable()
      }
      if (storage == null) {
        return@withStorageLock updateMemorySubgroup(guard, groupId, subgroupId)
      }
      val selected = storage.setSelectedSubgroup(guard.account.login, groupId, subgroupId)
      publishSubgroups(guard, selected) ?: throw EiosSessionUnavailable()
    }
  }

  private fun captureSubgroupsGuard(expected: AccountIdentity): SubgroupsGuard? =
    synchronized(subgroupsState) {
      if (!authorizedClient.isSameScheduleAccount(expected)) {
        return null
      }
      SubgroupsGuard(subgroupsEpoch, expected)
    }

  private fun isSubgroupsCurrentLocked(guard: SubgroupsGuard): Boolean =
    subgroupsEpoch === guard.epoch && authorizedClient.isSameScheduleAccount(guard.account)

  private fun isSubgroupsCurrent(guard: SubgroupsGuard): Boolean =
    synchronized(subgroupsState) { isSubgroupsCurrentLocked(guard) }

  private fun publishSubgroups(guard: SubgroupsGuard, selected: Map<Int, Int>): Map<Int, Int>? =
    synchronized(subgroupsState) {
      if (!isSubgroupsCurrentLocked(guard)) {
        return null
      }
      val snapshot = selected.toMap()
      subgroupsOwner = authorizedClient.currentAccount() ?: guard.account
      subgroupsState.value = snapshot
      snapshot
    }

  private fun readMemorySubgroups(guard: SubgroupsGuard): Map<Int, Int> =
    synchronized(subgroupsState) {
      if (!isSubgroupsCurrentLocked(guard)) {
        return emptyMap()
      }
      if (subgroupsOwner?.matchesScheduleAccount(guard.account) == true) {
        subgroupsState.value
      } else {
        subgroupsOwner = authorizedClient.currentAccount() ?: guard.account
        subgroupsState.value = emptyMap()
        emptyMap()
      }
    }

  private fun updateMemorySubgroup(
    guard: SubgroupsGuard,
    groupId: Int,
    subgroupId: Int?,
  ): Map<Int, Int> = synchronized(subgroupsState) {
    if (!isSubgroupsCurrentLocked(guard)) {
      throw EiosSessionUnavailable()
    }
    val current = if (subgroupsOwner?.matchesScheduleAccount(guard.account) == true) {
      subgroupsState.value
    } else {
      emptyMap()
    }
    val updated = if (subgroupId == null) {
      current - groupId
    } else {
      current + (groupId to subgroupId)
    }
    subgroupsOwner = authorizedClient.currentAccount() ?: guard.account
    subgroupsState.value = updated
    updated
  }

  suspend fun cacheUsage(login: String): CacheUsage? {
    val account = authorizedClient.currentAccount()
      ?.takeIf { current -> current.login == login }
      ?: return null
    val usage = storage?.cacheUsage(login) ?: return null
    return usage.takeIf { authorizedClient.isSameAccount(account) }
  }

  suspend fun clearCachedData(
    login: String,
    expected: AccountIdentity? = authorizedClient.currentAccount(),
  ) = cacheStore.withStorageLock {
    val account = authorizedClient.currentAccount() ?: throw EiosSessionUnavailable()
    if (account.login != login || expected?.matchesScheduleAccount(account) != true) {
      throw EiosSessionUnavailable()
    }
    cacheClearStateFlow.update { current -> current.copy(clearing = true) }
    try {
      clearMemoryCaches()
      storage?.clearCachedData(login)
      if (!authorizedClient.isSameAccount(account)) {
        throw EiosSessionUnavailable()
      }
    } finally {
      // Retire requests started while disk cleanup was running, even on failure.
      try {
        clearMemoryCaches()
      } finally {
        cacheClearStateFlow.update { current ->
          CacheClearState(clearing = false, generation = current.generation + 1L)
        }
      }
    }
  }
}
