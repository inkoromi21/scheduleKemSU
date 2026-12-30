package ru.schedulekemsu.app

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.time.Duration.Companion.hours
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.cache.ScheduleCacheStore
import ru.schedulekemsu.app.data.study.StudyRepository

@RunWith(AndroidJUnit4::class)
internal class ProfileStorageConcurrencyTest : EiosApiTestSupport() {
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private lateinit var store: LocalData

  @Before
  fun setUp() {
    store = LocalData(context)
    runBlocking { store.clearAccount() }
  }

  @After
  fun tearDown() {
    runBlocking { store.clearAccount() }
  }

  @Test
  fun concurrentProfileOwnGroupsAndScheduleWritesPreserveAllAccountData() = runBlocking {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS_JSON)
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val session = Session(
      login = "student-conc",
      access = "access-1",
      refresh = "refresh-1",
      teacherName = null,
      password = "password-1",
      accountType = AccountType.STUDENT,
    )
    store.saveSession(session)

    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(manager, clearAccountStorage = store::clearAccount)
    val authorizedClient = SessionAuthorizedClient(manager)
    val requestGate = ScheduleRequestGate(authorizedClient)
    val cacheStore = ScheduleCacheStore(authorizedClient, store)
    val studyRepository = StudyRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      local = store,
    )
    val profileRepository = ProfileRepository(
      authorizedClient = authorizedClient,
      studyRepository = studyRepository,
      authorization = authRepository.authorization,
      local = store,
      photoCodec = AndroidPhotoCodec,
    )
    authRepository.addSessionChangeListener(requestGate::onSessionChanged)
    authRepository.addSessionChangeListener(studyRepository::onSessionChanged)
    authRepository.addSessionChangeListener(profileRepository::onSessionChanged)
    authRepository.addSessionChangeListener(cacheStore::onSessionChanged)
    authRepository.session = session

    val table = TimeTable(
      choice = Choice(42, "ПИ-251", ScheduleKind.GROUP),
      body = Json.decodeFromString<JsonObject>(GROUP_JSON),
      week = Week.ODD,
      personal = true,
      receivedAt = 1_796_363_400_000L,
    )
    val validPng = createTinyPng()
    val encodedPhoto = AndroidPhotoCodec.validateAndEncode(validPng)
    val profile = UserProfile(
      role = AccountType.STUDENT,
      name = "Синтетический Студент",
      photo = encodedPhoto,
    )

    val writes = listOf(
      async(Dispatchers.IO) {
        withContext(store.accountContext) {
          profileRepository.saveProfile(profile)
        }
      },
      async(Dispatchers.IO) {
        withContext(store.accountContext) {
          studyRepository.loadOwnGroups()
        }
      },
      async(Dispatchers.IO) {
        withContext(store.accountContext) {
          cacheStore.saveSchedules(listOf(table))
        }
      },
    )
    writes.awaitAll()

    // Every repository's write must survive inside account-schedules.bin without overwriting others.
    val storedProfile = store.readProfile(session.login)
    val storedGroups = store.readOwnGroups(session.login)
    val storedSchedules = store.readSchedules(session.login)
    assertEquals(profile, storedProfile)
    assertEquals(1, storedGroups.size)
    assertEquals(42, storedGroups.single().id)
    assertEquals(1, storedSchedules.size)
    assertEquals(42, storedSchedules.single().choice.id)

    // Subsequent profile update preserves schedules, and schedule update preserves profile.
    val updatedProfile = profile.copy(name = "Обновлённое Имя")
    withContext(store.accountContext) {
      profileRepository.saveProfile(updatedProfile)
    }
    assertEquals(1, store.readSchedules(session.login).size)

    withContext(store.accountContext) {
      cacheStore.saveSchedules(listOf(table))
    }
    assertEquals(updatedProfile, store.readProfile(session.login))

    // Logout clears both disk storage and in-memory ProfileRepository state cleanly.
    authRepository.logout()
    assertNull(profileRepository.cachedProfile())
    assertTrue(studyRepository.currentOwnGroups().isEmpty())
    assertNull(store.readSession())
    assertTrue(
      runCatching { store.readProfile(session.login) }.exceptionOrNull() is AuthStorageUnavailable,
    )
    assertTrue(
      runCatching {
        store.readSchedules(session.login)
      }.exceptionOrNull() is AuthStorageUnavailable,
    )
    assertNotNull(encodedPhoto)
  }

  @Test
  fun localProfileTtlAndAndroidPhotoCodecValidationWorkOnDevice() = runBlocking {
    var nowMillis = 1_796_363_400_000L
    val clock = object : NetworkClock {
      override val monotonic: TimeSource = TimeSource.Monotonic

      override fun epochMillis(): Long = nowMillis
    }
    val api = testApi { error("No network expected") }
    val session = Session(
      login = "student-ttl",
      access = "access-1",
      refresh = "refresh-1",
      teacherName = null,
      password = "password-1",
      accountType = AccountType.STUDENT,
    )
    store.saveSession(session)

    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(manager, clearAccountStorage = store::clearAccount)
    val authorizedClient = SessionAuthorizedClient(manager)
    val requestGate = ScheduleRequestGate(authorizedClient, clock = clock)
    val studyRepository = StudyRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      local = store,
    )
    val profileRepository = ProfileRepository(
      authorizedClient = authorizedClient,
      studyRepository = studyRepository,
      authorization = authRepository.authorization,
      local = store,
      policy = NetworkPolicy(profileSyncInterval = 24.hours),
      clock = clock,
      photoCodec = AndroidPhotoCodec,
    )
    authRepository.session = session

    val invalidDecode = runCatching {
      AndroidPhotoCodec.validateAndEncode("not-an-image".encodeToByteArray())
    }.exceptionOrNull()
    assertTrue(invalidDecode is IOException)

    val profile = UserProfile(role = AccountType.STUDENT, name = "Локальный Профиль")
    withContext(store.accountContext) {
      profileRepository.saveProfile(profile)
      store.markProfileUpdated(session.login, clock.epochMillis())
    }

    val freshCache = withContext(store.accountContext) { profileRepository.profileCache() }
    assertEquals(profile, freshCache?.profile)
    assertTrue(freshCache?.isFresh == true)

    nowMillis += 25.hours.inWholeMilliseconds
    val staleCache = withContext(store.accountContext) { profileRepository.profileCache() }
    assertEquals(profile, staleCache?.profile)
    assertFalse(staleCache?.isFresh == true)
  }

  @Test
  fun localDataPreservesCourseAndRestoresFormerStudentAcrossRestartAndAccountSwitch() =
    runBlocking {
      val activeSession = Session(
        login = "student-active-switch",
        access = "access-active",
        refresh = "refresh-active",
        teacherName = null,
        password = "password-active",
        accountType = AccountType.STUDENT,
        userId = 71_001L,
      )
      store.saveSession(activeSession)
      withContext(store.accountContext) {
        store.saveOwnGroups(
          activeSession.login,
          listOf(
            OwnGroup(
              id = 42,
              name = "ПИ-251",
              instituteId = 5,
              instituteName = "ИЦ",
              studyYear = 2,
              semesterId = 101,
            ),
          ),
        )
        store.saveProfile(
          activeSession.login,
          UserProfile(
            role = AccountType.STUDENT,
            name = "Действующий Студент",
            userId = 71_001L,
            study = ProfileStudySummary(
              groupName = "ПИ-251",
              groupListState = GroupListState.SINGLE,
              rawGroupList = "ПИ-251",
              specialtyCode = "09.03.03",
            ),
          ),
        )
      }

      val activeStudies = withContext(store.accountContext) {
        store.readProfileStudies(activeSession.login)
      }
      assertEquals(1, activeStudies.size)
      assertEquals(2, activeStudies.single().course)
      assertEquals(42, activeStudies.single().serverGroupId)

      // Switching from active student to former student clears previous account data cleanly.
      store.clearAccount()
      val formerSession = Session(
        login = "former-student-restart",
        access = "access-former",
        refresh = "refresh-former",
        teacherName = null,
        password = "password-former",
        accountType = null,
        userId = 71_002L,
      )
      val formerProfile = UserProfile(
        role = null,
        name = "Синтетический Бывший Студент",
        userId = 71_002L,
        study = ProfileStudySummary(
          groupName = null,
          groupListState = GroupListState.ABSENT,
          specialtyCode = "09.03.03",
        ),
      )
      store.saveSession(formerSession)
      withContext(store.accountContext) {
        store.saveProfile(formerSession.login, formerProfile)
      }

      // Simulate process restart with a fresh LocalData instance.
      val restarted = LocalData(context)
      val restoredSession = restarted.readSession()
      assertNotNull(restoredSession)
      assertEquals("former-student-restart", restoredSession?.login)
      assertNull(restoredSession?.role)
      assertEquals(71_002L, restoredSession?.userId)

      val restoredProfile = withContext(restarted.accountContext) {
        restarted.readProfile("former-student-restart")
      }
      assertEquals(formerProfile, restoredProfile)
      val restoredStudies = withContext(restarted.accountContext) {
        restarted.readProfileStudies("former-student-restart")
      }
      assertTrue(restoredStudies.isEmpty())
      val leakedPrevious = runCatching {
        withContext(restarted.accountContext) { restarted.readProfile(activeSession.login) }
      }.exceptionOrNull()
      assertTrue(leakedPrevious is AuthStorageUnavailable)
    }

  private fun createTinyPng(): ByteArray {
    val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
    val output = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
    bitmap.recycle()
    return output.toByteArray()
  }

  private companion object {
    const val OWN_GROUPS_JSON =
      """{"success":true,"currentGroupList":[{"groupId":42,"groupName":"ПИ-251",""" +
        """"facultyId":5,"facultyName":"ИЦ","studyYear":2,"semesterId":101}]}"""
    const val GROUP_JSON =
      """{"success":true,"result":{""" +
        """"WeekList":[{"DayNum":1,"DayName":"Понедельник"}],""" +
        """"CoupleList":[{"Num":1,"Description":"08:30–10:00"}],""" +
        """"Table":{"weekDay1":{"coupleAll1":[{"DiscName":"Математика","AuditoryName":"105"}],""" +
        """"coupleOdd1":[],"coupleEven1":[]}}}}"""
  }
}
