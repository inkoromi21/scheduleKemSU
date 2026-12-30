package ru.schedulekemsu.app.data.profile

import io.ktor.utils.io.ByteReadChannel
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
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
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.AccountType
import ru.schedulekemsu.app.Choice
import ru.schedulekemsu.app.EiosApi
import ru.schedulekemsu.app.EiosApiTestSupport
import ru.schedulekemsu.app.EiosError
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.EiosSessionUnavailable
import ru.schedulekemsu.app.FakeNetworkClock
import ru.schedulekemsu.app.GroupListState
import ru.schedulekemsu.app.NetworkCoordinator
import ru.schedulekemsu.app.NetworkPolicy
import ru.schedulekemsu.app.ProfileRequest
import ru.schedulekemsu.app.Response
import ru.schedulekemsu.app.ScheduleKind
import ru.schedulekemsu.app.Session
import ru.schedulekemsu.app.UserProfile
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.schedule.external.ExternalScheduleRepository
import ru.schedulekemsu.app.data.schedule.load.ScheduleTableLoader
import ru.schedulekemsu.app.data.schedule.sync.SemesterSynchronizer
import ru.schedulekemsu.app.data.study.StudyRepository
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.reply

internal class ProfileRepositoryTest : EiosApiTestSupport() {
  @Test
  fun fetchAndSaveProfilePopulatesStateAndOwnGroups() = runBlocking {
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

    val loaded = bundle.profileRepository.profile(
      previous = null,
      refreshOwnGroups = true,
      onPartFinished = { part -> finished += part },
      onPart = { updated -> published += updated },
    )

    assertEquals(AccountType.STUDENT, loaded.role)
    assertEquals("Петров Пётр Петрович", loaded.name)
    assertNull(loaded.photo)
    assertEquals(loaded, bundle.profileRepository.cachedProfile())
    assertEquals(loaded, bundle.profileRepository.state.value.profile)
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

    val firstChoices = bundle.studyRepository.loadOwnGroups()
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

    // Unconfirmed null photoPath preserves existing cached photo and marks update incomplete.
    photoResponseMode.set(1)
    val nullFailure = runCatching {
      bundle.profileRepository.profile(
        previous = withPhoto,
        refreshOwnGroups = false,
        onPartFinished = {},
        forceRefresh = true,
        onPart = {},
      )
    }.exceptionOrNull()
    assertTrue(nullFailure is EiosError)
    assertEquals(
      Base64.getEncoder().encodeToString(photoBytes),
      bundle.profileRepository.cachedProfile()?.photo,
    )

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

    // The loader reads the current semester from StudyRepository.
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

  @Test
  fun browserAuthConfirmsStudentRoleAndUserIdBeforeScheduleAndTwoFactorPreservesIdentity() =
    runBlocking {
      val paths = CopyOnWriteArrayList<String>()
      val api = testApi(browser = true) { request ->
        paths += request.url.encodedPath
        when (request.url.encodedPath) {
          EiosApi.WEB_AUTH + "auth" -> request.reply(
            200,
            BROWSER_AUTH_STUDENT_CONFIRMED,
            setCookies = browserCookies("browser-access-1", "browser-refresh-1"),
          )

          EiosApi.WEB_PROFILE -> request.reply(200, BROWSER_AREA_CONFIRMED_NO_USERTYPE)

          "/api/security/users/photo" ->
            request.reply(200, """{"success":true,"photoPath":null}""")

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api, browser = true, signInInitialSession = false)

      val signedIn = checkNotNull(bundle.authRepository.login("student-confirmed", "secret-pass"))
      assertEquals(AccountType.STUDENT, signedIn.role)
      assertEquals(77_001L, signedIn.userId)
      assertEquals(AccountType.STUDENT, bundle.authRepository.currentAccount()?.role)
      assertEquals(77_001L, bundle.authRepository.currentAccount()?.userId)
      assertEquals(1, paths.count { it == EiosApi.WEB_PROFILE })

      val profile = bundle.profileRepository.profile(
        previous = null,
        refreshOwnGroups = false,
        onPartFinished = {},
        onPart = {},
      )
      assertEquals(AccountType.STUDENT, profile.role)
      assertEquals(77_001L, profile.userId)
      assertEquals("Иванов Иван Иванович", profile.name)
      assertEquals("ПИ-251", profile.study?.groupName)
      assertEquals(GroupListState.SINGLE, profile.study?.groupListState)
      assertEquals("09.03.03", profile.study?.specialtyCode)
      assertEquals(1, paths.count { it == EiosApi.WEB_PROFILE })

      val twoFactorApi = testApi(browser = true) { request ->
        when (request.url.encodedPath) {
          EiosApi.WEB_AUTH + "auth" -> request.reply(
            200,
            """{"twoFactorAuthEnabled":true}""",
          )

          EiosApi.WEB_AUTH + "auth-by-code" -> request.reply(
            200,
            BROWSER_AUTH_2FA_STUDENT_CONFIRMED,
            setCookies = browserCookies("browser-access-2fa", "browser-refresh-2fa"),
          )

          EiosApi.WEB_PROFILE -> request.reply(200, BROWSER_AREA_CONFIRMED_NO_USERTYPE)

          else -> error("Unexpected 2FA path: ${request.url.encodedPath}")
        }
      }
      val twoFactorBundle = createBundle(twoFactorApi, browser = true, signInInitialSession = false)
      assertNull(twoFactorBundle.authRepository.login("student-2fa", "secret-pass"))
      val confirmed = twoFactorBundle.authRepository.confirm(
        "student-2fa",
        "123456",
        "secret-pass",
      )
      assertEquals(AccountType.STUDENT, confirmed.role)
      assertEquals(77_002L, confirmed.userId)
      assertEquals(77_002L, twoFactorBundle.authRepository.currentAccount()?.userId)
    }

  @Test
  fun unknownUserTypeAndPartialProfileCompleteCleanlyWithoutRepeatedRoleProbes() = runBlocking {
    val profileCalls = AtomicInteger()
    val api = testApi(browser = true) { request ->
      when (request.url.encodedPath) {
        EiosApi.WEB_AUTH + "auth" -> request.reply(
          200,
          BROWSER_AUTH_UNKNOWN_ROLE,
          setCookies = browserCookies("unknown-access", "unknown-refresh"),
        )

        EiosApi.WEB_PROFILE -> {
          profileCalls.incrementAndGet()
          request.reply(200, BROWSER_AREA_NO_STUDY)
        }

        "/api/security/users/photo" ->
          request.reply(200, """{"success":true,"photoPath":null}""")

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api, browser = true, signInInitialSession = false)

    val signedIn = checkNotNull(bundle.authRepository.login("unknown-role-user", "secret-pass"))
    assertNull(signedIn.role)
    assertEquals(77_003L, signedIn.userId)
    assertEquals(1, profileCalls.get())

    bundle.authRepository.restoreSession()
    bundle.authRepository.restoreSession()
    assertEquals(1, profileCalls.get())

    val loaded = bundle.profileRepository.profile(
      previous = null,
      refreshOwnGroups = false,
      onPartFinished = {},
      onPart = {},
    )
    assertNull(loaded.role)
    assertEquals(77_003L, loaded.userId)
    assertEquals("Соколов Алексей Петрович", loaded.name)
    assertNull(loaded.study)
    assertEquals(1, profileCalls.get())
    assertEquals(loaded, bundle.profileRepository.cachedProfile())
  }

  @Test
  fun studySummaryDistinguishesMissingKeysNullReplacementAmbiguityAndTransientError() =
    runBlocking {
      val mode = AtomicInteger(0)
      val api = testApi(browser = true) { request ->
        when (request.url.encodedPath) {
          EiosApi.WEB_PROFILE -> when (mode.get()) {
            0 -> request.reply(200, BROWSER_AREA_AMBIGUOUS_STRING)
            1 -> request.reply(200, BROWSER_AREA_AMBIGUOUS_ARRAY)
            2 -> request.reply(200, BROWSER_AREA_CONFIRMED_NO_USERTYPE)
            3 -> request.reply(200, BROWSER_AREA_NO_STUDY)
            4 -> request.reply(200, BROWSER_AREA_OMITTED_STUDY_KEYS)
            5 -> request.reply(200, BROWSER_AREA_REPLACED_GROUP)
            else -> request.reply(503, """{"message":"temporary unavailable"}""")
          }

          "/api/security/users/photo" ->
            request.reply(200, """{"success":true,"photoPath":null}""")

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api, browser = true)

      val ambiguousString = bundle.profileRepository.profile(
        previous = null,
        refreshOwnGroups = false,
        onPartFinished = {},
        forceRefresh = true,
        onPart = {},
      )
      assertNull(ambiguousString.study?.groupName)
      assertEquals(GroupListState.AMBIGUOUS, ambiguousString.study?.groupListState)

      mode.set(1)
      val ambiguousArray = bundle.profileRepository.profile(
        previous = ambiguousString,
        refreshOwnGroups = false,
        onPartFinished = {},
        forceRefresh = true,
        onPart = {},
      )
      assertNull(ambiguousArray.study?.groupName)
      assertEquals(GroupListState.AMBIGUOUS, ambiguousArray.study?.groupListState)

      mode.set(2)
      val activeStudy = bundle.profileRepository.profile(
        previous = ambiguousArray,
        refreshOwnGroups = false,
        onPartFinished = {},
        forceRefresh = true,
        onPart = {},
      )
      assertEquals("ПИ-251", activeStudy.study?.groupName)
      assertEquals("ПИ-251", activeStudy.study?.displayableGroupName)
      assertFalse(activeStudy.study?.groupUnconfirmedInLatestResponse == true)
      assertEquals(GroupListState.SINGLE, activeStudy.study?.groupListState)
      assertEquals("09.03.03", activeStudy.study?.specialtyCode)

      // Explicit null keys keep stored data intact while hiding stale group from confirmed UI.
      mode.set(3)
      val nullStudyReply = bundle.profileRepository.profile(
        previous = activeStudy,
        refreshOwnGroups = false,
        onPartFinished = {},
        forceRefresh = true,
        onPart = {},
      )
      assertEquals("ПИ-251", nullStudyReply.study?.groupName)
      assertTrue(nullStudyReply.study?.groupUnconfirmedInLatestResponse == true)
      assertNull(nullStudyReply.study?.displayableGroupName)
      assertEquals("09.03.03", nullStudyReply.study?.specialtyCode)

      // Missing optional JSON keys also never wipe local data or show stale group as confirmed.
      mode.set(4)
      val omittedKeysReply = bundle.profileRepository.profile(
        previous = activeStudy,
        refreshOwnGroups = false,
        onPartFinished = {},
        forceRefresh = true,
        onPart = {},
      )
      assertEquals("ПИ-251", omittedKeysReply.study?.groupName)
      assertTrue(omittedKeysReply.study?.groupUnconfirmedInLatestResponse == true)
      assertNull(omittedKeysReply.study?.displayableGroupName)

      // Confirmed non-empty replacement updates the stored and displayed group.
      mode.set(5)
      val replacedGroup = bundle.profileRepository.profile(
        previous = omittedKeysReply,
        refreshOwnGroups = false,
        onPartFinished = {},
        forceRefresh = true,
        onPart = {},
      )
      assertEquals("ПИ-252", replacedGroup.study?.groupName)
      assertEquals("ПИ-252", replacedGroup.study?.displayableGroupName)
      assertFalse(replacedGroup.study?.groupUnconfirmedInLatestResponse == true)

      // Transient network failure keeps the valid cached profile completely untouched.
      mode.set(6)
      val failure = runCatching {
        bundle.profileRepository.profile(
          previous = replacedGroup,
          refreshOwnGroups = false,
          onPartFinished = {},
          forceRefresh = true,
          onPart = {},
        )
      }.exceptionOrNull()
      assertNotNull(failure)
      assertEquals("ПИ-252", bundle.profileRepository.cachedProfile()?.study?.displayableGroupName)
      assertFalse(
        bundle.profileRepository.cachedProfile()?.study?.groupUnconfirmedInLatestResponse == true,
      )
    }

  @Test
  fun accountIdentityOptionalUserIdEnforcesGenerationRefinementAndMismatchRejection() =
    runBlocking {
      val gen1Unknown = AccountIdentity(
        login = "student-id",
        role = null,
        sessionGeneration = 1L,
        userId = null,
      )
      val gen1Confirmed = AccountIdentity(
        login = "student-id",
        role = AccountType.STUDENT,
        sessionGeneration = 1L,
        userId = 77_001L,
      )
      val gen1Mismatch = AccountIdentity(
        login = "student-id",
        role = AccountType.STUDENT,
        sessionGeneration = 1L,
        userId = 77_002L,
      )
      val gen2SameUser = AccountIdentity(
        login = "student-id",
        role = AccountType.STUDENT,
        sessionGeneration = 2L,
        userId = 77_001L,
      )

      // Optional userId never weakens sessionGeneration and rejects mismatched confirmed IDs.
      assertTrue(gen1Unknown.matchesScheduleAccount(gen1Confirmed))
      assertFalse(gen1Confirmed.matchesAccount(gen1Mismatch))
      assertFalse(gen1Confirmed.matchesScheduleAccount(gen1Mismatch))
      assertFalse(gen1Confirmed.matchesAccount(gen2SameUser))
      assertFalse(gen1Confirmed.matchesScheduleAccount(gen2SameUser))
      assertFalse(gen1Unknown.matchesScheduleAccount(gen2SameUser))

      // Confirmed Session.userId cannot be overwritten mid-session by a different ID.
      val sessionWithId = testSession("student-id", "access-1").copyWithUserId(77_001L)
      val untouched = sessionWithId.withProfile(
        Json.decodeFromString("""{"id":88888,"userType":"обучающийся"}"""),
      )
      assertEquals(77_001L, untouched.userId)

      // ProfileRepository accepts legacy null userId caches and rejects confirmed userId mismatch.
      val api = testApi { error("No network expected") }
      val bundle = createBundle(api, signInInitialSession = false)
      bundle.authRepository.session = sessionWithId
      val legacyCache = UserProfile(role = AccountType.STUDENT, name = "Старый Кэш", userId = null)
      bundle.profileRepository.saveProfile(legacyCache)
      assertEquals(77_001L, bundle.profileRepository.cachedProfile()?.userId)

      val mismatchedProfile = UserProfile(
        role = AccountType.STUDENT,
        name = "Чужой Профиль",
        userId = 99_999L,
      )
      val rejected = runCatching {
        bundle.profileRepository.saveProfile(mismatchedProfile)
      }.exceptionOrNull()
      assertTrue(rejected is EiosSessionUnavailable)
      assertEquals("Старый Кэш", bundle.profileRepository.cachedProfile()?.name)
    }

  @Test
  fun roleRefinementPreservesCacheAndInFlightLoadWhileAccountSwitchesIsolateLateReplies() =
    runBlocking {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val api = testApi(browser = true) { request ->
        when (request.url.encodedPath) {
          EiosApi.WEB_PROFILE -> {
            started.complete(Unit)
            release.await()
            request.reply(200, BROWSER_AREA_CONFIRMED_NO_USERTYPE)
          }

          "/api/security/users/photo" ->
            request.reply(200, """{"success":true,"photoPath":null}""")

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api, browser = true, signInInitialSession = false)
      val unresolvedSession = Session(
        login = "student-refine",
        access = "access-refine",
        refresh = "refresh-refine",
        teacherName = null,
        password = "secret",
        accountType = null,
        cookies = browserCookies("access-refine", "refresh-refine"),
        userId = 77_004L,
      )
      bundle.authRepository.session = unresolvedSession
      bundle.profileRepository.saveProfile(
        UserProfile(role = null, name = "Кэш До Уточнения", userId = 77_004L),
      )

      val inFlight = async(start = CoroutineStart.UNDISPATCHED) {
        bundle.profileRepository.profile(
          previous = bundle.profileRepository.cachedProfile(),
          refreshOwnGroups = false,
          onPartFinished = {},
          forceRefresh = true,
          onPart = {},
        )
      }
      withTimeout(5_000L) { started.await() }

      // Refining null -> STUDENT in the same sessionGeneration preserves cache and in-flight load.
      val unresolvedAccount = checkNotNull(bundle.authRepository.currentAccount())
      bundle.authorizedClient.recognizeStudentIfUnresolved(unresolvedAccount)
      assertEquals(AccountType.STUDENT, bundle.profileRepository.cachedProfile()?.role)
      assertEquals("Кэш До Уточнения", bundle.profileRepository.cachedProfile()?.name)

      release.complete(Unit)
      val loaded = inFlight.await()
      assertEquals(AccountType.STUDENT, loaded.role)
      assertEquals("Иванов Иван Иванович", loaded.name)
      assertEquals("ПИ-251", loaded.study?.groupName)

      // Active student -> former student B clears cache; B -> B re-login isolates sessionGeneration.
      bundle.authRepository.session = Session(
        login = "former-student-b",
        access = "access-b",
        refresh = "refresh-b",
        teacherName = null,
        password = "secret-b",
        accountType = null,
        cookies = browserCookies("access-b", "refresh-b"),
        userId = 77_005L,
      )
      assertNull(bundle.profileRepository.cachedProfile())

      bundle.profileRepository.saveProfile(
        UserProfile(role = null, name = "Бывший Студент B", userId = 77_005L),
      )
      val prevGen = bundle.authRepository.currentAccount()?.sessionGeneration
      bundle.authRepository.session = Session(
        login = "former-student-b",
        access = "access-b-2",
        refresh = "refresh-b-2",
        teacherName = null,
        password = "secret-b",
        accountType = null,
        cookies = browserCookies("access-b-2", "refresh-b-2"),
        userId = 77_005L,
      )
      assertNotEquals(prevGen, bundle.authRepository.currentAccount()?.sessionGeneration)
      assertNull(bundle.profileRepository.cachedProfile())
    }

  @Test
  fun browserPhotoPreservesCachedPhotoOnUncertainMetadataErrorsAndReplacesOnValidJpeg() =
    runBlocking {
      val mode = AtomicInteger(0)
      val clock = FakeNetworkClock(FIXED_NOW_MILLIS)
      val coordinator = NetworkCoordinator(NetworkPolicy(), clock, jitter = { 0 })
      val jpegA = VALID_JPEG_BYTES + byteArrayOf(0x01, 0x02)
      val jpegB = VALID_JPEG_BYTES + byteArrayOf(0x03, 0x04)
      val metadataReplies = listOf(
        200 to """{"success":true,"photoPath":"private/user-photos/a.jpg"}""",
        200 to """{"success":true}""",
        200 to """{"success":true,"photoPath":null}""",
        200 to """{"success":true,"photoPath":""}""",
        200 to """{"success":true,"photoPath":123}""",
        404 to """{"message":"not found"}""",
        200 to """{"success":true,"photoPath":"private/user-photos/404.jpg"}""",
        503 to """{"message":"unavailable"}""",
        200 to """{"success":true,"photoPath":"private/user-photos/mm.jpg"}""",
        200 to """{"success":true,"photoPath":"private/user-photos/bad.png"}""",
        200 to """{"success":true,"photoPath":"private/user-photos/b.jpg"}""",
      )
      val api = testApi(browser = true, coordinator = coordinator) { request ->
        when (request.url.encodedPath) {
          EiosApi.WEB_PROFILE -> request.reply(200, BROWSER_AREA_NO_STUDY)

          "/api/security/users/photo" -> {
            val (status, body) = metadataReplies[mode.get()]
            request.reply(status, body)
          }

          "/api/storage/private/user-photos/a.jpg" ->
            Response(200, "", contentType = "image/jpeg", channel = ByteReadChannel(jpegA))

          "/api/storage/private/user-photos/404.jpg" ->
            Response(404, "not found", contentType = "text/plain")

          "/api/storage/private/user-photos/mm.jpg" -> Response(
            200,
            "",
            contentType = "image/jpeg",
            channel = ByteReadChannel(VALID_PNG_BYTES),
          )

          "/api/storage/private/user-photos/bad.png" -> Response(
            200,
            "",
            contentType = "image/png",
            channel = ByteReadChannel(VALID_PNG_BYTES + byteArrayOf(0x00, 0x01)),
          )

          "/api/storage/private/user-photos/b.jpg" ->
            Response(200, "", contentType = "image/jpeg", channel = ByteReadChannel(jpegB))

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val rejectingCorruptCodec = object : PhotoCodec {
        override suspend fun validateAndEncode(bytes: ByteArray): String {
          if (bytes.contentEquals(VALID_PNG_BYTES + byteArrayOf(0x00, 0x01))) {
            throw IOException("Corrupt PNG body")
          }
          return Base64.getEncoder().encodeToString(bytes)
        }
      }
      val bundle = createBundle(api, browser = true, photoCodec = rejectingCorruptCodec)

      // Photo loads and persists even when study fields (group/specialty) are absent.
      val initial = bundle.profileRepository.profile(
        previous = null,
        refreshOwnGroups = false,
        onPartFinished = {},
        onPart = {},
      )
      val expectedA = Base64.getEncoder().encodeToString(jpegA)
      assertNull(initial.study)
      assertEquals(expectedA, initial.photo)

      // Modes 1..9 must all fail cleanly as incomplete while preserving the valid cached photo.
      for (failureMode in 1..9) {
        mode.set(failureMode)
        clock.advanceBy(2.minutes)
        val error = runCatching {
          bundle.profileRepository.profile(
            previous = initial,
            refreshOwnGroups = false,
            onPartFinished = {},
            forceRefresh = true,
            onPart = {},
          )
        }.exceptionOrNull()
        assertTrue("Expected EiosError for mode $failureMode, got $error", error is EiosError)
        assertEquals(
          "Cached photo lost in mode $failureMode",
          expectedA,
          bundle.profileRepository.cachedProfile()?.photo,
        )
      }

      // Subsequent valid JPEG replaces the cached photo cleanly.
      mode.set(10)
      clock.advanceBy(2.minutes)
      val replaced = bundle.profileRepository.profile(
        previous = initial,
        refreshOwnGroups = false,
        onPartFinished = {},
        forceRefresh = true,
        onPart = {},
      )
      assertEquals(Base64.getEncoder().encodeToString(jpegB), replaced.photo)
      assertEquals(replaced.photo, bundle.profileRepository.cachedProfile()?.photo)
    }

  @Test
  fun concurrentPhotoDownloadsDeduplicateAndHttp403KeepsAccessDenialGuard() = runBlocking {
    val photoStarted = CompletableDeferred<Unit>()
    val releasePhoto = CompletableDeferred<Unit>()
    val fileCalls = AtomicInteger()
    val jpegBytes = VALID_JPEG_BYTES + byteArrayOf(0x05, 0x06)
    val api = testApi(browser = true) { request ->
      when (request.url.encodedPath) {
        EiosApi.WEB_PROFILE -> request.reply(200, BROWSER_AREA_CONFIRMED_NO_USERTYPE)

        "/api/security/users/photo" ->
          request.reply(200, """{"success":true,"photoPath":"private/user-photos/shared.jpg"}""")

        "/api/storage/private/user-photos/shared.jpg" -> {
          fileCalls.incrementAndGet()
          photoStarted.complete(Unit)
          releasePhoto.await()
          Response(200, "", contentType = "image/jpeg", channel = ByteReadChannel(jpegBytes))
        }

        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val bundle = createBundle(api, browser = true, photoCodec = strictImagePhotoCodec())

    coroutineScope {
      val first = async(start = CoroutineStart.UNDISPATCHED) {
        bundle.profileRepository.profile(
          previous = null,
          refreshOwnGroups = false,
          onPartFinished = {},
          forceRefresh = false,
          onPart = {},
        )
      }
      val second = async(start = CoroutineStart.UNDISPATCHED) {
        bundle.profileRepository.profile(
          previous = null,
          refreshOwnGroups = true,
          onPartFinished = {},
          forceRefresh = true,
          onPart = {},
        )
      }
      withTimeout(5_000L) { photoStarted.await() }
      releasePhoto.complete(Unit)
      val results = awaitAll(first, second)
      val expected = Base64.getEncoder().encodeToString(jpegBytes)
      assertEquals(expected, results[0].photo)
      assertEquals(expected, results[1].photo)
      assertEquals(1, fileCalls.get())
    }

    // HTTP 403 on metadata continues to stop cleanly via EiosSessionUnavailable (PROF-09 preserved).
    val forbiddenApi = testApi(browser = true) { request ->
      when (request.url.encodedPath) {
        EiosApi.WEB_PROFILE -> request.reply(200, BROWSER_AREA_CONFIRMED_NO_USERTYPE)
        "/api/security/users/photo" -> request.reply(403, """{"message":"Нет доступа"}""")
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val forbiddenBundle = createBundle(forbiddenApi, browser = true)
    val forbiddenError = runCatching {
      forbiddenBundle.profileRepository.profile(
        previous = null,
        refreshOwnGroups = false,
        onPartFinished = {},
        onPart = {},
      )
    }.exceptionOrNull()
    assertTrue(forbiddenError is EiosSessionUnavailable)
  }

  private data class TestBundle(
    val authRepository: AuthRepository,
    val authorizedClient: SessionAuthorizedClient,
    val requestGate: ScheduleRequestGate,
    val studyRepository: StudyRepository,
    val profileRepository: ProfileRepository,
    val externalScheduleRepository: ExternalScheduleRepository,
    val cacheStore: ScheduleCacheStore,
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
    val externalScheduleRepository = ExternalScheduleRepository(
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

  private fun strictImagePhotoCodec(): PhotoCodec = object : PhotoCodec {
    override suspend fun validateAndEncode(bytes: ByteArray): String {
      if (ru.schedulekemsu.app.detectPhotoImageFormat(bytes) == null) {
        throw IOException("Unsupported image header")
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

  @Test
  fun browserPhotoDownloadJoinsSharedRefreshWhenTokenExpiresBetweenMetadataAndBinary() =
    runBlocking {
      val expiredJwt = "e30.eyJleHAiOjF9.signature"
      val paths = CopyOnWriteArrayList<String>()
      val api = testApi(browser = true) { request ->
        paths += request.url.encodedPath
        when (request.url.encodedPath) {
          EiosApi.WEB_PROFILE -> request.reply(200, BROWSER_AREA_CONFIRMED_NO_USERTYPE)

          "/api/security/users/photo" -> request.reply(
            200,
            """{"success":true,"photoPath":"private/user-photos/avatar.jpg"}""",
            setCookies = listOf("accessToken=$expiredJwt; Path=/; Secure; HttpOnly"),
          )

          "/api/security/auth/refresh-token" -> request.reply(
            200,
            """{"success":true}""",
            setCookies = browserCookies("refreshed-access", "refreshed-refresh"),
          )

          "/api/storage/private/user-photos/avatar.jpg" -> {
            assertTrue(request.header("Cookie").orEmpty().contains("accessToken=refreshed-access"))
            Response(
              200,
              "",
              contentType = "image/jpeg",
              channel = ByteReadChannel(VALID_JPEG_BYTES),
            )
          }

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api, browser = true, photoCodec = strictImagePhotoCodec())
      val result = bundle.profileRepository.profile(
        previous = null,
        refreshOwnGroups = false,
        onPartFinished = {},
        onPart = {},
      )
      assertEquals(Base64.getEncoder().encodeToString(VALID_JPEG_BYTES), result.photo)
      assertEquals("refreshed-access", bundle.authRepository.session?.access)
      assertEquals(1, paths.count { it == "/api/security/auth/refresh-token" })
      assertEquals(1, paths.count { it == "/api/storage/private/user-photos/avatar.jpg" })
    }

  @Test
  fun unconfirmedBinaryPhotoUnauthorizedDoesNotTriggerRefreshAndPreservesCachedPhoto() =
    runBlocking {
      val paths = CopyOnWriteArrayList<String>()
      val api = testApi(browser = true) { request ->
        paths += request.url.encodedPath
        when (request.url.encodedPath) {
          EiosApi.WEB_PROFILE -> request.reply(200, BROWSER_AREA_CONFIRMED_NO_USERTYPE)

          "/api/security/users/photo" -> request.reply(
            200,
            """{"success":true,"photoPath":"private/user-photos/avatar.jpg"}""",
          )

          "/api/storage/private/user-photos/avatar.jpg" -> Response(401, "")

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api, browser = true, photoCodec = strictImagePhotoCodec())
      val previous = UserProfile(
        role = AccountType.STUDENT,
        name = "Иванов Иван Иванович",
        photo = "EXISTING-PHOTO",
      )
      bundle.profileRepository.saveProfile(previous)
      val error = runCatching {
        bundle.profileRepository.profile(
          previous = previous,
          refreshOwnGroups = false,
          onPartFinished = {},
          forceRefresh = true,
          onPart = {},
        )
      }.exceptionOrNull()
      assertTrue("Expected EiosError on unconfirmed binary 401, got $error", error is EiosError)
      assertEquals("EXISTING-PHOTO", bundle.profileRepository.cachedProfile()?.photo)
      assertEquals(0, paths.count { it == "/api/security/auth/refresh-token" })
      assertEquals(1, paths.count { it == "/api/storage/private/user-photos/avatar.jpg" })
    }

  @Test
  fun lateBinaryPhotoDownloadAfterLogoutIsRejectedWithoutLeakingBytes() = runBlocking {
    withTimeout(5_000L) {
      val started = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      val api = testApi(browser = true) { request ->
        when (request.url.encodedPath) {
          "/api/storage/private/user-photos/avatar.jpg" -> {
            started.complete(Unit)
            release.await()
            Response(
              200,
              "",
              contentType = "image/jpeg",
              channel = ByteReadChannel(VALID_JPEG_BYTES),
            )
          }

          "/api/security/auth/clear-tokens" -> request.reply(200, """{"success":true}""")

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val bundle = createBundle(api, browser = true, photoCodec = strictImagePhotoCodec())
      val account = checkNotNull(bundle.authRepository.currentAccount())
      val pending = async {
        runCatching {
          bundle.authorizedClient.downloadPhoto(
            expected = account,
            url = "https://example.test/api/storage/private/user-photos/avatar.jpg",
            sameOriginOnly = true,
          )
        }.exceptionOrNull()
      }
      started.await()
      bundle.authRepository.logout()
      release.complete(Unit)
      val failure = pending.await()
      assertTrue(failure is CancellationException || failure is EiosSessionUnavailable)
    }
  }

  private fun Session.copyWithUserId(id: Long): Session = Session(
    login = login,
    access = access,
    refresh = refresh,
    teacherName = teacherName,
    password = password,
    accountType = accountType,
    cookies = cookies,
    passwordRejected = passwordRejected,
    userId = id,
  )

  private companion object {
    const val FIXED_NOW_MILLIS = 1_796_363_400_000L
    val VALID_PNG_BYTES = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    val VALID_JPEG_BYTES = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
    const val STUDENT_IDENTITY_FULL =
      """{"userType":"обучающийся","lastName":"Петров",""" +
        """"firstName":"Пётр","middleName":"Петрович"}"""
    const val TEACHER_IDENTITY_FULL =
      """{"userType":"сотрудник","lastName":"Сидоров",""" +
        """"firstName":"Сергей","middleName":"Сергеевич"}"""
    const val BROWSER_STUDENT_AREA =
      """{"userInfo":{"userType":"обучающийся","lastName":"Иванов",""" +
        """"firstName":"Иван","middleName":"Иванович"}}"""
    const val BROWSER_AUTH_STUDENT_CONFIRMED =
      """{"success":true,"accessToken":"browser-access-1","refreshToken":"browser-refresh-1",""" +
        """"userInfo":{"id":77001,"login":"student-confirmed","userType":"обучающийся",""" +
        """"firstName":"Иван","lastName":"Иванов","middleName":"Иванович","blocked":0}}"""
    const val BROWSER_AUTH_2FA_STUDENT_CONFIRMED =
      """{"success":true,"accessToken":"browser-access-2fa",""" +
        """"refreshToken":"browser-refresh-2fa",""" +
        """"userInfo":{"id":77002,"login":"student-2fa","userType":"обучающийся",""" +
        """"firstName":"Иван","lastName":"Иванов","middleName":"Иванович"}}"""
    const val BROWSER_AUTH_UNKNOWN_ROLE =
      """{"success":true,"accessToken":"unknown-access","refreshToken":"unknown-refresh",""" +
        """"userInfo":{"id":77003,"login":"unknown-role-user","userType":"аспирант",""" +
        """"firstName":"Алексей","lastName":"Соколов","middleName":"Петрович"}}"""
    const val BROWSER_AREA_CONFIRMED_NO_USERTYPE =
      """{"success":true,"userInfo":{"LAST_NAME":"Иванов","FIRST_NAME":"Иван",""" +
        """"MIDDLE_NAME":"Иванович","SPEC_CODE":"09.03.03",""" +
        """"GROUP_NAME":"ПИ-251","GROUP_NAME_LIST":"ПИ-251"}}"""
    const val BROWSER_AREA_NO_STUDY =
      """{"success":true,"userInfo":{"LAST_NAME":"Соколов","FIRST_NAME":"Алексей",""" +
        """"MIDDLE_NAME":"Петрович","SPEC_CODE":null,"GROUP_NAME":null,"GROUP_NAME_LIST":null}}"""
    const val BROWSER_AREA_OMITTED_STUDY_KEYS =
      """{"success":true,"userInfo":{"LAST_NAME":"Иванов","FIRST_NAME":"Иван",""" +
        """"MIDDLE_NAME":"Иванович"}}"""
    const val BROWSER_AREA_REPLACED_GROUP =
      """{"success":true,"userInfo":{"LAST_NAME":"Иванов","FIRST_NAME":"Иван",""" +
        """"MIDDLE_NAME":"Иванович","SPEC_CODE":"09.03.03",""" +
        """"GROUP_NAME":"ПИ-252","GROUP_NAME_LIST":"ПИ-252"}}"""
    const val BROWSER_AREA_AMBIGUOUS_STRING =
      """{"success":true,"userInfo":{"LAST_NAME":"Иванов","FIRST_NAME":"Иван",""" +
        """"MIDDLE_NAME":"Иванович","GROUP_NAME":null,"GROUP_NAME_LIST":"ПИ-251, ПИ-252"}}"""
    const val BROWSER_AREA_AMBIGUOUS_ARRAY =
      """{"success":true,"userInfo":{"LAST_NAME":"Иванов","FIRST_NAME":"Иван",""" +
        """"MIDDLE_NAME":"Иванович","GROUP_NAME":null,"GROUP_NAME_LIST":["ПИ-251","ПИ-252"]}}"""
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
