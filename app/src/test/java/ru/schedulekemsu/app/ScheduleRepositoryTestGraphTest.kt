package ru.schedulekemsu.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

internal class ScheduleRepositoryTestGraphTest : EiosApiTestSupport() {
  @Test
  fun restoreAndAccountSwitchUseTheSameSessionAndInvalidateSharedState() = runBlocking {
    val api = testApi { error("Local restoration must not access the network") }
    val stored = Session("first", null, null, null, accountType = AccountType.STUDENT)
    var reads = 0
    val graph = scheduleRepositoryTestGraph(
      api = api,
      restoreStoredSession = {
        reads++
        stored
      },
    )

    val initialEpoch = graph.requestGate.currentEpoch()
    val restored = checkNotNull(graph.localSessionRestorer.restoreLocalData())
    assertEquals(graph.authRepository.currentAccount(), restored.account)
    assertSame(stored, graph.sessionManager.session)
    assertSame(stored, graph.authRepository.session)
    assertEquals("first", graph.authorizedClient.currentAccount()?.login)
    val restoredEpoch = graph.requestGate.currentEpoch()
    assertNotSame(initialEpoch, restoredEpoch)

    val profile = UserProfile(role = AccountType.STUDENT, name = "First")
    graph.profileRepository.saveProfile(profile)
    assertEquals(profile, graph.profileRepository.cachedProfile())
    graph.authRepository.session =
      Session("second", null, null, null, accountType = AccountType.STUDENT)
    assertEquals("second", graph.authorizedClient.currentAccount()?.login)
    assertNotSame(restoredEpoch, graph.requestGate.currentEpoch())
    assertNull(graph.profileRepository.state.value.profile)
    assertEquals(1, reads)
  }
}
