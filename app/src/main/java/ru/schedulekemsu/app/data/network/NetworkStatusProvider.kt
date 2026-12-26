package ru.schedulekemsu.app.data.network

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import ru.schedulekemsu.app.ScheduleConnection

internal interface NetworkStatusProvider {
  fun current(): ScheduleConnection

  val connections: Flow<ScheduleConnection>
}

internal class StaticNetworkStatusProvider(
  initial: ScheduleConnection = ScheduleConnection(online = true),
) : NetworkStatusProvider {
  private val state = MutableStateFlow(initial)

  override fun current(): ScheduleConnection = state.value

  override val connections: Flow<ScheduleConnection> = state.asStateFlow()

  fun update(connection: ScheduleConnection) {
    state.value = connection
  }
}
