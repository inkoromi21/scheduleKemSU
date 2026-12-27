package ru.schedulekemsu.app.data.profile

import io.ktor.utils.io.ByteReadChannel
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.Catalog
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.Response
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.ScheduleRepository as LegacyScheduleRepository
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.auth.LocalSessionRestorer
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.external.ExternalScheduleRepository
import ru.schedulekemsu.app.data.schedule.load.ScheduleTableLoader
import ru.schedulekemsu.app.data.schedule.own.OwnScheduleRepository
import ru.schedulekemsu.app.data.schedule.sync.SemesterSynchronizer
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.reply

internal class ProfileRepositoryTest : EiosApiTestSupport() {
  @Test
  fun fetchAndSaveProfilePopulatesStateAndDelegatesThroughFacade() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_IDENTITY_FULL)

        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS_SEMESTER_1)

        "/api/personal-office/integration/userInfo" ->
          request.reply(200, """{"userInfo":{"PHOTO_URL":null}}""")

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)
    val finished = CopyOnWriteArrayList<ProfileRequest>()
    val published = CopyOnWriteArrayList<UserProfile>()

    val loaded = bundle.facade.profile(
      previous = null,
      refreshOwnGroups = true,
      onPartFinished = { part -> finished += part },
      onPart = { updated -> published += updated },
    )

    assertEquals(AccountType.STUDENT, loaded.role)
    assertEquals("Петров Пётр Петрович", loaded.name)
    assertNull(loaded.photo)
    assertEquals(loaded, bundle.profileRepository.cachedProfile())
    assertEquals(loaded, bundle.facade.cachedProfile())
    assertEquals(1, bundle.studyRepository.currentOwnGroups().size)
    assertEquals(
      listOf(ProfileRequest.IDENTITY, ProfileRequest.OWN_GROUPS, ProfileRequest.USER_INFO),
      finished,
    )
    assertTrue(published.isNotEmpty())
  }

  @Test
  fun localProfileCacheReflectsSavedStateAndInvalidatesOnDiscard() = runBlocking {
    val api = testApi { error("No network expected") }
    val bundle = createBundle(api)
    val saved = UserProfile(role = AccountType.STUDENT, name = "Смирнов Иван")

    bundle.profileRepository.saveProfile(saved)
    assertEquals(saved, bundle.profileRepository.cachedProfile())
    assertEquals(saved, bundle.profileRepository.state.value.profile)
    assertEquals("student-1", bundle.profileRepository.state.value.login)

    val cacheResult = bundle.profileRepository.profileCache()
    assertNotNull(cacheResult)
    assertNull(cacheResult?.profile)
    assertFalse(cacheResult?.isFresh == true)

    bundle.profileRepository.saveProfile(saved)
    assertEquals(saved, bundle.profileRepository.cachedProfile())
    bundle.profileRepository.discardCachedProfile()
    assertNull(bundle.profileRepository.cachedProfile())
  }

  @Test
  fun reusesSufficientInitialProfileAfterLoginWithoutDuplicateIdentityRequest() = runBlocking {
    val browserPaths = CopyOnWriteArrayList<String>()
    val browserApi = testApi(browser = true) { request ->
      browserPaths += request.url.encodedPath
      when (request.url.encodedPath) {
        EiosApi.WEB_AUTH + "auth" -> request.reply(
          200,
          """{"accessToken":"browser-access","refreshToken":"browser-refresh"}""",
          setCookies = browserCookies("browser-access", "browser-refresh"),
        )

        EiosApi.WEB_PROFILE -> request.reply(200, BROWSER_STUDENT_AREA)

        "/api/security/users/photo" ->
          request.reply(200, """{"success":true,"photoPath":null}""")

        else -> error("Unexpected browser path: ${request.url.encodedPath}")
      }
    }
    val browserBundle = createBundle(browserApi, browser = true, signInInitialSession = false)
    checkNotNull(browserBundle.authRepository.login("student-web", "secret-pass"))
    assertEquals(1, browserPaths.count { path -> path == EiosApi.WEB_PROFILE })

    val webProfile = browserBundle.profileRepository.profile(
      previous = null,
      refreshOwnGroups = false,
      onPartFinished = {},
      onPart = {},
    )
    assertEquals("Иванов Иван Иванович", webProfile.name)
    // Post-login profile reuses the auth-time WEB_PROFILE seed without a second request.
    assertEquals(1, browserPaths.count { path -> path == EiosApi.WEB_PROFILE })
    assertEquals(1, browserPaths.count { path -> path == "/api/security/users/photo" })

    // Explicit forceRefresh bypasses the single-use seed and performs a real identity fetch.
    browserBundle.profileRepository.profile(
      previous = webProfile,
      refreshOwnGroups = false,
      onPartFinished = {},
      forceRefresh = true,
      onPart = {},
    )
    assertEquals(2, browserPaths.count { path -> path == EiosApi.WEB_PROFILE })

    // Verify mobile mode also eliminates duplicate /api/security/users while still loading groups.
    val mobilePaths = CopyOnWriteArrayList<String>()
    val mobileApi = testApi { request ->
      mobilePaths += request.url.encodedPath
      when (request.url.encodedPath) {
        EiosApi.loginPath -> request.reply(
          200,
          """{"accessToken":"mobile-access","refreshToken":"mobile-refresh"}""",
        )

        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_IDENTITY_FULL)

        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS_SEMESTER_1)

        "/api/personal-office/integration/userInfo" ->
          request.reply(200, """{"userInfo":{"PHOTO_URL":null}}""")

        else -> error("Unexpected mobile path: ${request.url.encodedPath}")
      }
    }
    val mobileBundle = createBundle(mobileApi, signInInitialSession = false)
    checkNotNull(mobileBundle.authRepository.login("student-mob", "secret-pass"))

    val mobileProfile = mobileBundle.profileRepository.profile(
      previous = null,
      refreshOwnGroups = false,
      onPartFinished = {},
      onPart = {},
    )
    assertEquals("Петров Пётр Петрович", mobileProfile.name)
    assertEquals(1, mobilePaths.count { path -> path == EiosSessionManager.PROFILE })
    assertEquals(
      1,
      mobilePaths.count { path -> path == "/api/schedule/integration/currentGroupList" },
    )
    assertEquals(
      1,
      mobilePaths.count { path -> path == "/api/personal-office/integration/userInfo" },
    )
  }

  @Test
  fun partialInitialProfileStillFetchesMissingIdentityAndPreservesTeacherStub() = runBlocking {
    val identityCalls = AtomicInteger()
    val studentApi = testApi { request ->
      when (request.url.encodedPath) {
        EiosApi.loginPath -> request.reply(
          200,
          """{"accessToken":"mobile-access","refreshToken":"mobile-refresh"}""",
        )

        EiosSessionManager.PROFILE -> {
          if (identityCalls.incrementAndGet() == 1) {
            // Partial response without name must NOT suppress the profile identity fetch.
            request.reply(200, """{"userType":"обучающийся"}""")
          } else {
            request.reply(200, STUDENT_IDENTITY_FULL)
          }
        }

        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS_SEMESTER_1)

        "/api/personal-office/integration/userInfo" ->
          request.reply(200, """{"userInfo":{"PHOTO_URL":null}}""")

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val studentBundle = createBundle(studentApi, signInInitialSession = false)
    checkNotNull(studentBundle.authRepository.login("student-partial", "secret-pass"))

    val resolvedStudent = studentBundle.profileRepository.profile(
      previous = null,
      refreshOwnGroups = false,
      onPartFinished = {},
      onPart = {},
    )
    assertEquals("Петров Пётр Петрович", resolvedStudent.name)
    assertEquals(2, identityCalls.get())

    // Teacher account does not require student groups and preserves empInfo/departments stub.
    val teacherPaths = CopyOnWriteArrayList<String>()
    val teacherApi = testApi { request ->
      teacherPaths += request.url.encodedPath
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> request.reply(200, TEACHER_IDENTITY_FULL)

        "/api/personal-office/integration/empInfo" ->
          request.reply(200, """{"empList":[{"DEP":"Кафедра ИТ"}]}""")

        "/api/personal-office/integration/userInfo" ->
          request.reply(200, """{"userInfo":{"PHOTO_URL":null}}""")

        else -> error("Unexpected teacher path: ${request.url.encodedPath}")
      }
    }
    val teacherBundle = createBundle(teacherApi, signInInitialSession = false)
    teacherBundle.authRepository.session = testSession(
      login = "teacher-1",
      access = "teacher-access",
      role = AccountType.TEACHER,
      teacherName = "Сидоров Сергей Сергеевич",
    )

    val teacherProfile = teacherBundle.profileRepository.profile(
      previous = null,
      refreshOwnGroups = true,
      onPartFinished = {},
      onPart = {},
    )
    assertEquals(AccountType.TEACHER, teacherProfile.role)
    assertEquals("Сидоров Сергей Сергеевич", teacherProfile.name)
    assertEquals(listOf("Кафедра ИТ"), teacherProfile.departments)
    assertTrue("/api/schedule/integration/currentGroupList" !in teacherPaths)
    assertTrue("/api/personal-office/integration/empInfo" in teacherPaths)
  }

  @Test
  fun deduplicatesConcurrentProfileRequestsAndAllowsWaiterCancellation() = runBlocking {
    withTimeout(5_000L) {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val identityHits = AtomicInteger()
      val userInfoHits = AtomicInteger()
      val api = testApi { request ->
        when (request.url.encodedPath) {
          EiosSessionManager.PROFILE -> {
            identityHits.incrementAndGet()
            started.complete(Unit)
            release.await()
            request.reply(200, STUDENT_IDENTITY_FULL)
          }

          "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS_SEMESTER_1)

          "/api/personal-office/integration/userInfo" -> {
            userInfoHits.incrementAndGet()
            request.reply(200, """{"userInfo":{"PHOTO_URL":null}}""")
          }

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api)

      val first = async(start = CoroutineStart.UNDISPATCHED) {
        bundle.profileRepository.profile(
          previous = null,
          refreshOwnGroups = false,
          onPartFinished = {},
          onPart = {},
        )
      }
      started.await()
      val second = async(start = CoroutineStart.UNDISPATCHED) {
        bundle.profileRepository.profile(
          previous = null,
          refreshOwnGroups = false,
          onPartFinished = {},
          onPart = {},
        )
      }
      val cancelledWaiter = async(start = CoroutineStart.UNDISPATCHED) {
        bundle.profileRepository.profile(
          previous = null,
          refreshOwnGroups = false,
          onPartFinished = {},
          onPart = {},
        )
      }
      yield()
      cancelledWaiter.cancelAndJoin()
      release.complete(Unit)

      val firstResult = first.await()
      val secondResult = second.await()
      assertEquals(firstResult, secondResult)
      assertEquals("Петров Пётр Петрович", firstResult.name)
      assertEquals(1, identityHits.get())
      assertEquals(1, userInfoHits.get())
    }
  }

  @Test
  fun loadsOwnGroupsUpdatesOwnerAndInvalidatesCalendarOnSemesterChange() = runBlocking {
    val calls = AtomicInteger()
    val semesterChanges = AtomicInteger()
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> {
          if (calls.incrementAndGet() == 1) {
            request.reply(200, OWN_GROUPS_SEMESTER_1)
          } else {
            request.reply(200, OWN_GROUPS_SEMESTER_2)
          }
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api, onSemesterChanged = { semesterChanges.incrementAndGet() })

    val firstChoices = bundle.facade.catalog(Catalog.OWN)
    assertEquals(listOf(Choice(42, "ПИ-251", ScheduleKind.GROUP)), firstChoices)
    assertEquals(101, bundle.studyRepository.currentOwnGroups().single().semesterId)
    assertEquals(0, semesterChanges.get())

    bundle.profileRepository.discardCachedProfile()
    assertEquals(101, bundle.studyRepository.currentOwnGroups().single().semesterId)
    assertEquals(1, calls.get())
    val secondChoices = bundle.studyRepository.loadOwnGroups()
    assertEquals(listOf(Choice(42, "ПИ-251", ScheduleKind.GROUP)), secondChoices)
    assertEquals(102, bundle.studyRepository.currentOwnGroups().single().semesterId)
    assertEquals(2, calls.get())
    assertEquals(1, semesterChanges.get())
    bundle.studyRepository.loadOwnGroups()
    assertEquals(3, calls.get())
    assertEquals(1, semesterChanges.get())
  }

  @Test
  fun concurrentProfileAndOwnGroupsReadsAndWritesMaintainAtomicState() = runBlocking {
    withTimeout(5_000L) {
      val api = testApi { request ->
        when (request.url.encodedPath) {
          "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS_SEMESTER_1)
          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api)
      val stop = AtomicBoolean(false)

      coroutineScope {
        val writers = (1..4).map { worker ->
          async(Dispatchers.Default) {
            repeat(40) { step ->
              bundle.profileRepository.saveProfile(
                UserProfile(role = AccountType.STUDENT, name = "Student-$worker-$step"),
              )
              if (step % 10 == 0) {
                bundle.studyRepository.loadOwnGroups()
              }
            }
          }
        }
        val readers = (1..4).map {
          async(Dispatchers.Default) {
            while (!stop.get() && isActive) {
              val snapshot = bundle.profileRepository.state.value
              if (snapshot.profile != null) {
                assertEquals("student-1", snapshot.login)
                assertEquals(AccountType.STUDENT, snapshot.profile.role)
                assertNotNull(snapshot.sessionGeneration)
              }
              val studies = bundle.studyRepository.currentSnapshot()
              if (studies.ownGroups.isNotEmpty()) {
                assertEquals("student-1", studies.account?.login)
                assertNotNull(studies.account?.sessionGeneration)
              }
              bundle.profileRepository.cachedProfile()
              bundle.studyRepository.currentOwnGroups()
            }
          }
        }
        try {
          writers.awaitAll()
        } finally {
          stop.set(true)
        }
        readers.awaitAll()
      }
      assertNotNull(bundle.profileRepository.cachedProfile())
      assertEquals(1, bundle.studyRepository.currentOwnGroups().size)
    }
  }

  @Test
  fun accountSwitchAndSameLoginReloginIsolateStateAndRejectStaleResults() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS_SEMESTER_1)
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)
    val firstIdentity = checkNotNull(bundle.authorizedClient.currentAccount())
    bundle.profileRepository.saveProfile(UserProfile(role = AccountType.STUDENT, name = "User A"))
    bundle.studyRepository.loadOwnGroups()
    assertEquals("User A", bundle.profileRepository.cachedProfile()?.name)
    assertEquals(1, bundle.studyRepository.currentOwnGroups().size)

    // Switch to another user clears profile and ownGroups immediately.
    bundle.authRepository.session = testSession("student-2", "access-2")
    val secondIdentity = checkNotNull(bundle.authorizedClient.currentAccount())
    assertNotEquals(firstIdentity.sessionGeneration, secondIdentity.sessionGeneration)
    assertNull(bundle.profileRepository.cachedProfile())
    assertTrue(bundle.studyRepository.currentOwnGroups().isEmpty())

    // Stale writer from user A is rejected.
    val staleSave = runCatching {
      bundle.profileRepository.saveProfile(
        UserProfile(role = AccountType.STUDENT, name = "Stale A"),
        stillCurrent = { bundle.authorizedClient.isSameAccount(firstIdentity) },
      )
    }.exceptionOrNull()
    assertTrue(staleSave is EiosSessionUnavailable)
    assertNull(bundle.profileRepository.cachedProfile())

    // Immediate re-login under the SAME login advances generation and clears old state.
    bundle.profileRepository.saveProfile(UserProfile(role = AccountType.STUDENT, name = "User B1"))
    bundle.authRepository.session = testSession("student-2", "access-2-relogin")
    val reloginIdentity = checkNotNull(bundle.authorizedClient.currentAccount())
    assertNotEquals(secondIdentity.sessionGeneration, reloginIdentity.sessionGeneration)
    assertNull(bundle.profileRepository.cachedProfile())
    assertTrue(bundle.studyRepository.currentOwnGroups().isEmpty())

    val staleGroups = runCatching {
      bundle.studyRepository.loadOwnGroups(secondIdentity)
    }.exceptionOrNull()
    assertTrue(staleGroups is EiosSessionUnavailable)
    assertTrue(bundle.studyRepository.currentOwnGroups().isEmpty())

    val staleSameLogin = runCatching {
      bundle.profileRepository.saveProfile(
        UserProfile(role = AccountType.STUDENT, name = "Stale B1"),
        stillCurrent = { bundle.authorizedClient.isSameAccount(secondIdentity) },
      )
    }.exceptionOrNull()
    assertTrue(staleSameLogin is EiosSessionUnavailable)
    assertNull(bundle.profileRepository.cachedProfile())
  }

  @Test
  fun logoutDuringInFlightProfileLoadCancelsAndPreventsStaleState() = runBlocking {
    withTimeout(5_000L) {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val api = testApi { request ->
        when (request.url.encodedPath) {
          EiosSessionManager.PROFILE -> {
            started.complete(Unit)
            release.await()
            request.reply(200, STUDENT_IDENTITY_FULL)
          }

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api)

      val inFlight = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching {
          bundle.profileRepository.profile(
            previous = null,
            refreshOwnGroups = false,
            onPartFinished = {},
            onPart = {},
          )
        }
      }
      started.await()

      bundle.authRepository.logout()
      release.complete(Unit)

      assertTrue(inFlight.await().exceptionOrNull() is CancellationException)
      assertNull(bundle.profileRepository.cachedProfile())
      assertEquals(ProfileState(), bundle.profileRepository.state.value)
    }
  }

  @Test
  fun browserModeDownloadsValidatesAndEncodesPhotoAndHandlesMissingPhoto() = runBlocking {
    val photoBytes = VALID_PNG_BYTES
    val photoResponseMode = AtomicInteger(0)
    val api = testApi(browser = true) { request ->
      when (request.url.encodedPath) {
        EiosApi.WEB_PROFILE -> request.reply(200, BROWSER_STUDENT_AREA)

        "/api/security/users/photo" -> {
          if (photoResponseMode.get() == 0) {
            request.reply(
              200,
              """{"success":true,"photoPath":"private/user-photos/student_42.png"}""",
            )
          } else {
            request.reply(200, """{"success":true,"photoPath":null}""")
          }
        }

        "/api/storage/private/user-photos/student_42.png" ->
          Response(200, "", contentType = "image/png", channel = ByteReadChannel(photoBytes))

        else -> error("Unexpected browser photo path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api, browser = true)

    val withPhoto = bundle.profileRepository.profile(
      previous = null,
      refreshOwnGroups = false,
      onPartFinished = {},
      onPart = {},
    )
    assertEquals("Иванов Иван Иванович", withPhoto.name)
    assertEquals(Base64.getEncoder().encodeToString(photoBytes), withPhoto.photo)

    // Confirmed absence of student photo clears previously cached photo cleanly.
    photoResponseMode.set(1)
    val withoutPhoto = bundle.profileRepository.profile(
      previous = withPhoto,
      refreshOwnGroups = false,
      onPartFinished = {},
      forceRefresh = true,
      onPart = {},
    )
    assertNull(withoutPhoto.photo)
    assertNull(bundle.profileRepository.cachedProfile()?.photo)

    // Missing photo for a teacher who previously had one marks profile update incomplete.
    val teacherApi = testApi { request ->
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> request.reply(200, TEACHER_IDENTITY_FULL)

        "/api/personal-office/integration/empInfo" ->
          request.reply(200, """{"empList":[{"DEP":"Кафедра ИТ"}]}""")

        "/api/personal-office/integration/userInfo" ->
          request.reply(200, """{"userInfo":{"PHOTO_URL":null}}""")

        else -> error("Unexpected teacher photo path: ${request.url.encodedPath}")
      }
    }
    val teacherBundle = createBundle(teacherApi, signInInitialSession = false)
    teacherBundle.authRepository.session = testSession(
      login = "teacher-photo",
      access = "teacher-access",
      role = AccountType.TEACHER,
      teacherName = "Сидоров Сергей Сергеевич",
    )
    val teacherFailure = runCatching {
      teacherBundle.profileRepository.profile(
        previous = UserProfile(role = AccountType.TEACHER, photo = "OLD_BASE64"),
        refreshOwnGroups = false,
        onPartFinished = {},
        onPart = {},
      )
    }.exceptionOrNull()
    assertTrue(teacherFailure is EiosError)
  }

  @Test
  fun clearingCacheDuringInFlightProfileLoadRejectsStaleWrite() = runBlocking {
    withTimeout(5_000L) {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val api = testApi { request ->
        when (request.url.encodedPath) {
          EiosSessionManager.PROFILE -> {
            started.complete(Unit)
            release.await()
            request.reply(200, STUDENT_IDENTITY_FULL)
          }

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api)

      val inFlight = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching {
          bundle.profileRepository.profile(
            previous = null,
            refreshOwnGroups = false,
            onPartFinished = {},
            onPart = {},
          )
        }
      }
      started.await()

      bundle.profileRepository.clearMemoryCache()
      release.complete(Unit)

      assertTrue(inFlight.await().exceptionOrNull() is EiosSessionUnavailable)
      assertNull(bundle.profileRepository.cachedProfile())
    }
  }

  @Test
  fun browserPhotoSecurityChecksRejectTraversalInvalidSuccessNonImageAndBadDecode() = runBlocking {
    val scenario = AtomicInteger(0)
    val api = testApi(browser = true) { request ->
      when (request.url.encodedPath) {
        EiosApi.WEB_PROFILE -> request.reply(200, BROWSER_STUDENT_AREA)

        "/api/security/users/photo" -> when (scenario.get()) {
          0 -> request.reply(
            200,
            """{"success":true,"photoPath":"private/user-photos/.."}""",
          )

          1 -> request.reply(
            200,
            """{"success":false,"photoPath":"private/user-photos/ok.png"}""",
          )

          else -> request.reply(
            200,
            """{"success":true,"photoPath":"private/user-photos/ok.png"}""",
          )
        }

        "/api/storage/private/user-photos/ok.png" -> when (scenario.get()) {
          2 -> Response(200, "<html>not-an-image</html>", contentType = "text/html")
          else -> Response(200, "corrupt-bytes", contentType = "image/png")
        }

        else -> error("Unexpected security test path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api, browser = true, photoCodec = strictPngPhotoCodec())

    for (mode in 0..3) {
      scenario.set(mode)
      val error = runCatching {
        bundle.profileRepository.profile(
          previous = null,
          refreshOwnGroups = false,
          onPartFinished = {},
          forceRefresh = true,
          onPart = {},
        )
      }.exceptionOrNull()
      assertTrue("Expected EiosError for security mode $mode, got $error", error is EiosError)
      assertNull(bundle.profileRepository.cachedProfile()?.photo)
    }
  }

  @Test
  fun profileAndScheduleUpdatesPreserveEachOtherStateAndCapabilities() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        EiosSessionManager.PROFILE -> request.reply(200, STUDENT_IDENTITY_FULL)

        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS_SEMESTER_1)

        "/api/personal-office/integration/userInfo" ->
          request.reply(200, """{"userInfo":{"PHOTO_URL":null}}""")

        "/api/schedule/integration/currentDayInfo" -> request.reply(200, CURRENT_DAY_INFO)

        "/api/schedule/integration/weekList" -> request.reply(200, WEEK_LIST)

        "/api/schedule/integration/getGroupSheduleTable" -> request.reply(200, GROUP_RESPONSE)

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api)

    val loadedProfile = bundle.profileRepository.profile(
      previous = null,
      refreshOwnGroups = true,
      onPartFinished = {},
      onPart = {},
    )
    assertEquals("Петров Пётр Петрович", loadedProfile.name)
    assertEquals(1, bundle.studyRepository.currentOwnGroups().size)

    // The loader reads the current semester from StudyRepository without the facade.
    val loadedTable = bundle.externalScheduleRepository.loadRequestedSchedule(
      choice = Choice(42, "ПИ-251", ScheduleKind.GROUP),
      knownPersonal = true,
    )
    assertEquals(101, loadedTable.snapshot.semesterId)
    val savedTables = bundle.cacheStore.saveSchedules(listOf(loadedTable))
    assertEquals(1, savedTables.size)

    // Schedule save leaves cached profile and own groups intact.
    assertEquals(loadedProfile, bundle.profileRepository.cachedProfile())
    assertEquals(1, bundle.studyRepository.currentOwnGroups().size)

    // Updating profile leaves saved schedule list intact.
    val updatedProfile = loadedProfile.copy(name = "Петров Пётр Обновлённый")
    bundle.profileRepository.saveProfile(updatedProfile)
    assertEquals(updatedProfile, bundle.profileRepository.cachedProfile())
    val merged = bundle.cacheStore.mergeLocalSchedules(
      existing = savedTables,
      choices = { listOf(Choice(42, "ПИ-251", ScheduleKind.GROUP)) },
    )
    assertEquals(savedTables, merged)
  }

  private data class TestBundle(
    val authRepository: AuthRepository,
    val authorizedClient: SessionAuthorizedClient,
    val requestGate: ScheduleRequestGate,
    val studyRepository: StudyRepository,
    val profileRepository: ProfileRepository,
    val externalScheduleRepository: ExternalScheduleRepository,
    val cacheStore: ScheduleCacheStore,
    val facade: LegacyScheduleRepository,
  )

  private fun createBundle(
    api: EiosApi,
    browser: Boolean = false,
    signInInitialSession: Boolean = true,
    photoCodec: PhotoCodec = strictPngPhotoCodec(),
    onSemesterChanged: () -> Unit = {},
  ): TestBundle {
    val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
    val policy = NetworkPolicy(
      scheduleSyncInterval = 1.hours,
      relatedScheduleSyncInterval = 24.hours,
      profileSyncInterval = 24.hours,
    )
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
      onSemesterChanged = {
        calendarRepository.invalidateSemesterCalendar()
        onSemesterChanged()
      },
    )
    val profileRepository = ProfileRepository(
      authorizedClient = authorizedClient,
      studyRepository = studyRepository,
      authorization = authRepository.authorization,
      policy = policy,
      clock = clock,
      browser = browser,
      photoCodec = photoCodec,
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
    if (signInInitialSession) {
      authRepository.session = testSession("student-1", "access-1", browser = browser)
    }
    return TestBundle(
      authRepository = authRepository,
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      studyRepository = studyRepository,
      profileRepository = profileRepository,
      externalScheduleRepository = externalScheduleRepository,
      cacheStore = cacheStore,
      facade = facade,
    )
  }

  private fun strictPngPhotoCodec(): PhotoCodec = object : PhotoCodec {
    override suspend fun validateAndEncode(bytes: ByteArray): String {
      if (bytes.size < VALID_PNG_BYTES.size ||
        !bytes.copyOf(VALID_PNG_BYTES.size).contentEquals(VALID_PNG_BYTES)
      ) {
        throw IOException("Invalid PNG header")
      }
      return Base64.getEncoder().encodeToString(bytes)
    }
  }

  private fun browserCookies(access: String, refresh: String): List<String> = listOf(
    "accessToken=$access; Path=/; Secure; HttpOnly",
    "refreshToken=$refresh; Path=/; Secure; HttpOnly",
  )

  private fun testSession(
    login: String,
    access: String,
    browser: Boolean = false,
    role: AccountType = AccountType.STUDENT,
    teacherName: String? = null,
  ): Session = Session(
    login = login,
    access = access,
    refresh = "refresh-$access",
    teacherName = teacherName,
    password = "secret-$login",
    accountType = role,
    cookies = if (browser) browserCookies(access, "refresh-$access") else emptyList(),
  )

  private companion object {
    const val FIXED_NOW_MILLIS = 1_796_363_400_000L
    val VALID_PNG_BYTES = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    const val STUDENT_IDENTITY_FULL =
      """{"userType":"обучающийся","lastName":"Петров",""" +
        """"firstName":"Пётр","middleName":"Петрович"}"""
    const val TEACHER_IDENTITY_FULL =
      """{"userType":"сотрудник","lastName":"Сидоров",""" +
        """"firstName":"Сергей","middleName":"Сергеевич"}"""
    const val BROWSER_STUDENT_AREA =
      """{"userInfo":{"userType":"обучающийся","lastName":"Иванов",""" +
        """"firstName":"Иван","middleName":"Иванович"}}"""
    const val OWN_GROUPS_SEMESTER_1 =
      """{"success":true,"currentGroupList":[{"groupId":42,"groupName":"ПИ-251",""" +
        """"facultyId":5,"facultyName":"ИЦ","studyYear":2,"semesterId":101}]}"""
    const val OWN_GROUPS_SEMESTER_2 =
      """{"success":true,"currentGroupList":[{"groupId":42,"groupName":"ПИ-251",""" +
        """"facultyId":5,"facultyName":"ИЦ","studyYear":2,"semesterId":102}]}"""
    const val CURRENT_DAY_INFO =
      """{"success":true,"currentDay":{"weekNum":1,"weekType":"нечетная"}}"""
    const val WEEK_LIST = """{"success":true,"result":[{"Id":201,"Num":1}]}"""
    const val GROUP_RESPONSE =
      """{"success":true,"result":{""" +
        """"WeekList":[{"DayNum":1,"DayName":"Понедельник"}],""" +
        """"CoupleList":[{"Num":1,"Description":"08:30–10:00"}],""" +
        """"Table":{"weekDay1":{"coupleAll1":[{"DiscName":"Математика","AuditoryName":"105"}],""" +
        """"coupleOdd1":[],"coupleEven1":[]}}}}"""
  }
}
