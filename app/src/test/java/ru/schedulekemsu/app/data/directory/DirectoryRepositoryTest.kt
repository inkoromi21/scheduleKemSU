package ru.schedulekemsu.app.data.directory

import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.DeadlineDispatcher
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosAuthFailure
import ru.schedulekemsu.app.EiosConnectionSecurityFailure
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.EiosTransientFailure
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkFailure
import ru.schedulekemsu.app.NetworkFailureKind
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.load.ScheduleTableLoader
import ru.schedulekemsu.app.data.schedule.own.OwnScheduleRepository
import ru.schedulekemsu.app.data.schedule.sync.SemesterSynchronizer
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.EiosAuthProblem
import ru.schedulekemsu.app.reply

internal class DirectoryRepositoryTest : EiosApiTestSupport() {
  @Test
  fun loadsAndReadsDirectoriesIncludingRoomsAndBrowserTeacherRoute() = runBlocking {
    val mobilePaths = CopyOnWriteArrayList<String>()
    val mobileApi = testApi { request ->
      mobilePaths += request.url.encodedPath
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> request.reply(
          200,
          """{"teacherList":[""" +
            """{"prepId":10,"fio":"Петров П. П."},{"prepId":5,"fio":"Абрамов А. А."}]}""",
        )

        "/api/schedule/integration/scheduleAuditorList" -> request.reply(
          200,
          """{"auditorList":[""" +
            """{"auditoryId":2,"auditoryName":"210","auditoryBuild":"Корпус 2"},""" +
            """{"auditoryId":1,"auditoryName":"105","auditoryBuild":""}]}""",
        )

        else -> error("Unexpected mobile path: ${request.url.encodedPath}")
      }
    }
    val mobile = createBundle(mobileApi)

    assertTrue(mobile.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS))
    val teachers = mobile.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER)
    assertEquals(listOf("Абрамов А. А.", "Петров П. П."), teachers.map { it.choice.name })
    assertEquals(teachers, mobile.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER))
    assertEquals(listOf("/api/schedule/integration/teacherList"), mobilePaths)

    val rooms = mobile.directoryRepository.catalog(Catalog.ROOMS)
    assertEquals(listOf("105", "210 · Корпус 2"), rooms.map { it.name })

    val ownRejected = runCatching { mobile.directoryRepository.catalog(Catalog.OWN) }
    assertTrue(ownRejected.exceptionOrNull() is IllegalArgumentException)

    val browserPaths = CopyOnWriteArrayList<String>()
    val browserApi = testApi(browser = true) { request ->
      browserPaths += request.url.encodedPath
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList2" -> request.reply(
          200,
          """{"teacherList":[{"prepId":7,"fio":"Иванова И. И."}]}""",
        )

        else -> error("Unexpected browser path: ${request.url.encodedPath}")
      }
    }
    val browserBundle = createBundle(browserApi, browser = true)
    assertTrue(browserBundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS))
    assertEquals(
      listOf("Иванова И. И."),
      browserBundle.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER)
        .map { it.choice.name },
    )
    assertEquals(listOf("/api/schedule/integration/teacherList2"), browserPaths)
  }

  @Test
  fun respects24HourTtlAndForceRefreshPolicy() = runBlocking {
    val clock = FakeNetworkClock(1_000_000L)
    val coordinator = NetworkCoordinator(clock = clock, jitter = { 0 })
    val teacherCalls = AtomicInteger()
    val api = testApi(coordinator = coordinator) { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> {
          val call = teacherCalls.incrementAndGet()
          request.reply(
            200,
            """{"teacherList":[{"prepId":$call,"fio":"Преподаватель $call"}]}""",
          )
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api, clock = clock)

    assertTrue(bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS))
    assertEquals(1, teacherCalls.get())

    clock.advanceBy(23.hours)
    assertFalse(bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS))
    assertEquals(1, teacherCalls.get())

    assertTrue(bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS, force = true))
    assertEquals(2, teacherCalls.get())

    clock.advanceBy(24.hours)
    assertTrue(bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS))
    assertEquals(3, teacherCalls.get())
  }

  @Test
  fun timeoutInOneFacultyPreservesPartialGroupsAndRetriesOnlyMissingFaculty() = runBlocking {
    val groupCalls = CopyOnWriteArrayList<Int>()
    val failSecondFaculty = AtomicBoolean(true)
    val firstGroupsNotifications = AtomicInteger()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/facultyList" -> request.reply(
          200,
          """{"result":[{"Id":1,"Faculty":"ИЦ"},""" +
            """{"Id":2,"Faculty":"ИФ"},{"Id":3,"Faculty":"ИБ"}]}""",
        )

        "/api/schedule/integration/groupList" -> {
          val facultyId = request.url.parameters["facultyId"]!!.toInt()
          groupCalls += facultyId
          if (facultyId == 2 && failSecondFaculty.get()) {
            throw SocketTimeoutException("Faculty 2 timed out")
          }
          request.reply(
            200,
            """{"result":[{"Id":${facultyId * 10},"GroupName":"ГР-$facultyId"}]}""",
          )
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)

    val failure = runCatching {
      bundle.directoryRepository.loadScheduleDirectory(
        catalog = Catalog.GROUPS,
        onFirstGroups = { firstGroupsNotifications.incrementAndGet() },
      )
    }.exceptionOrNull()
    assertTrue(failure is EiosError)
    assertEquals(1, firstGroupsNotifications.get())

    val partial = bundle.directoryRepository.partialGroups()
    assertEquals(setOf(10, 30), partial.map { it.choice.id }.toSet())
    val reread = bundle.directoryRepository.partialGroups()
    assertEquals(setOf(10, 30), reread.map { it.choice.id }.toSet())
    assertEquals(2, reread.size)
    assertEquals(
      setOf(10, 30),
      bundle.directoryRepository.scheduleDirectory(ScheduleKind.GROUP)
        .map { it.choice.id }
        .toSet(),
    )

    // Retry should only re-fetch faculty 2 and complete the full snapshot.
    val callsBeforeRetry = groupCalls.count { it == 2 }
    failSecondFaculty.set(false)
    assertTrue(bundle.directoryRepository.loadScheduleDirectory(Catalog.GROUPS))
    assertEquals(1, groupCalls.count { it == 1 })
    assertEquals(callsBeforeRetry + 1, groupCalls.count { it == 2 })
    assertEquals(1, groupCalls.count { it == 3 })
    assertTrue(bundle.directoryRepository.partialGroups().isEmpty())
    assertEquals(
      listOf("ГР-1", "ГР-2", "ГР-3"),
      bundle.directoryRepository.scheduleDirectory(ScheduleKind.GROUP).map { it.choice.name },
    )
    assertFalse(bundle.directoryRepository.loadScheduleDirectory(Catalog.GROUPS))
  }

  @Test
  fun isolatesLocalFacultyErrorsWhileAbortingImmediatelyOnSecurityFailure() = runBlocking {
    val localCalls = CopyOnWriteArrayList<Int>()
    val localErrorApi = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/facultyList" -> request.reply(
          200,
          """{"result":[{"Id":1,"Faculty":"И-1"},""" +
            """{"Id":2,"Faculty":"И-2"},{"Id":3,"Faculty":"И-3"}]}""",
        )

        "/api/schedule/integration/groupList" -> {
          val facultyId = request.url.parameters["facultyId"]!!.toInt()
          localCalls += facultyId
          when (facultyId) {
            1 -> request.reply(404, """{"error":"missing"}""")
            2 -> request.reply(200, "{not-json")
            else -> request.reply(200, """{"result":[{"Id":30,"GroupName":"ГР-3"}]}""")
          }
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val localBundle = createBundle(localErrorApi)
    val localFailure = runCatching {
      localBundle.directoryRepository.loadScheduleDirectory(Catalog.GROUPS)
    }.exceptionOrNull()
    assertTrue(localFailure is EiosError)
    assertEquals(setOf(1, 2, 3), localCalls.toSet())
    assertEquals(listOf(30), localBundle.directoryRepository.partialGroups().map { it.choice.id })

    val securityCalls = CopyOnWriteArrayList<Int>()
    val securityApi = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/facultyList" -> request.reply(
          200,
          """{"result":[{"Id":1,"Faculty":"И-1"},""" +
            """{"Id":2,"Faculty":"И-2"},{"Id":3,"Faculty":"И-3"}]}""",
        )

        "/api/schedule/integration/groupList" -> {
          val facultyId = request.url.parameters["facultyId"]!!.toInt()
          securityCalls += facultyId
          if (facultyId == 1) {
            throw EiosConnectionSecurityFailure(IllegalStateException("TLS mismatch"))
          }
          request.reply(
            200,
            """{"result":[{"Id":${facultyId * 10},"GroupName":"ГР-$facultyId"}]}""",
          )
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val securityBundle = createBundle(securityApi)
    val securityFailure = runCatching {
      securityBundle.directoryRepository.loadScheduleDirectory(Catalog.GROUPS)
    }.exceptionOrNull()
    assertTrue(securityFailure is EiosConnectionSecurityFailure)
    assertFalse(3 in securityCalls)
  }

  @Test
  fun deduplicatesParallelDirectoryLoadsViaDirectoryLocksAndRequestGate() = runBlocking {
    val teacherStarted = CompletableDeferred<Unit>()
    val teacherRelease = CompletableDeferred<Unit>()
    val teacherCalls = AtomicInteger()
    val facultyStarted = CompletableDeferred<Unit>()
    val facultyRelease = CompletableDeferred<Unit>()
    val facultyCalls = AtomicInteger()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> {
          teacherCalls.incrementAndGet()
          teacherStarted.complete(Unit)
          teacherRelease.await()
          request.reply(200, """{"teacherList":[{"prepId":1,"fio":"Соколов С. С."}]}""")
        }

        "/api/schedule/integration/facultyList" -> {
          facultyCalls.incrementAndGet()
          facultyStarted.complete(Unit)
          facultyRelease.await()
          request.reply(200, """{"result":[{"Id":1,"Faculty":"ИЦ"}]}""")
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)

    val loadResults = coroutineScope {
      val first = async { bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS) }
      val second = async { bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS) }
      teacherStarted.await()
      teacherRelease.complete(Unit)
      awaitAll(first, second)
    }
    assertEquals(1, teacherCalls.get())
    assertEquals(1, loadResults.count { it })
    assertEquals(1, loadResults.count { !it })

    val catalogResults = coroutineScope {
      val first = async { bundle.directoryRepository.catalog(Catalog.FACULTIES) }
      val second = async { bundle.directoryRepository.catalog(Catalog.FACULTIES) }
      facultyStarted.await()
      facultyRelease.complete(Unit)
      awaitAll(first, second)
    }
    assertEquals(1, facultyCalls.get())
    assertEquals(catalogResults[0], catalogResults[1])
  }

  @Test
  fun clearsPendingGroupsAndCachesOnLogoutAndClearCachedData() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/facultyList" -> request.reply(
          200,
          """{"result":[{"Id":1,"Faculty":"И-1"},{"Id":2,"Faculty":"И-2"}]}""",
        )

        "/api/schedule/integration/groupList" -> {
          val facultyId = request.url.parameters["facultyId"]!!.toInt()
          if (facultyId == 2) {
            request.reply(200, "{}")
          } else {
            request.reply(200, """{"result":[{"Id":10,"GroupName":"ГР-1"}]}""")
          }
        }

        "/api/schedule/integration/teacherList" -> request.reply(
          200,
          """{"teacherList":[{"prepId":1,"fio":"Кузнецов К. К."}]}""",
        )

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)

    assertTrue(bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS))
    assertTrue(
      runCatching {
        bundle.directoryRepository.loadScheduleDirectory(Catalog.GROUPS)
      }.isFailure,
    )
    assertEquals(1, bundle.directoryRepository.partialGroups().size)
    assertEquals(1, bundle.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER).size)

    bundle.settingsRepository.clearCachedData("student-1")
    assertTrue(bundle.directoryRepository.partialGroups().isEmpty())
    assertTrue(bundle.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER).isEmpty())
    assertTrue(bundle.directoryRepository.scheduleDirectory(ScheduleKind.GROUP).isEmpty())

    // Reload partial state and verify logout also wipes pendingGroups and caches.
    assertTrue(bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS))
    assertTrue(
      runCatching {
        bundle.directoryRepository.loadScheduleDirectory(Catalog.GROUPS)
      }.isFailure,
    )
    assertEquals(1, bundle.directoryRepository.partialGroups().size)

    bundle.authRepository.logout()
    assertTrue(bundle.directoryRepository.partialGroups().isEmpty())
    assertTrue(bundle.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER).isEmpty())
    assertTrue(bundle.directoryRepository.scheduleDirectory(ScheduleKind.GROUP).isEmpty())
  }

  @Test
  fun rejectsStaleDirectoryResultsOnLogoutAccountSwitchSameLoginReloginAndCacheClear() =
    runBlocking {
      // Scenario 1: logout mid-load rejects stale result.
      verifyStaleRejection { bundle ->
        bundle.authRepository.logout()
      }

      // Scenario 2: account switch mid-load rejects stale result.
      verifyStaleRejection { bundle ->
        bundle.authRepository.session =
          Session("student-2", "access-2", null, null, accountType = AccountType.STUDENT)
      }

      // Scenario 3: immediate re-login under the SAME login produces new sessionGeneration.
      verifyStaleRejection { bundle ->
        bundle.authRepository.session =
          Session("student-1", "access-relogin", null, null, accountType = AccountType.STUDENT)
      }

      // Scenario 4: clearCachedData mid-load rejects stale result even for the same session.
      verifyStaleRejection { bundle ->
        bundle.settingsRepository.clearCachedData("student-1")
      }
    }

  @Test
  fun preservesOfflineDirectoryAccessWhileRejectingOfflineRefresh() = runBlocking {
    var online = true
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> request.reply(
          200,
          """{"teacherList":[{"prepId":42,"fio":"Морозов М. М."}]}""",
        )

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)

    assertTrue(
      bundle.directoryRepository.loadScheduleDirectory(
        catalog = Catalog.TEACHERS,
        online = { online },
      ),
    )
    online = false

    // Offline read still serves already cached entries.
    val cached = bundle.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER)
    assertEquals(listOf("Морозов М. М."), cached.map { it.choice.name })

    // Forced refresh offline fails cleanly with OFFLINE without wiping cached entries.
    val error = runCatching {
      bundle.directoryRepository.loadScheduleDirectory(
        catalog = Catalog.TEACHERS,
        force = true,
        online = { online },
      )
    }.exceptionOrNull()
    assertTrue(error is EiosAuthFailure)
    assertEquals(EiosAuthProblem.OFFLINE, (error as EiosAuthFailure).problem)
    assertEquals(
      listOf("Морозов М. М."),
      bundle.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER).map { it.choice.name },
    )
  }

  @Test
  fun respectsNetworkConcurrencyLimitAndLoadsTeacherCatalog() = runBlocking {
    val policy = NetworkPolicy(maxConcurrentRequests = 2)
    val clock = FakeNetworkClock(1_000_000L)
    val coordinator = NetworkCoordinator(policy = policy, clock = clock, jitter = { 0 })
    val active = AtomicInteger()
    val peak = AtomicInteger()
    val api = testApi(coordinator = coordinator) { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/facultyList" -> request.reply(
          200,
          (1..6).joinToString(",", """{"result":[""", "]}") { id ->
            """{"Id":$id,"Faculty":"И-$id"}"""
          },
        )

        "/api/schedule/integration/groupList" -> {
          val current = active.incrementAndGet()
          peak.accumulateAndGet(current, ::maxOf)
          try {
            val id = request.url.parameters["facultyId"]!!.toInt()
            request.reply(200, """{"result":[{"Id":$id,"GroupName":"Г-$id"}]}""")
          } finally {
            active.decrementAndGet()
          }
        }

        "/api/schedule/integration/teacherList" -> request.reply(
          200,
          """{"teacherList":[{"prepId":77,"fio":"Волков В. В."}]}""",
        )

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api, clock = clock, policy = policy)

    assertTrue(bundle.directoryRepository.loadScheduleDirectory(Catalog.GROUPS))
    assertTrue(
      "Peak (${peak.get()}) exceeded limit (${policy.maxConcurrentRequests})",
      peak.get() <= policy.maxConcurrentRequests,
    )
    assertEquals(6, bundle.directoryRepository.scheduleDirectory(ScheduleKind.GROUP).size)

    // OwnScheduleRepository resolves teacher catalog directly through DirectoryRepository.
    val directTeachers = bundle.directoryRepository.catalog(Catalog.TEACHERS)
    assertEquals(listOf("Волков В. В."), directTeachers.map { it.name })
    assertNotNull(bundle.ownScheduleRepository)
  }

  @Test
  fun concurrentCacheClearAndAccountSwitchDuringGroupAssemblyRejectStaleResultWithoutCrash() =
    runBlocking {
      val api = testApi { request ->
        when (request.url.encodedPath) {
          "/api/schedule/integration/facultyList" -> request.reply(
            200,
            """{"result":[{"Id":1,"Faculty":"И-1"},{"Id":2,"Faculty":"И-2"}]}""",
          )

          "/api/schedule/integration/groupList" -> {
            val facultyId = request.url.parameters["facultyId"]!!.toInt()
            request.reply(
              200,
              """{"result":[{"Id":${facultyId * 10},"GroupName":"ГР-$facultyId"}]}""",
            )
          }

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }

      // Case 1: clearCachedData wipes pendingGroups after the last batch before assembly.
      val clearBundle = createBundle(api)
      val clearError = runCatching {
        clearBundle.directoryRepository.loadScheduleDirectory(
          catalog = Catalog.GROUPS,
          onFirstGroups = {
            clearBundle.settingsRepository.clearCachedData("student-1")
          },
        )
      }.exceptionOrNull()
      assertTrue(
        "Expected EiosSessionUnavailable, got $clearError",
        clearError is EiosSessionUnavailable,
      )
      assertTrue(clearBundle.directoryRepository.partialGroups().isEmpty())
      assertTrue(clearBundle.directoryRepository.scheduleDirectory(ScheduleKind.GROUP).isEmpty())

      // Case 2: account switch wipes pendingGroups before final assembly without leaking to B.
      val switchBundle = createBundle(api)
      val switchError = runCatching {
        switchBundle.directoryRepository.loadScheduleDirectory(
          catalog = Catalog.GROUPS,
          onFirstGroups = {
            switchBundle.authRepository.session =
              Session("student-2", "access-2", null, null, accountType = AccountType.STUDENT)
          },
        )
      }.exceptionOrNull()
      assertTrue(
        "Expected EiosSessionUnavailable, got $switchError",
        switchError is EiosSessionUnavailable,
      )
      assertTrue(switchBundle.directoryRepository.partialGroups().isEmpty())
      assertTrue(switchBundle.directoryRepository.scheduleDirectory(ScheduleKind.GROUP).isEmpty())
    }

  @Test
  fun logoutDuringPartialGroupsLoadAbortsWithoutPublishingPreviousGeneration() = runBlocking {
    val faculty1Done = CompletableDeferred<Unit>()
    val faculty2Entered = CompletableDeferred<Unit>()
    val faculty2Release = CompletableDeferred<Unit>()
    val policy = NetworkPolicy(maxConcurrentRequests = 2)
    val clock = FakeNetworkClock(1_000_000L)
    val coordinator = NetworkCoordinator(policy = policy, clock = clock, jitter = { 0 })
    val api = testApi(coordinator = coordinator) { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/facultyList" -> request.reply(
          200,
          """{"result":[{"Id":1,"Faculty":"И-1"},{"Id":2,"Faculty":"И-2"}]}""",
        )

        "/api/schedule/integration/groupList" -> {
          val facultyId = request.url.parameters["facultyId"]!!.toInt()
          if (facultyId == 1) {
            faculty1Done.complete(Unit)
            request.reply(200, """{"result":[{"Id":10,"GroupName":"ГР-1"}]}""")
          } else {
            faculty2Entered.complete(Unit)
            faculty2Release.await()
            request.reply(200, """{"result":[{"Id":20,"GroupName":"ГР-2"}]}""")
          }
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api, clock = clock, policy = policy)

    val failure = coroutineScope {
      val loadJob = async {
        runCatching {
          bundle.directoryRepository.loadScheduleDirectory(Catalog.GROUPS)
        }.exceptionOrNull()
      }
      faculty1Done.await()
      faculty2Entered.await()
      bundle.authRepository.logout()
      faculty2Release.complete(Unit)
      loadJob.await()
    }
    assertTrue(
      "Expected EiosSessionUnavailable or CancellationException, got $failure",
      failure is EiosSessionUnavailable || failure is CancellationException,
    )
    assertTrue(bundle.directoryRepository.partialGroups().isEmpty())
    assertTrue(bundle.directoryRepository.scheduleDirectory(ScheduleKind.GROUP).isEmpty())
  }

  private suspend fun verifyStaleRejection(mutateMidLoad: suspend (TestBundle) -> Unit) {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/teacherList" -> {
          entered.complete(Unit)
          release.await()
          request.reply(200, """{"teacherList":[{"prepId":99,"fio":"Устаревший У. У."}]}""")
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)

    val result = coroutineScope {
      val loadJob = async {
        runCatching {
          bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS)
        }.exceptionOrNull()
      }
      entered.await()
      mutateMidLoad(bundle)
      release.complete(Unit)
      loadJob.await()
    }
    assertTrue(
      "Expected EiosSessionUnavailable or CancellationException, got $result",
      result is EiosSessionUnavailable || result is CancellationException,
    )
    assertTrue(bundle.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER).isEmpty())
  }

  private data class TestBundle(
    val authRepository: AuthRepository,
    val directoryRepository: DirectoryRepository,
    val profileRepository: ProfileRepository,
    val ownScheduleRepository: OwnScheduleRepository,
    val settingsRepository: SettingsRepository,
  )

  private fun createBundle(
    api: EiosApi,
    clock: FakeNetworkClock = FakeNetworkClock(1_000_000L),
    policy: NetworkPolicy = NetworkPolicy(),
    browser: Boolean = false,
    diagnosticLog: (String) -> Unit = {},
  ): TestBundle {
    val sessions = EiosSessionManager(api) {}
    val authRepository = AuthRepository(sessions)
    val authorizedClient = SessionAuthorizedClient(sessions)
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
      local = null,
      policy = policy,
      clock = clock,
      browser = browser,
      diagnosticLog = diagnosticLog,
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
      local = null,
      policy = policy,
      clock = clock,
      browser = browser,
      photoCodec = AndroidPhotoCodec,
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
    authRepository.addSessionChangeListener(requestGate::onSessionChanged)
    authRepository.addSessionChangeListener(directoryRepository::onSessionChanged)
    authRepository.addSessionChangeListener(studyRepository::onSessionChanged)
    authRepository.addSessionChangeListener(profileRepository::onSessionChanged)
    authRepository.addSessionChangeListener(cacheStore::onSessionChanged)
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
    authRepository.session = Session(
      login = "student-1",
      access = "access-1",
      refresh = "refresh-1",
      teacherName = null,
      accountType = AccountType.STUDENT,
      cookies = if (browser) {
        listOf(
          "accessToken=access-1; Path=/; Secure; HttpOnly",
          "refreshToken=refresh-1; Path=/; Secure; HttpOnly",
        )
      } else {
        emptyList()
      },
    )
    return TestBundle(
      authRepository = authRepository,
      directoryRepository = directoryRepository,
      profileRepository = profileRepository,
      ownScheduleRepository = ownScheduleRepository,
      settingsRepository = settingsRepository,
    )
  }

  @Test
  fun directLoadScheduleDirectoryEnforcesBoundedTotalTimeoutAndReleasesLock() = runBlocking {
    val timer = DeadlineDispatcher(coroutineContext)
    val entered = CompletableDeferred<Unit>()
    val calls = AtomicInteger()
    val api = testApi { request ->
      if (calls.incrementAndGet() == 1) {
        entered.complete(Unit)
        awaitCancellation()
      }
      request.reply(200, """{"teacherList":[{"prepId":7,"fio":"Иванов"}]}""")
    }
    val bundle = createBundle(api)
    val first = async(timer) {
      runCatching {
        bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS)
      }.exceptionOrNull()
    }
    entered.await()
    timer.advanceBy(59_999L)
    assertTrue(first.isActive)
    timer.advanceBy(1L)
    val error = withTimeout(2_000L) { first.await() }
    assertTrue("Expected EiosTransientFailure, got $error", error is EiosTransientFailure)
    assertEquals(NetworkFailureKind.TIMEOUT, NetworkFailure.classify(error as Exception).kind)

    // Lock must be released cleanly so a subsequent load succeeds immediately.
    assertTrue(bundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS))
    assertEquals(2, calls.get())
    assertEquals(
      listOf("Иванов"),
      bundle.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER).map { it.choice.name },
    )
  }

  @Test
  fun diagnosticsDistinguishTimeoutCancellationNetworkFailureAndRejectedOwner() = runBlocking {
    val logs = CopyOnWriteArrayList<String>()

    // 1. Timeout
    val timer = DeadlineDispatcher(coroutineContext)
    val timeoutEntered = CompletableDeferred<Unit>()
    val timeoutApi = testApi {
      timeoutEntered.complete(Unit)
      awaitCancellation()
    }
    val timeoutBundle = createBundle(timeoutApi, diagnosticLog = logs::add)
    val timedOut = async(timer) {
      runCatching {
        timeoutBundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS)
      }.exceptionOrNull()
    }
    timeoutEntered.await()
    timer.advanceBy(60_000L)
    assertTrue(withTimeout(2_000L) { timedOut.await() } is EiosTransientFailure)

    // 2. External cancellation
    val cancelEntered = CompletableDeferred<Unit>()
    val cancelApi = testApi {
      cancelEntered.complete(Unit)
      awaitCancellation()
    }
    val cancelBundle = createBundle(cancelApi, diagnosticLog = logs::add)
    val cancelledJob = async {
      cancelBundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS)
    }
    cancelEntered.await()
    cancelledJob.cancelAndJoin()

    // 3. Network/HTTP failure
    val failApi = testApi { request -> request.reply(500, "{}") }
    val failBundle = createBundle(failApi, diagnosticLog = logs::add)
    assertTrue(
      runCatching {
        failBundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS)
      }.isFailure,
    )

    // 4. Stale owner rejection (cache cleared mid-load)
    val rejectEntered = CompletableDeferred<Unit>()
    val rejectRelease = CompletableDeferred<Unit>()
    val rejectApi = testApi { request ->
      rejectEntered.complete(Unit)
      rejectRelease.await()
      request.reply(200, """{"teacherList":[{"prepId":1,"fio":"Старый"}]}""")
    }
    val rejectBundle = createBundle(rejectApi, diagnosticLog = logs::add)
    val rejected = async {
      runCatching {
        rejectBundle.directoryRepository.loadScheduleDirectory(Catalog.TEACHERS)
      }.exceptionOrNull()
    }
    rejectEntered.await()
    rejectBundle.directoryRepository.clearMemoryCache()
    rejectRelease.complete(Unit)
    assertTrue(rejected.await() is EiosSessionUnavailable)

    assertTrue("Missing CATALOG_TIMEOUT in $logs", logs.any { it.startsWith("CATALOG_TIMEOUT ") })
    assertTrue(
      "Missing CATALOG_CANCELLED in $logs",
      logs.any { it.startsWith("CATALOG_CANCELLED ") },
    )
    assertTrue("Missing CATALOG_FAILED in $logs", logs.any { it.startsWith("CATALOG_FAILED ") })
    assertTrue(
      "Missing CATALOG_REJECTED in $logs",
      logs.any { it.startsWith("CATALOG_REJECTED ") },
    )
    val joined = logs.joinToString("\n")
    assertFalse(joined.contains("access-1"))
    assertFalse(joined.contains("refresh-1"))
    assertFalse(joined.contains("student-1"))
  }
}
