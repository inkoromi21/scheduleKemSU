package ru.schedulekemsu.app

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.data.profile.PhotoCodec
import ru.schedulekemsu.app.di.AppContainer
import ru.schedulekemsu.app.domain.calendar.academicWeekForDay
import ru.schedulekemsu.app.domain.model.AccountType

internal class DemoTransportTest {
  private val demo = DemoTransport { account ->
    byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, account.toByte())
  }

  @Test
  fun transportNeverFallsThroughOnMissingRoutesOrSimulatedFailures() = runBlocking {
    var waited = 0L
    val transport = DemoTransport(waitForResponse = { waited = it }) { error("Unexpected photo") }
    val client = transport.client()
    try {
      val target = "https://demo.invalid/unknown"
      transport.select(DemoMode.OFFLINE)
      assertTrue(runCatching { client.get(target) }.exceptionOrNull() is IOException)
      transport.select(DemoMode.ERROR)
      assertEquals(HttpStatusCode.ServiceUnavailable, client.get(target).status)
      transport.select(DemoMode.SLOW)
      val response = client.get(target) { headers.append("Cookie", "accessToken=demo-a1") }
      assertEquals(HttpStatusCode.NotFound, response.status)
      assertEquals(2_000L, waited)
    } finally {
      client.close()
    }
  }

  private fun graph(saved: Session? = null): AppContainer {
    val policy = NetworkPolicy()
    val network = NetworkCoordinator(policy)
    return AppContainer(
      policy = policy,
      clock = SystemNetworkClock,
      network = network,
      networkStatus = demo.status,
      api = demo.api(network),
      readStoredSession = { saved },
      photoCodec = object : PhotoCodec {
        override suspend fun validateAndEncode(bytes: ByteArray) = bytes.last().toString()
      },
    )
  }

  @Test
  fun studentLoadsTermProfileAndBothExternalSchedules() = runBlocking {
    val app = graph()
    try {
      val student = checkNotNull(app.authRepository.login("demo1", "demo"))
      assertEquals(AccountType.STUDENT, student.role)
      val own = app.ownScheduleRepository.refreshSchedules(null).single()
      assertEquals("ДЕМО-101", own.choice.name)
      assertEquals(setOf(Int.MIN_VALUE + 1, Int.MIN_VALUE + 2), own.subgroupNamesById.keys)
      assertEquals(7, own.days.size)
      val day = kemerovoDay()
      val week = parseCurrentDayInfo(Json.parseToJsonElement(demoCalendar(day)).jsonObject)
      assertNotNull(week)
      assertNotEquals(week?.parity, academicWeekForDay(day + 7, week)?.parity)
      val numbers = (0 until 18).map { offset ->
        val body = Json.parseToJsonElement(demoCalendar(day + offset * 7)).jsonObject
        checkNotNull(parseCurrentDayInfo(body)).number
      }
      assertEquals((1..18).toSet(), numbers.toSet())
      assertTrue(
        numbers.zipWithNext().all { (left, right) ->
          right == checkNotNull(left) % 18 + 1
        }
      )
      val monday = own.days.first().lessons
      assertEquals(setOf(Week.ODD, Week.EVEN, Week.BOTH), monday.map { it.week }.toSet())
      assertTrue(monday.all { it.weeks == WeekRange.Bounded(1, 18) })
      val profile = app.profileRepository.profile(null, false, {}) {}
      assertEquals("1", profile.photo)
      assertTrue(profile.name.orEmpty().contains("Демо 1"))
      val external = app.externalScheduleRepository
      val group = app.directoryRepository.catalog(Catalog.GROUPS, 2).single()
      assertEquals("ДЕМО-102", external.loadRequestedSchedule(group, false).choice.name)
      val teacher = app.directoryRepository.catalog(Catalog.TEACHERS).single()
      assertEquals(DEMO_TEACHER, teacher.name)
      assertTrue(external.loadRequestedSchedule(teacher, false).days.first().lessons.isNotEmpty())
    } finally {
      app.close()
    }
  }

  @Test
  fun restoredSessionSurvivesOfflineAndLogoutSeparatesAccounts() = runBlocking {
    val first = graph()
    val saved = try {
      checkNotNull(first.authRepository.login("demo1", "demo"))
    } finally {
      first.close()
    }
    val app = graph(saved)
    try {
      demo.select(DemoMode.OFFLINE)
      assertFalse(app.networkStatus.current().online)
      assertEquals("demo1", app.authRepository.restoreStoredSession()?.login)
      demo.select(DemoMode.ONLINE)
      app.authRepository.ensureSessionReady()
      assertEquals(
        "ДЕМО-101",
        app.ownScheduleRepository.refreshSchedules(null).single().choice.name
      )
      app.authRepository.logout()
      assertNull(app.authRepository.currentAccount())
      assertEquals("demo2", app.authRepository.login("demo2", "demo")?.login)
      assertEquals(
        "ДЕМО-102",
        app.ownScheduleRepository.refreshSchedules(null).single().choice.name
      )
    } finally {
      app.close()
    }
  }

  @Test
  fun partialGroupsSurviveFailureAndCompleteOnReconnect() = runBlocking {
    val app = graph()
    try {
      checkNotNull(app.authRepository.login("demo1", "demo"))
      val directory = app.directoryRepository
      demo.select(DemoMode.PARTIAL)
      val failure = runCatching {
        directory.loadScheduleDirectory(Catalog.GROUPS)
      }.exceptionOrNull()
      assertTrue(failure is EiosError)
      assertEquals("ДЕМО-101", directory.partialGroups().single().choice.name)
      demo.select(DemoMode.ONLINE)
      directory.loadScheduleDirectory(Catalog.GROUPS, force = true)
      val groups = directory.scheduleDirectory(ScheduleKind.GROUP)
      assertEquals(setOf("ДЕМО-101", "ДЕМО-102"), groups.map { it.choice.name }.toSet())
    } finally {
      app.close()
    }
  }
}
