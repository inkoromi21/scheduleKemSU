package ru.schedulekemsu.app

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

// Keep runBlocking's event loop and real MockEngine dispatch. Only coroutine deadlines
// are advanced explicitly, after the test has reached a known suspension point.
@OptIn(InternalCoroutinesApi::class)
internal class DeadlineDispatcher(
    context: CoroutineContext,
    private val loop: CoroutineDispatcher = context[ContinuationInterceptor] as CoroutineDispatcher
) : CoroutineDispatcher(), Delay by (loop as Delay) {
    private class Alarm(val at: Long, val task: Runnable)
    private val alarms = mutableListOf<Alarm>()
    private var now = 0L

    override fun dispatch(context: CoroutineContext, block: Runnable) = loop.dispatch(context, block)

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        val alarm = synchronized(alarms) { Alarm(now + timeMillis, block).also { alarms.add(it) } }
        return DisposableHandle { synchronized(alarms) { alarms.remove(alarm) } }
    }

    fun advanceBy(millis: Long) {
        val due = synchronized(alarms) {
            now += millis
            alarms.filter { it.at <= now }.sortedBy { it.at }.also { alarms.removeAll(it.toSet()) }
        }
        due.forEach { it.task.run() }
    }
}
