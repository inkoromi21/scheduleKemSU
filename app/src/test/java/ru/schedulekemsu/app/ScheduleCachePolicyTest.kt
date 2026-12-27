package ru.schedulekemsu.app

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.hours

internal class ScheduleCachePolicyTest : EiosApiTestSupport() {
    private fun table(kind: ScheduleKind, personal: Boolean, receivedAt: Long?) = TimeTable(
        ScheduleSnapshot(
            id = 1,
            name = "Test",
            kind = kind,
            week = Week.ODD,
            body = JsonObject(emptyMap()),
            savedAt = "",
            personal = personal,
            receivedAt = receivedAt
        ),
        emptyList()
    )

  @Test
  fun repositoryUsesInjectedClockAndPolicyForScheduleFreshness() {
    val clock = FakeNetworkClock(1_000_000L)
    val policy = NetworkPolicy(
      scheduleSyncInterval = 1.hours,
      relatedScheduleSyncInterval = 24.hours,
    )
    val graph = scheduleRepositoryTestGraph(
      api = testApi { error("No network expected") },
      policy = policy,
      clock = clock,
    )
    val own = graph.ownScheduleRepository
    val external = graph.externalScheduleRepository
    val personal = table(ScheduleKind.GROUP, personal = true, receivedAt = clock.epochMillis())
    val related = table(ScheduleKind.TEACHER, personal = false, receivedAt = clock.epochMillis())

    assertFalse(own.shouldRefreshPersonalSchedule(listOf(personal)))
    assertTrue(own.shouldRefreshPersonalSchedule(listOf(personal), force = true))
    assertFalse(external.shouldRefreshRelatedSchedule(related))

    clock.advanceBy(1.hours)

    assertTrue(own.shouldRefreshPersonalSchedule(listOf(personal)))
    assertFalse(external.shouldRefreshRelatedSchedule(related))
    assertTrue(external.shouldRefreshRelatedSchedule(related, force = true))

    clock.advanceBy(23.hours)
    assertTrue(external.shouldRefreshRelatedSchedule(related))
  }

  @Test
  fun missingScheduleDataAndMissingTimestampsRequireRefresh() {
    val clock = FakeNetworkClock(1_000_000L)
    val graph = scheduleRepositoryTestGraph(
      api = testApi { error("No network expected") },
      clock = clock,
    )
    val own = graph.ownScheduleRepository
    val external = graph.externalScheduleRepository
    val personalWithoutTimestamp = table(ScheduleKind.GROUP, personal = true, receivedAt = null)
    val relatedWithoutTimestamp = table(ScheduleKind.TEACHER, personal = false, receivedAt = null)

    assertTrue(own.shouldRefreshPersonalSchedule(emptyList()))
    assertTrue(own.shouldRefreshPersonalSchedule(listOf(personalWithoutTimestamp)))
    assertTrue(external.shouldRefreshRelatedSchedule(relatedWithoutTimestamp))
    assertTrue(own.shouldRefreshPersonalSchedule(listOf(personalWithoutTimestamp), force = true))
  }

  @Test
  fun reopeningUsesTtlOnlyForCoveredDaysAndLeavesGapsToDayLoader() {
    val clock = FakeNetworkClock(1_000_000L)
    val graph = scheduleRepositoryTestGraph(
      api = testApi { error("Unexpected request") },
      policy = NetworkPolicy(relatedScheduleSyncInterval = 24.hours),
      clock = clock,
    )
    val external = graph.externalScheduleRepository
    val monday = mondayOf(20801)
    val snapshot = table(
      kind = ScheduleKind.TEACHER,
      personal = false,
      receivedAt = clock.epochMillis(),
    ).snapshot.copy(
      referenceDay = monday,
      referenceWeek = 1,
      storedPeriodKey = "browser:$monday",
      firstDay = monday,
      lastDay = monday + 6,
    )
    val cached = TimeTable(snapshot, listOf(ScheduleDay("Пн", emptyList(), 1)))
    val calendar = LocalAcademicCalendar(null, emptyMap())
    assertFalse(external.shouldRefreshOnOpen(cached, monday, calendar))
    assertTrue(external.shouldRefreshRelatedSchedule(cached, force = true))

    clock.advanceBy(25.hours)

    assertTrue(external.shouldRefreshOnOpen(cached, monday, calendar))
    assertFalse(external.shouldRefreshOnOpen(cached, monday + 7, calendar))
    assertFalse(external.shouldRefreshOnOpen(cached, monday + 1, calendar))
    val personal = TimeTable(snapshot.copy(personal = true), cached.days)
    assertFalse(external.shouldRefreshOnOpen(personal, monday, calendar))
  }
}
