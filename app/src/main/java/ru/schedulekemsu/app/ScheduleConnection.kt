package ru.schedulekemsu.app

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

internal data class ScheduleConnection(val online: Boolean = false)

internal fun ConnectivityManager.scheduleConnection(): ScheduleConnection {
    val network = activeNetwork ?: return ScheduleConnection()
    val caps = getNetworkCapabilities(network) ?: return ScheduleConnection()
    return caps.scheduleConnection()
}

private fun NetworkCapabilities.scheduleConnection(): ScheduleConnection {
    val online = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    return ScheduleConnection(online)
}

internal fun ConnectivityManager.scheduleConnections() = callbackFlow {
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) { trySend(ScheduleConnection()) }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            trySend(capabilities.scheduleConnection())
        }
    }
    registerDefaultNetworkCallback(callback)
    trySend(scheduleConnection())
    awaitClose { unregisterNetworkCallback(callback) }
}.distinctUntilChanged()
