package ru.schedulekemsu.app.data.schedule

import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkOperation
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.NetworkPriority
import ru.schedulekemsu.app.NetworkWork
import ru.schedulekemsu.app.ScheduleCalendarData
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleRepository as LegacyScheduleRepository
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.TimeTable
import ru.schedulekemsu.app.UnconfirmedSchedule
import ru.schedulekemsu.app.Week
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.auth.LocalSessionRestorer
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.external.ExternalScheduleRepository
import ru.schedulekemsu.app.data.schedule.load.ScheduleTableLoader
import ru.schedulekemsu.app.data.schedule.own.OwnScheduleRepository
import ru.schedulekemsu.app.data.schedule.sync.SemesterSynchronizer
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.kemerovoDay
import ru.schedulekemsu.app.reply

internal class ScheduleRepositoryTest : EiosApiTestSupport() {
  @Test
  fun facadeDelegatesScheduleOperationsWithoutExtraNetworkRequests() = runBlocking {
    val paths = CopyOnWriteArrayList<String>()
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val api = testApi { request ->
      paths += request.url.encodedPath
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)
        "/api/schedule/integration/weekList" -> request.reply(200, WEEK_LIST)
        "/api/schedule/integration/getGroupSheduleTable" -> request.reply(200, GROUP_RESPONSE)
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api, clock = clock)
    val group = Choice(42, "ПИ-251", ScheduleKind.GROUP)

    assertTrue(bundle.externalScheduleRepository.supportsPerWeekDownload)
    assertTrue(bundle.facade.supportsPerWeekDownload)

    val loaded = bundle.facade.loadRequestedSchedule(group, knownPersonal = true)
    assertEquals(group, loaded.choice)
    assertTrue(loaded.snapshot.personal)
    assertEquals(1, loaded.days.size)
    assertEquals(
      listOf(
        "/api/schedule/integration/currentDayInfo",
        "/api/schedule/integration/weekList",
        "/api/schedule/integration/getGroupSheduleTable",
      ),
      paths,
    )

    // Subsequent universityCalendar uses the cached in-memory calendar on the same day.
    val calendar = bundle.facade.universityCalendar()
    assertEquals(201, calendar.currentWeekId)
    assertEquals(3, paths.size)

    assertTrue(bundle.facade.isPersonalScheduleFresh(listOf(loaded)))
    assertFalse(bundle.facade.shouldRefreshPersonalSchedule(listOf(loaded)))
    clock.advanceBy(2.hours)
    assertFalse(bundle.facade.isPersonalScheduleFresh(listOf(loaded)))
    assertTrue(bundle.facade.shouldRefreshPersonalSchedule(listOf(loaded)))
  }

  @Test
  fun universityCalendarExpiresAtKemerovoMidnight() = runBlocking {
    val clock = FakeNetworkClock(Instant.parse("2026-12-05T16:59:59.999Z").toEpochMilli())
    val paths = CopyOnWriteArrayList<String>()
    val api = testApi { request ->
      paths += request.url.encodedPath
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)
        "/api/schedule/integration/weekList" -> request.reply(200, WEEK_LIST)
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val calendar = createBundle(api, clock = clock).calendarRepository
    val before = calendar.universityCalendar()
    assertEquals(before, calendar.universityCalendar())
    clock.advanceBy(1.milliseconds)
    assertEquals(before.day + 1, calendar.universityCalendar().day)
    val reads = listOf(
      "/api/schedule/integration/currentDayInfo",
      "/api/schedule/integration/weekList",
    )
    assertEquals(reads + reads, paths)
  }

  @Test
  fun semesterChangeDuringDayReadPreventsLateCalendarPublication() = runBlocking {
    withTimeout(5_000L) {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val api = testApi { request ->
        when (request.url.encodedPath) {
          "/api/schedule/integration/currentDayInfo" -> {
            started.complete(Unit)
            release.await()
            request.reply(200, CURRENT_DAY_INFO)
          }

          "/api/schedule/integration/weekList" -> request.reply(200, WEEK_LIST)

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api)
      val pending = async { bundle.calendarRepository.universityCalendar() }
      started.await()
      bundle.calendarRepository.invalidateSemesterCalendar()
      release.complete(Unit)
      pending.await()
      assertNull(bundle.cacheStore.semesterCalendar)
      assertEquals(201, bundle.calendarRepository.universityCalendar().currentWeekId)
      assertEquals(201, bundle.cacheStore.semesterCalendar?.currentWeekId)
    }
  }

  @Test
  fun tokenRefreshDuringAuthorizedScheduleLoadPreservesSessionAndSucceeds() = runBlocking {
    val paths = CopyOnWriteArrayList<String>()
    val api = testApi { request ->
      paths += request.url.encodedPath
      when (request.url.encodedPath) {
        "/api/refresh-token" -> request.reply(200, REFRESHED_TOKENS)
        "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)
        "/api/schedule/integration/prepSheduleTable" -> request.reply(200, TEACHER_RESPONSE)
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)
    bundle.authRepository.session = Session(
      login = "student-refresh",
      access = EXPIRED_JWT,
      refresh = "valid-refresh",
      teacherName = null,
      password = "saved-password",
      accountType = AccountType.STUDENT,
    )
    val beforeIdentity = checkNotNull(bundle.authRepository.account.value)
    val teacher = Choice(77, "Иванов И. И.", ScheduleKind.TEACHER)

    val loaded = bundle.externalScheduleRepository.loadRequestedSchedule(
      teacher,
      knownPersonal = false,
    )

    assertEquals(teacher, loaded.choice)
    assertEquals(1, loaded.days.size)
    assertEquals("refreshed-access", bundle.authRepository.session?.access)
    assertEquals(
      beforeIdentity.sessionGeneration,
      bundle.authRepository.account.value?.sessionGeneration,
    )
    assertTrue("/api/refresh-token" in paths)
  }

  @Test
  fun logoutDuringInFlightLoadCancelsRequestAndClearsCalendarCache() = runBlocking {
    withTimeout(5_000L) {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val calendarHits = AtomicInteger()
      val api = testApi { request ->
        when (request.url.encodedPath) {
          "/api/schedule/integration/currentDayInfo" -> {
            calendarHits.incrementAndGet()
            request.reply(200, CURRENT_DAY_INFO)
          }

          "/api/schedule/integration/weekList" -> request.reply(200, WEEK_LIST)

          "/api/schedule/integration/prepSheduleTable" -> {
            started.complete(Unit)
            release.await()
            request.reply(200, TEACHER_RESPONSE)
          }

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api)
      val calendar = bundle.calendarRepository.universityCalendar()
      assertEquals(201, calendar.currentWeekId)
      assertEquals(1, calendarHits.get())

      val teacher = Choice(12, "Петров П. П.", ScheduleKind.TEACHER)
      val inFlight = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { bundle.tableLoader.load(teacher, calendar = calendar) }
      }
      started.await()

      bundle.authRepository.logout()
      release.complete(Unit)

      assertTrue(inFlight.await().exceptionOrNull() is CancellationException)

      // Re-login after logout must re-fetch calendar instead of reusing previous session cache.
      bundle.authRepository.session = testSession("student-1", "access-after-logout")
      bundle.calendarRepository.universityCalendar()
      assertEquals(2, calendarHits.get())
    }
  }

  @Test
  fun accountSwitchAndSameLoginReloginIsolateStateAndRejectStaleSave() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)
        "/api/schedule/integration/prepSheduleTable" -> request.reply(200, TEACHER_RESPONSE)
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)
    val teacher = Choice(55, "Сидоров С. С.", ScheduleKind.TEACHER)
    val loaded = bundle.externalScheduleRepository.loadRequestedSchedule(
      teacher,
      knownPersonal = false,
    )
    val firstIdentity = checkNotNull(bundle.authorizedClient.currentAccount())

    // Switch to another user and verify stale stillCurrent guard blocks saving.
    bundle.authRepository.session = testSession("student-2", "access-b")
    val secondIdentity = checkNotNull(bundle.authorizedClient.currentAccount())
    assertNotEquals(firstIdentity.sessionGeneration, secondIdentity.sessionGeneration)

    val blockedByAccount = bundle.cacheStore.saveSchedules(
      fresh = listOf(loaded),
      stillCurrent = { bundle.authorizedClient.isSameAccount(firstIdentity) },
    )
    assertTrue(blockedByAccount.isEmpty())

    // Immediate re-login under the SAME login advances sessionGeneration and still blocks old write.
    bundle.authRepository.session = testSession("student-2", "access-b-relogin")
    val reloginIdentity = checkNotNull(bundle.authorizedClient.currentAccount())
    assertNotEquals(secondIdentity.sessionGeneration, reloginIdentity.sessionGeneration)

    val blockedByRelogin = bundle.cacheStore.saveSchedules(
      fresh = listOf(loaded),
      stillCurrent = { bundle.authorizedClient.isSameAccount(secondIdentity) },
    )
    assertTrue(blockedByRelogin.isEmpty())

    // Cache clear guard (canWrite = false) blocks stale writes even for the active session.
    val blockedByCacheClear = bundle.cacheStore.saveSchedules(
      fresh = listOf(loaded),
      stillCurrent = { bundle.authorizedClient.isSameAccount(reloginIdentity) },
      canWrite = { false },
    )
    assertTrue(blockedByCacheClear.isEmpty())

    // Active session with valid guards saves/returns the updated table.
    val accepted = bundle.cacheStore.saveSchedules(
      fresh = listOf(loaded),
      stillCurrent = { bundle.authorizedClient.isSameAccount(reloginIdentity) },
      canWrite = { true },
    )
    assertEquals(1, accepted.size)
    val cache = bundle.cacheStore
    assertTrue(cache.localCache.value.schedules.isEmpty())
    withTimeout(5_000L) {
      val queued = cache.withStorageLock {
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
          cache.persistSchedules(accepted)
        }
        assertFalse(pending.isCompleted)
        cache.clearMemoryCache()
        pending
      }
      assertTrue(queued.await().isEmpty())
      assertTrue(cache.localCache.value.schedules.isEmpty())
      assertEquals(accepted, cache.persistSchedules(accepted))
      assertEquals(accepted, cache.localCache.value.schedules)
    }
  }

  @Test
  fun personalGroupOpenedFromSearchRetainsOwnershipAndLocalIdsStayOffTheWire() = runBlocking {
    val paths = CopyOnWriteArrayList<String>()
    val api = testApi { request ->
      paths += request.url.encodedPath
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)
        "/api/schedule/integration/weekList" -> request.reply(200, WEEK_LIST)
        "/api/schedule/integration/getGroupSheduleTable" -> request.reply(200, GROUP_RESPONSE)
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)
    val temporary = Choice(-42, "ПИ-251", ScheduleKind.GROUP)
    val rejected = runCatching {
      bundle.externalScheduleRepository.loadRequestedSchedule(temporary, knownPersonal = true)
    }
    assertTrue(rejected.exceptionOrNull() is UnconfirmedSchedule)
    assertTrue(paths.isEmpty())

    val group = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    val store = bundle.cacheStore
    assertTrue(store.rememberPersonalKeys(store.capture(), listOf(group)))
    val opened = bundle.externalScheduleRepository.loadRequestedSchedule(
      group,
      knownPersonal = false,
    )
    assertTrue(opened.snapshot.personal)
    assertEquals(201, opened.snapshot.sourceWeekId)
    assertEquals(
      listOf(
        "/api/schedule/integration/currentDayInfo",
        "/api/schedule/integration/weekList",
        "/api/schedule/integration/getGroupSheduleTable",
      ),
      paths,
    )
  }

  @Test
  fun temporaryBrowserKeyIsOnlyUsedForThePersonalRouteWithoutParameters() = runBlocking {
    val paths = CopyOnWriteArrayList<String>()
    val api = testApi(browser = true) { request ->
      paths += request.url.encodedPath
      assertTrue(request.url.encodedQuery.isEmpty())
      when (request.url.encodedPath) {
        "/api/schedule/integration/shedule" -> request.reply(200, BROWSER_GROUP_RESPONSE)
        "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api, browser = true)
    val temporary = Choice(-42, "ПИ-251", ScheduleKind.GROUP)
    val rejected = runCatching {
      bundle.externalScheduleRepository.loadRequestedSchedule(temporary, knownPersonal = false)
    }
    assertTrue(rejected.exceptionOrNull() is UnconfirmedSchedule)
    assertTrue(paths.isEmpty())
    val own = bundle.externalScheduleRepository.loadRequestedSchedule(
      temporary,
      knownPersonal = true,
    )
    assertTrue(own.snapshot.personal)
    assertEquals(temporary, own.choice)
    val reads = listOf(
      "/api/schedule/integration/shedule",
      "/api/schedule/integration/currentDayInfo",
    )
    assertEquals(reads, paths)

    val discovered = bundle.ownScheduleRepository.refreshSchedules(null).single()
    assertTrue(discovered.choice.id < 0)
    assertTrue(discovered.snapshot.personal)
    val reopened = bundle.externalScheduleRepository.loadRequestedSchedule(
      discovered.choice,
      knownPersonal = false,
    )
    assertEquals(discovered.choice, reopened.choice)
    assertTrue(reopened.snapshot.personal)
    assertEquals(reads + reads + reads, paths)
  }

  @Test
  fun browserModeDisablesPerWeekDownloadAndLoadsSingleWeekGroupSchedule() = runBlocking {
    val paths = CopyOnWriteArrayList<String>()
    val api = testApi(browser = true) { request ->
      paths += request.url.encodedPath
      when (request.url.encodedPath) {
        "/api/schedule/integration/groupSchedule" -> request.reply(200, BROWSER_GROUP_RESPONSE)
        "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api, browser = true)
    val group = Choice(42, "ПИ-251", ScheduleKind.GROUP)

    assertFalse(bundle.externalScheduleRepository.supportsPerWeekDownload)
    assertFalse(bundle.facade.supportsPerWeekDownload)

    val missing = bundle.facade.loadMissingSemester(group, cached = null)
    assertTrue(missing.tables.isEmpty())
    assertFalse(missing.complete)
    assertTrue(paths.isEmpty())

    val loaded = bundle.externalScheduleRepository.loadRequestedSchedule(
      group,
      knownPersonal = false,
    )
    assertEquals("ПИ-251", loaded.choice.name)
    assertEquals(1, loaded.days.size)
    assertEquals(
      listOf(
        "/api/schedule/integration/groupSchedule",
        "/api/schedule/integration/currentDayInfo",
      ),
      paths,
    )
  }

  @Test
  fun offlineReadsAndRoomScheduleStubPreserveExistingContracts() = runBlocking {
    val capturedQueries = CopyOnWriteArrayList<String>()
    val api = testApi { request ->
      capturedQueries += "${request.url.encodedPath}?${request.url.encodedQuery}"
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)
        "/api/schedule/integration/auditorSchedule" -> request.reply(200, ROOM_RESPONSE)
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)
    val room = Choice(305, "305 ауд.", ScheduleKind.ROOM)

    val loadedRoom = bundle.externalScheduleRepository.loadRequestedSchedule(
      room,
      knownPersonal = false,
    )
    assertEquals(room, loadedRoom.choice)
    assertEquals(2, loadedRoom.days.size)
    assertTrue("/api/schedule/integration/auditorSchedule?auditoryId=305" in capturedQueries)

    // Offline local reads preserve existing cached tables when local storage has no newer copy.
    val merged = bundle.cacheStore.mergeLocalSchedules(
      existing = listOf(loadedRoom),
      choices = { listOf(room) },
    )
    assertEquals(listOf(loadedRoom), merged)
    assertNull(bundle.cacheStore.readOpenedSchedule(room, listOf(loadedRoom)))
    val calendar = bundle.calendarRepository.readLocalAcademicCalendar()
    assertNull(calendar.period)
    assertTrue(calendar.observedWeeks.isEmpty())
  }

  @Test
  fun preservesSharedNetworkCoordinatorConcurrencyLimits() = runBlocking {
    withTimeout(5_000L) {
      val active = AtomicInteger()
      val peak = AtomicInteger()
      val twoEntered = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val coordinator = NetworkCoordinator(
        policy = NetworkPolicy(maxConcurrentRequests = 2, maxBackgroundRequests = 1),
      )
      val api = testApi(coordinator = coordinator) { request ->
        when (request.url.encodedPath) {
          "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)

          "/api/schedule/integration/prepSheduleTable" -> {
            val running = active.incrementAndGet()
            peak.accumulateAndGet(running, Math::max)
            if (running == 2) {
              twoEntered.complete(Unit)
            }
            try {
              release.await()
            } finally {
              active.decrementAndGet()
            }
            request.reply(200, TEACHER_RESPONSE)
          }

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api)

      // Launch 3 distinct teacher loads concurrently under a coordinator capped at 2 calls.
      val fixedCalendar = ScheduleCalendarData(
        day = 20_800,
        week = 1,
        parity = Week.ODD,
        weekIds = mapOf(1 to 201),
        firstWeekId = 201,
      )
      val first = async(start = CoroutineStart.UNDISPATCHED) {
        withContext(NetworkWork(NetworkPriority.INTERACTIVE, NetworkOperation.TEACHER_SCHEDULE)) {
          bundle.tableLoader.load(
            choice = Choice(11, "Преподаватель 11", ScheduleKind.TEACHER),
            calendar = fixedCalendar,
          )
        }
      }
      val second = async(start = CoroutineStart.UNDISPATCHED) {
        withContext(NetworkWork(NetworkPriority.INTERACTIVE, NetworkOperation.TEACHER_SCHEDULE)) {
          bundle.tableLoader.load(
            choice = Choice(12, "Преподаватель 12", ScheduleKind.TEACHER),
            calendar = fixedCalendar,
          )
        }
      }
      val third = async(start = CoroutineStart.UNDISPATCHED) {
        withContext(NetworkWork(NetworkPriority.PREFETCH, NetworkOperation.TEACHER_SCHEDULE)) {
          bundle.tableLoader.load(
            choice = Choice(13, "Преподаватель 13", ScheduleKind.TEACHER),
            calendar = fixedCalendar,
          )
        }
      }

      twoEntered.await()
      assertEquals(2, active.get())
      release.complete(Unit)

      val results: List<TimeTable> = listOf(first.await(), second.await(), third.await())
      assertEquals(3, results.size)
      assertEquals(2, peak.get())
    }
  }

  private data class TestBundle(
    val authRepository: AuthRepository,
    val authorizedClient: SessionAuthorizedClient,
    val requestGate: ScheduleRequestGate,
    val ownScheduleRepository: OwnScheduleRepository,
    val externalScheduleRepository: ExternalScheduleRepository,
    val cacheStore: ScheduleCacheStore,
    val calendarRepository: AcademicCalendarRepository,
    val tableLoader: ScheduleTableLoader,
    val facade: LegacyScheduleRepository,
  )

  @Test
  fun semesterSkipsMissingPreferredWeekAndReportsOnlyFirstSuccess() = runBlocking {
    val requests = mutableListOf<Int>()
    val bundle = semesterBundle(requests) { week -> if (week == 203) 404 else 200 }
    val first = mutableListOf<Int?>()
    val group = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    val today = kemerovoDay(FIXED_NOW_MILLIS)
    val result = bundle.facade.loadMissingSemester(group, null, today + 7) { table ->
      first += table.snapshot.sourceWeekId
    }
    assertEquals(listOf(203, 202, 201, 204), requests)
    assertEquals(listOf(202), first)
    assertEquals(listOf(202, 201, 204), result.tables.map { it.snapshot.sourceWeekId })
    assertFalse(result.complete)
  }

  @Test
  fun semesterCancellationBetweenWeeksStopsBeforeNextRequest() = runBlocking {
    val requests = mutableListOf<Int>()
    val bundle = semesterBundle(requests)
    val group = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    val pending = async {
      bundle.facade.loadMissingSemester(group, null) {
        currentCoroutineContext().cancel()
      }
    }
    assertTrue(runCatching { pending.await() }.exceptionOrNull() is CancellationException)
    assertEquals(listOf(202), requests)
    assertTrue(bundle.cacheStore.localCache.value.schedules.isEmpty())
  }

  @Test
  fun semesterFailurePreservesProgressAndPropagatesTheError() = runBlocking {
    val requests = mutableListOf<Int>()
    val bundle = semesterBundle(requests) { week ->
      if (week == 201) 400 else 200
    }
    val group = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    val failure = runCatching {
      bundle.externalScheduleRepository.loadOpenedSemester(
        choice = group,
        cached = null,
        preferredDay = kemerovoDay(FIXED_NOW_MILLIS),
        stillCurrent = { true },
      )
    }.exceptionOrNull()
    assertEquals(400, (failure as EiosError).http?.status)
    assertEquals(listOf(202, 201), requests)
    val saved = bundle.cacheStore.localCache.value.schedules.single()
    assertEquals(202, saved.snapshot.sourceWeekId)
    assertEquals(group, saved.choice)
  }

  @Test
  fun semesterClearDuringSecondResponseRevokesProgressAndLaterRequests() = runBlocking {
    withTimeout(5_000L) {
      val requests = mutableListOf<Int>()
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val bundle = semesterBundle(requests) { week ->
        if (week == 201) {
          started.complete(Unit)
          release.await()
        }
        200
      }
      val group = Choice(42, "ПИ-251", ScheduleKind.GROUP)
      val pending = async {
        bundle.externalScheduleRepository.loadOpenedSemester(
          choice = group,
          cached = null,
          preferredDay = kemerovoDay(FIXED_NOW_MILLIS),
          stillCurrent = { true },
        )
      }
      started.await()
      bundle.cacheStore.clearMemoryCache()
      release.complete(Unit)
      val result = pending.await()
      assertFalse(result.complete)
      assertTrue(result.tables.isEmpty())
      assertEquals(listOf(202, 201), requests)
      assertTrue(bundle.cacheStore.localCache.value.schedules.isEmpty())
    }
  }

  @Test
  fun semesterReloginAfterFirstWeekDiscardsPriorGeneration() = runBlocking {
    val requests = mutableListOf<Int>()
    val bundle = semesterBundle(requests)
    val group = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    val result = bundle.facade.loadMissingSemester(group, null) {
      bundle.authRepository.session = testSession("student-1", "access-2")
    }
    assertEquals(listOf(202), requests)
    assertFalse(result.complete)
    assertTrue(result.tables.isEmpty())
  }

  @Test
  fun semesterTeacherLoadsOnceAndOnlyReusesMatchingChoice() = runBlocking {
    val requests = mutableListOf<Int>()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)

        "/api/schedule/integration/weekList" -> request.reply(200, WEEK_LIST)

        "/api/schedule/integration/prepSheduleTable" -> {
          requests += checkNotNull(request.url.parameters["prepId"]).toInt()
          assertNull(request.url.parameters["semesterWeekId"])
          request.reply(200, TEACHER_RESPONSE)
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val facade = createBundle(api).facade
    val teacher = Choice(11, "Преподаватель 11", ScheduleKind.TEACHER)
    val first = facade.loadMissingSemester(teacher, null)
    assertTrue(first.complete)
    val cached = first.tables.single()
    val repeated = facade.loadMissingSemester(teacher, cached)
    assertTrue(repeated.complete)
    assertTrue(repeated.tables.isEmpty())
    val other = Choice(12, "Преподаватель 12", ScheduleKind.TEACHER)
    assertEquals(other, facade.loadMissingSemester(other, cached).tables.single().choice)
    assertEquals(listOf(11, 12), requests)
  }

  @Test
  fun clearAfterPersonalTablePreventsSemesterFromAdoptingNewEpoch() = runBlocking {
    val requests = mutableListOf<Int>()
    val bundle = semesterBundle(requests)
    val store = bundle.cacheStore
    var completedSemesters = 0
    val result = bundle.facade.synchronizeSchedules(
      cached = emptyList(),
      stillCurrent = { true },
      persist = { fresh, current -> store.persistSchedules(fresh, current) },
      onTable = { store.clearMemoryCache() },
      onSemester = { completedSemesters++ },
    )
    assertFalse(result.completed)
    assertEquals(0, completedSemesters)
    assertEquals(listOf(202), requests)
    assertTrue(store.localCache.value.schedules.isEmpty())
  }

  @Test
  fun ownRefreshDeduplicatesSelectionAndKeepsAnotherGroupExternal() = runBlocking {
    val requests = mutableListOf<Int>()
    val bundle = semesterBundle(requests)
    val own = Choice(42, "ПИ-251", ScheduleKind.GROUP)
    val other = Choice(43, "ПИ-252", ScheduleKind.GROUP)
    val first = bundle.ownScheduleRepository.refreshSchedules(own)
    assertEquals(own.key, first.single().choice.key)
    assertTrue(first.single().snapshot.personal)
    val next = bundle.ownScheduleRepository.refreshSchedules(other)
    assertEquals(listOf(own.key, other.key), next.map { table -> table.choice.key })
    assertTrue(next.first().snapshot.personal)
    assertFalse(next.last().snapshot.personal)
    assertEquals(listOf(202, 202, 202), requests)
  }

  @Test
  fun clearDuringSelectedRefreshRevokesPersistenceBeforeResponseArrives() = runBlocking {
    val requests = mutableListOf<Int>()
    val started = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val bundle = semesterBundle(requests) {
      started.complete(Unit)
      release.await()
      200
    }
    val pending = async {
      bundle.externalScheduleRepository.refreshSelectedSchedule(
        choice = Choice(42, "ПИ-251", ScheduleKind.GROUP),
        knownPersonal = false,
        selectedDay = kemerovoDay(FIXED_NOW_MILLIS),
        stillCurrent = { true },
        canWrite = { true },
      )
    }
    withTimeout(5_000) { started.await() }
    bundle.cacheStore.clearMemoryCache()
    release.complete(Unit)
    assertNull(pending.await())
    assertEquals(listOf(202), requests)
    assertTrue(bundle.cacheStore.localCache.value.schedules.isEmpty())
  }

  private fun semesterBundle(
    requests: MutableList<Int>,
    status: suspend (Int) -> Int = { 200 },
  ): TestBundle {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> request.reply(
          200,
          """{"currentGroupList":[{"groupId":42,"groupName":"ПИ-251"}]}""",
        )

        "/api/schedule/integration/currentDayInfo" ->
          request.reply(200, """{"currentDay":{"weekNum":2,"weekType":"чётная"}}""")

        "/api/schedule/integration/weekList" -> request.reply(
          200,
          """{"result":[{"Id":204,"Num":4},{"Id":201,"Num":1},""" +
            """{"Id":203,"Num":3},{"Id":202,"Num":2}]}""",
        )

        "/api/schedule/integration/getGroupSheduleTable" -> {
          val week = checkNotNull(request.url.parameters["semesterWeekId"]).toInt()
          requests += week
          val code = status(week)
          request.reply(code, if (code == 200) GROUP_RESPONSE else "{}")
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    return createBundle(api)
  }

  private fun createBundle(
    api: EiosApi,
    browser: Boolean = false,
    clock: FakeNetworkClock = FakeNetworkClock(FIXED_NOW_MILLIS),
    policy: NetworkPolicy = NetworkPolicy(
      scheduleSyncInterval = 1.hours,
      relatedScheduleSyncInterval = 24.hours,
    ),
  ): TestBundle {
    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(manager)
    val authorizedClient = SessionAuthorizedClient(manager)
    val requestGate = ScheduleRequestGate(
      authorizedClient = authorizedClient,
      clock = clock,
      browser = browser,
    )
    val directoryRepository = DirectoryRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      authorization = authRepository.authorization,
      directoryPause = api::paused,
      policy = policy,
      clock = clock,
      browser = browser,
    )
    val cacheStore = ScheduleCacheStore(authorizedClient)
    val calendarRepository = AcademicCalendarRepository(
      authorizedClient,
      requestGate,
      cacheStore,
      clock,
    )
    val studyRepository = StudyRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      onSemesterChanged = calendarRepository::invalidateSemesterCalendar,
    )
    val profileRepository = ProfileRepository(
      authorizedClient = authorizedClient,
      studyRepository = studyRepository,
      authorization = authRepository.authorization,
      policy = policy,
      clock = clock,
      browser = browser,
    )
    val tableLoader = ScheduleTableLoader(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      calendarRepository = calendarRepository,
      studyRepository = studyRepository,
      isPersonal = cacheStore::isPersonal,
      clock = clock,
    )
    val semesterSynchronizer = SemesterSynchronizer(
      requestGate = requestGate,
      cacheStore = cacheStore,
      calendarRepository = calendarRepository,
      tableLoader = tableLoader,
      clock = clock,
    )
    val ownScheduleRepository = OwnScheduleRepository(
      authorizedClient = authorizedClient,
      studyRepository = studyRepository,
      directoryRepository = directoryRepository,
      requestGate = requestGate,
      cacheStore = cacheStore,
      tableLoader = tableLoader,
      semesterSynchronizer = semesterSynchronizer,
      policy = policy,
      clock = clock,
    )
    val externalScheduleRepository = ExternalScheduleRepository(
      requestGate = requestGate,
      cacheStore = cacheStore,
      tableLoader = tableLoader,
      semesterSynchronizer = semesterSynchronizer,
      policy = policy,
      clock = clock,
    )
    val settingsRepository = SettingsRepository(
      cacheStore = cacheStore,
      authorizedClient = authorizedClient,
      clearMemoryCaches = {
        directoryRepository.clearMemoryCache()
        studyRepository.clearMemoryCache()
        profileRepository.clearMemoryCache()
        cacheStore.clearMemoryCache()
        requestGate.resetScope()
      },
    )
    val localSessionRestorer = LocalSessionRestorer(
      calendarRepository = calendarRepository,
      authRepository = authRepository,
      authorizedClient = authorizedClient,
      studyRepository = studyRepository,
      profileRepository = profileRepository,
      cacheStore = cacheStore,
      settingsRepository = settingsRepository,
    )
    val facade = LegacyScheduleRepository(
      api = api,
      authRepository = authRepository,
      ownScheduleRepository = ownScheduleRepository,
      externalScheduleRepository = externalScheduleRepository,
      cacheStore = cacheStore,
      calendarRepository = calendarRepository,
      tableLoader = tableLoader,
      semesterSynchronizer = semesterSynchronizer,
      studyRepository = studyRepository,
      profileRepository = profileRepository,
      directoryRepository = directoryRepository,
      settingsRepository = settingsRepository,
      localSessionRestorer = localSessionRestorer,
    )
    authRepository.addSessionChangeListener(requestGate::onSessionChanged)
    authRepository.addSessionChangeListener(directoryRepository::onSessionChanged)
    authRepository.addSessionChangeListener(studyRepository::onSessionChanged)
    authRepository.addSessionChangeListener(profileRepository::onSessionChanged)
    authRepository.addSessionChangeListener(cacheStore::onSessionChanged)
    authRepository.session = testSession("student-1", "access-1", browser = browser)
    return TestBundle(
      authRepository,
      authorizedClient,
      requestGate,
      ownScheduleRepository,
      externalScheduleRepository,
      cacheStore,
      calendarRepository,
      tableLoader,
      facade,
    )
  }

  private fun testSession(login: String, access: String, browser: Boolean = false): Session =
    Session(
      login = login,
      access = access,
      refresh = "refresh-$access",
      teacherName = null,
      password = "secret-$login",
      accountType = AccountType.STUDENT,
      cookies = if (browser) {
        listOf(
          "accessToken=$access; Path=/; Secure; HttpOnly",
          "refreshToken=refresh-$access; Path=/; Secure; HttpOnly",
        )
      } else {
        emptyList()
      },
    )

  private companion object {
    const val FIXED_NOW_MILLIS = 1_796_363_400_000L
    const val EXPIRED_JWT = "e30.eyJleHAiOjF9.signature"
    const val REFRESHED_TOKENS =
      """{"accessToken":"refreshed-access","refreshToken":"refreshed-refresh"}"""
    const val CURRENT_DAY_INFO =
      """{"success":true,"currentDay":{"weekNum":1,"weekType":"нечетная"}}"""
    const val WEEK_LIST = """{"success":true,"result":[{"Id":201,"Num":1}]}"""
    const val GROUP_RESPONSE =
      """{"success":true,"result":{""" +
        """"WeekList":[{"DayNum":1,"DayName":"Понедельник"}],""" +
        """"CoupleList":[{"Num":1,"Description":"08:30–10:00"}],""" +
        """"Table":{"weekDay1":{"coupleAll1":[{"DiscName":"Математика","AuditoryName":"105"}],""" +
        """"coupleOdd1":[],"coupleEven1":[]}}}}"""
    const val TEACHER_RESPONSE =
      """{"success":true,"result":{"prepScheduleTable":[{""" +
        """"weekDay":{"DayNum":1,"DayName":"Понедельник"},""" +
        """"ceilList":[{"couple":{"Num":1,"Description":"08:30–10:00"},""" +
        """"ceil":{"uneven":[{"discName":"Информатика","groupName":"ПИ-251",""" +
        """"startWeekNum":1,"endWeekNum":16}],"even":[]}}]}]}}"""
    const val BROWSER_GROUP_RESPONSE =
      """{"success":true,"groupName":"ПИ-251","weekTypeList":[],""" +
        """"weekDayList":[{"DayNum":1,"DayName":"Понедельник"}],""" +
        """"coupleList":[{"Num":1,"Description":"08:30–10:00"}],""" +
        """"table":[[{"coupleAll":[{"DiscName":"Алгебра","PrepName":"Иванов",""" +
        """"AuditoryName":"201","lessonType":"Лекция","minWeekNum":1,"maxWeekNum":16}],""" +
        """"coupleEven":[],"coupleOdd":[]}]]}"""
    const val ROOM_RESPONSE =
      """{"success":true,""" +
        """"weekDayList":[{"DayNum":2,"DayName":"Вторник"},""" +
        """{"DayNum":1,"DayName":"Понедельник"}],""" +
        """"coupleList":[{"Num":2,"Description":"10:10–11:40"},""" +
        """{"Num":1,"Description":"08:30–10:00"}],""" +
        """"table":[[{"coupleAll":[{"discName":"Математика"}],"coupleEven":[]},{}],""" +
        """[{"coupleAll":null},{"coupleOdd":[{"discName":"Физика","groupName":"ПИ-251",""" +
        """"startWeekNum":1,"endWeekNum":16}]}]]}"""
  }
}
