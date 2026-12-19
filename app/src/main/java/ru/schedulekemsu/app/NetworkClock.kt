package ru.schedulekemsu.app

import kotlin.time.TimeSource

internal interface NetworkClock {
    // Marks are process-local. Only epoch milliseconds can be persisted across restarts.
    val monotonic: TimeSource
    fun epochMillis(): Long
}

internal object SystemNetworkClock : NetworkClock {
    override val monotonic: TimeSource = TimeSource.Monotonic
    override fun epochMillis(): Long = System.currentTimeMillis()
}
