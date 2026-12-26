package ru.schedulekemsu.app.data.network

import android.content.Context
import android.net.ConnectivityManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.shareIn
import ru.schedulekemsu.app.ScheduleConnection
import ru.schedulekemsu.app.scheduleConnection
import ru.schedulekemsu.app.scheduleConnections

/**
 * Android implementation of [NetworkStatusProvider] backed by application-scoped
 * [ConnectivityManager]. Shares a single active network callback across all collectors
 * to avoid duplicate OS listeners and Activity Context leaks.
 */
internal class AndroidNetworkStatusProvider(context: Context, scope: CoroutineScope) :
  NetworkStatusProvider {
  private val connectivity: ConnectivityManager? =
    context.applicationContext.getSystemService(ConnectivityManager::class.java)

  override fun current(): ScheduleConnection =
    connectivity?.scheduleConnection() ?: ScheduleConnection()

  override val connections: Flow<ScheduleConnection> =
    connectivity?.scheduleConnections()
      ?.shareIn(scope, SharingStarted.WhileSubscribed(), replay = 1)
      ?: flowOf(ScheduleConnection())
}
