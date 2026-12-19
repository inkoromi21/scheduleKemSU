package ru.schedulekemsu.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

internal class NetworkCoordinatorTest {
    private val operation = NetworkOperation.GROUP_SCHEDULE

    @Test
    fun priorityAndFifoAreAppliedToTheSameQueue() = runBlocking {
        withTimeout(5_000) {
            val clock = FakeNetworkClock()
            val coordinator = NetworkCoordinator(NetworkPolicy(maxConcurrentRequests = 1), clock)
            val gate = CompletableDeferred<Unit>()
            val holder = async(start = CoroutineStart.UNDISPATCHED) { coordinator.execute(operation) { gate.await() } }
            val order = mutableListOf<Int>()
            val priorities = listOf(
                NetworkPriority.PREFETCH, NetworkPriority.SYNC, NetworkPriority.INTERACTIVE,
                NetworkPriority.AUTH, NetworkPriority.INTERACTIVE, NetworkPriority.SYNC, NetworkPriority.PREFETCH
            )
            val queued = priorities.mapIndexed { index, priority ->
                async(NetworkWork(priority), start = CoroutineStart.UNDISPATCHED) {
                    coordinator.execute(operation) { order.add(index) }
                }
            }
            clock.advanceBy(2.seconds)
            assertEquals(priorities, coordinator.pending().map { it.priority })
            assertTrue(coordinator.pending().all { it.waited == 2.seconds })
            gate.complete(Unit)
            holder.await()
            queued.awaitAll()
            assertEquals(listOf(3, 2, 4, 1, 5, 0, 6), order)
            assertTrue(coordinator.pending().isEmpty())
        }
    }

    @Test
    fun cancellationBeforeAndImmediatelyAfterAdmissionCannotLeakEitherSlot() = runBlocking {
        withTimeout(5_000) {
            val coordinator = NetworkCoordinator()
            val holder = async(NetworkWork(NetworkPriority.SYNC), start = CoroutineStart.UNDISPATCHED) {
                coordinator.execute(operation) { awaitCancellation() }
            }
            val waiting = NetworkWork(NetworkPriority.PREFETCH)
            val cancelled = async(waiting, start = CoroutineStart.UNDISPATCHED) {
                coordinator.execute(operation) { fail("Cancelled waiter ran") }
            }
            assertEquals(1, coordinator.pending().size)
            cancelled.cancelAndJoin()
            assertTrue(coordinator.pending().isEmpty())

            val promoted = async(waiting, start = CoroutineStart.UNDISPATCHED) {
                coordinator.execute(operation) { fail("Cancelled after grant, before dispatch") }
            }
            assertEquals(1, coordinator.pending().size)
            // Grant synchronously, then cancel before the runBlocking event loop can resume it.
            coordinator.promote(waiting, NetworkPriority.INTERACTIVE)
            assertTrue(coordinator.pending().isEmpty())
            promoted.cancelAndJoin()
            coordinator.execute(operation) { assertTrue(holder.isActive) }
            holder.cancelAndJoin()
            val sync = async(NetworkWork(NetworkPriority.SYNC), start = CoroutineStart.UNDISPATCHED) {
                coordinator.execute(operation) { awaitCancellation() }
            }
            coordinator.execute(operation) { assertTrue(sync.isActive) }
            sync.cancelAndJoin()
        }
    }

    @Test
    fun promotionPreservesArrivalOrderAndDoesNotReclassifyRunningSlots() = runBlocking {
        withTimeout(5_000) {
            val coordinator = NetworkCoordinator()
            val work = NetworkWork(NetworkPriority.PREFETCH)
            val active = async(work, start = CoroutineStart.UNDISPATCHED) {
                coordinator.execute(operation) { awaitCancellation() }
            }
            val other = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.execute(operation) { awaitCancellation() }
            }
            val order = mutableListOf<Int>()
            val pending = listOf(work, NetworkWork(NetworkPriority.INTERACTIVE), NetworkWork(NetworkPriority.SYNC))
                .mapIndexed { index, queued ->
                    async(queued, start = CoroutineStart.UNDISPATCHED) {
                        coordinator.execute(operation) { order.add(index) }
                    }
                }
            coordinator.promote(work, NetworkPriority.INTERACTIVE)
            other.cancelAndJoin()
            pending[0].await()
            pending[1].await()
            assertEquals(listOf(0, 1), order)
            assertEquals(NetworkPriority.SYNC, coordinator.pending().single().priority)
            active.cancelAndJoin()
            pending.last().await()
            assertEquals(listOf(0, 1, 2), order)
        }
    }

    @Test
    fun failureReleasesCapacityForNextBackgroundRequest() = runBlocking(NetworkWork(NetworkPriority.SYNC)) {
        withTimeout(5_000) {
            val coordinator = NetworkCoordinator()
            val error = IOException()
            val failure = runCatching { coordinator.execute(operation) { throw error } }.exceptionOrNull()
            assertSame(error, failure)
            coordinator.execute(operation) { assertTrue(coordinator.pending().isEmpty()) }
        }
    }
}
