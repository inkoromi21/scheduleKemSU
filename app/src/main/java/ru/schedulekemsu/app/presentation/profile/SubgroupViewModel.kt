package ru.schedulekemsu.app.presentation.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.schedule.own.OwnScheduleRepository
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType

internal data class SubgroupChoice(val id: Int, val name: String, val names: Map<Int, String?>) {
  val options = listOf<Int?>(null) + names.keys.sorted()
}

internal data class SubgroupUiState(
  val account: AccountIdentity? = null,
  val groups: List<SubgroupChoice> = emptyList(),
  val savedSubgroups: Map<Int, Int> = emptyMap(),
  val subgroupWrites: Set<Int> = emptySet(),
  val subgroupMessage: String? = null,
)

/** Only the visible student block needs choices. Accepted writes belong to the Activity. */
internal class SubgroupViewModel(
  private val authRepository: AuthRepository,
  private val settingsRepository: SettingsRepository,
  private val ownScheduleRepository: OwnScheduleRepository,
  private val accountStorageContextProvider: () -> CoroutineContext,
  coroutineScope: CoroutineScope?,
) : ViewModel(coroutineScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) {
  private data class Writes(
    val owner: AccountIdentity?,
    val groups: Set<Int> = emptySet(),
    val message: String? = null,
  )

  private val writes = MutableStateFlow(Writes(authRepository.currentAccount()))

  init {
    viewModelScope.launch {
      authRepository.state.map { it.account }.distinctUntilChanged().collect { account ->
        writes.update {
          if (it.owner == account) {
            it
          } else {
            Writes(account)
          }
        }
      }
    }
  }

  @OptIn(ExperimentalCoroutinesApi::class)
  val uiState = writes.map { it.owner }.distinctUntilChanged().flatMapLatest { account ->
    if (account?.role != AccountType.STUDENT) {
      return@flatMapLatest flowOf(SubgroupUiState())
    }
    val choices = ownScheduleRepository.personalGroups(account).map { tables ->
      tables.map { table ->
        SubgroupChoice(table.choice.id, table.choice.name, table.subgroupNamesById)
      }
    }
    combine(writes, choices, settingsRepository.selectedSubgroups) { status, groups, saved ->
      if (status.owner == account && account.matchesAccount(authRepository.currentAccount())) {
        SubgroupUiState(account, groups, saved, status.groups, status.message)
      } else {
        SubgroupUiState()
      }
    }
  }.stateIn(
    viewModelScope,
    SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
    SubgroupUiState()
  )

  fun selectSubgroup(owner: AccountIdentity, groupId: Int, subgroupId: Int?) {
    val state = uiState.value
    val account = state.account?.takeIf { it == owner } ?: return
    val group = state.groups.singleOrNull { it.id == groupId } ?: return
    if (subgroupId !in group.options ||
      !account.matchesAccount(authRepository.currentAccount())
    ) {
      return
    }
    do {
      val status = writes.value
      if (status.owner != account || groupId in status.groups) {
        return
      }
      val pending = status.copy(groups = status.groups + groupId, message = null)
    } while (!writes.compareAndSet(status, pending))

    viewModelScope.launch(accountStorageContextProvider()) {
      var message: String? = null
      try {
        settingsRepository.saveSelectedSubgroup(groupId, subgroupId, account)
        message = "Выбор подгруппы сохранён."
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        message = "Не удалось сохранить подгруппу. Попробуйте ещё раз."
      } finally {
        writes.update { status ->
          if (status.owner == account && account.matchesAccount(authRepository.currentAccount())) {
            status.copy(groups = status.groups - groupId, message = message)
          } else {
            status
          }
        }
      }
    }
  }
}
