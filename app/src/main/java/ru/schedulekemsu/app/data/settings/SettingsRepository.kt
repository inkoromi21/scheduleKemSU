package ru.schedulekemsu.app.data.settings

import kotlinx.coroutines.flow.StateFlow
import ru.schedulekemsu.app.CacheUsage
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.LocalData
import ru.schedulekemsu.app.data.network.EiosAuthorizedClient
import ru.schedulekemsu.app.domain.model.AppThemeMode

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
  private val appearanceStore: AppearanceStore = InMemoryAppearanceStore(),
  private val storage: SettingsStorage? = null,
  private val clearMemoryCaches: () -> Unit = {},
) {
  constructor(
    authorizedClient: EiosAuthorizedClient,
    local: LocalData?,
    appearanceStore: AppearanceStore = InMemoryAppearanceStore(),
    clearMemoryCaches: () -> Unit = {},
  ) : this(
    authorizedClient = authorizedClient,
    appearanceStore = appearanceStore,
    storage = local?.let(::LocalDataSettingsStorage),
    clearMemoryCaches = clearMemoryCaches,
  )

  val theme: StateFlow<AppThemeMode> = appearanceStore.theme

  suspend fun setTheme(mode: AppThemeMode) {
    appearanceStore.setTheme(mode)
  }

  suspend fun selectedSubgroups(): Map<Int, Int> {
    val account = authorizedClient.currentAccount() ?: return emptyMap()
    val selected = storage?.selectedSubgroups(account.login).orEmpty()
    return selected.takeIf { authorizedClient.isSameAccount(account) }.orEmpty()
  }

  suspend fun saveSelectedSubgroup(groupId: Int, subgroupId: Int?): Map<Int, Int> {
    val account = authorizedClient.currentAccount() ?: throw EiosSessionUnavailable()
    if (!authorizedClient.isSameAccount(account)) {
      throw EiosSessionUnavailable()
    }
    val selected = storage?.setSelectedSubgroup(account.login, groupId, subgroupId).orEmpty()
    if (!authorizedClient.isSameAccount(account)) {
      throw EiosSessionUnavailable()
    }
    return selected
  }

  suspend fun cacheUsage(login: String): CacheUsage? {
    val account = authorizedClient.currentAccount()
      ?.takeIf { current -> current.login == login }
      ?: return null
    val usage = storage?.cacheUsage(login) ?: return null
    return usage.takeIf { authorizedClient.isSameAccount(account) }
  }

  suspend fun clearCachedData(login: String) {
    val account = authorizedClient.currentAccount()
      ?.takeIf { current -> current.login == login }
      ?: throw EiosSessionUnavailable()
    // Rotate in-memory epochs and cancel deduplicated requests before clearing disk storage so
    // concurrent repository writes cannot commit stale data after cleanup finishes.
    clearMemoryCaches()
    try {
      storage?.clearCachedData(login)
      if (!authorizedClient.isSameAccount(account)) {
        throw EiosSessionUnavailable()
      }
    } finally {
      clearMemoryCaches()
    }
  }
}
