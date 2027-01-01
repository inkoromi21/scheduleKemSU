package ru.schedulekemsu.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.domain.model.AccountType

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

  @Test
  fun registersSettingsSessionListenerOnceAndResetsSubgroupsAcrossSessionChanges() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/clear-tokens" -> request.reply(200, """{"success":true}""")
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val graph = scheduleRepositoryTestGraph(api = api)

    assertSame(
      graph.settingsRepository,
      graph.localSessionRestorer.dependency("settingsRepository"),
    )
    val listeners = graph.authRepository.sessionChangeListeners()
    assertEquals(6, listeners.size)
    assertEquals(6, listeners.toSet().size)

    // Role resolution within the same session preserves selected subgroups.
    graph.authRepository.session =
      Session("student-a", "access-a", null, null, accountType = null)
    graph.settingsRepository.saveSelectedSubgroup(42, 101)
    assertEquals(mapOf(42 to 101), graph.settingsRepository.selectedSubgroups.value)
    graph.authRepository.session =
      Session("student-a", "access-a", null, null, accountType = AccountType.STUDENT)
    assertEquals(mapOf(42 to 101), graph.settingsRepository.selectedSubgroups.value)

    // Account switch A -> B resets subgroups state via the registered session listener.
    graph.authRepository.session =
      Session("student-b", "access-b", null, null, accountType = AccountType.STUDENT)
    assertTrue(graph.settingsRepository.selectedSubgroups.value.isEmpty())

    // Same-login replacement B -> B also resets subgroups state.
    graph.settingsRepository.saveSelectedSubgroup(42, 202)
    assertEquals(mapOf(42 to 202), graph.settingsRepository.selectedSubgroups.value)
    graph.authRepository.session =
      Session("student-b", "access-b-new", null, null, accountType = AccountType.STUDENT)
    assertTrue(graph.settingsRepository.selectedSubgroups.value.isEmpty())

    // Logout resets subgroups state.
    graph.settingsRepository.saveSelectedSubgroup(42, 303)
    assertEquals(mapOf(42 to 303), graph.settingsRepository.selectedSubgroups.value)
    graph.authRepository.logout()
    assertTrue(graph.settingsRepository.selectedSubgroups.value.isEmpty())
  }

  private fun Any.dependency(name: String): Any =
    checkNotNull(javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this))

  @Suppress("UNCHECKED_CAST")
  private fun AuthRepository.sessionChangeListeners(): List<Any> =
    dependency("sessionChangeListeners") as List<Any>
}
