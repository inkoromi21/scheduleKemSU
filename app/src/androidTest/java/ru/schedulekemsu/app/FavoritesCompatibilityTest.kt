package ru.schedulekemsu.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.schedulekemsu.app.ScheduleRepository as LegacyScheduleRepository
import ru.schedulekemsu.app.data.auth.AuthRepository
import ru.schedulekemsu.app.data.auth.LocalSessionRestorer
import ru.schedulekemsu.app.data.calendar.AcademicCalendarRepository
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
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

@RunWith(AndroidJUnit4::class)
internal class FavoritesCompatibilityTest : EiosApiTestSupport() {
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private val privateFile get() = File(context.noBackupFilesDir, "account-schedules.bin")
  private lateinit var store: LocalData

  @Before
  fun setUp() {
    store = LocalData(context)
    runBlocking { store.clearAccount() }
  }

  @After
  fun tearDown() {
    runBlocking { store.clearAccount() }
    store.close()
  }

  @Test
  fun repositoryWritesAndCacheClearPreserveNestedFavoritesAndElementOrder() = runBlocking {
    val bundle = createBundle(FIRST_LOGIN)
    val expectedFavorites = seedLegacyFavorites(FIRST_LOGIN)

    val profile = UserProfile(role = AccountType.STUDENT, name = "Синтетический Профиль")
    withContext(store.accountContext) {
      bundle.profileRepository.saveProfile(profile)
      store.markProfileUpdated(FIRST_LOGIN, FIXED_TIMESTAMP)
    }
    assertFavoritesIntact(expectedFavorites)

    withContext(store.accountContext) {
      bundle.studyRepository.loadOwnGroups()
    }
    assertFavoritesIntact(expectedFavorites)

    withContext(store.accountContext) {
      bundle.cacheStore.saveSchedules(listOf(personalTable(week = 1)))
    }
    assertFavoritesIntact(expectedFavorites)

    withContext(store.accountContext) {
      bundle.facade.clearCachedData(FIRST_LOGIN)
    }
    val afterClear = readDecryptedAccountSchedules()
    assertEquals(expectedFavorites, afterClear["favorites"])
    assertEquals(expectedFavorites.toString(), afterClear["favorites"].toString())
    assertTrue(store.readSchedules(FIRST_LOGIN).isEmpty())
    assertTrue(store.readOwnGroups(FIRST_LOGIN).isEmpty())
    assertEquals(null, store.readProfile(FIRST_LOGIN))
  }

  @Test
  fun concurrentRepositoryMutationsPreserveFavoritesAndAllAccountFields() = runBlocking {
    val bundle = createBundle(FIRST_LOGIN)
    val expectedFavorites = seedLegacyFavorites(FIRST_LOGIN)
    val profile = UserProfile(role = AccountType.STUDENT, name = "Параллельный Профиль")

    val writes = listOf(
      async(Dispatchers.IO) {
        withContext(store.accountContext) {
          bundle.profileRepository.saveProfile(profile)
        }
      },
      async(Dispatchers.IO) {
        withContext(store.accountContext) {
          store.markProfileUpdated(FIRST_LOGIN, FIXED_TIMESTAMP)
        }
      },
      async(Dispatchers.IO) {
        withContext(store.accountContext) {
          bundle.studyRepository.loadOwnGroups()
        }
      },
      async(Dispatchers.IO) {
        withContext(store.accountContext) {
          bundle.cacheStore.saveSchedules(listOf(personalTable(week = 1)))
        }
      },
      async(Dispatchers.IO) {
        withContext(store.accountContext) {
          bundle.cacheStore.saveSchedules(listOf(personalTable(week = 2)))
        }
      },
    )
    writes.awaitAll()

    assertFavoritesIntact(expectedFavorites)
    assertEquals(profile, store.readProfile(FIRST_LOGIN))
    assertEquals(FIXED_TIMESTAMP, store.readProfileUpdatedAt(FIRST_LOGIN))
    assertEquals(listOf(42), store.readOwnGroups(FIRST_LOGIN).map(OwnGroup::id))
    assertEquals(setOf(1, 2), store.readSchedules(FIRST_LOGIN).single().weekTables.keys)
  }

  @Test
  fun logoutRemovesFavoritesAndPreventsCrossAccountLeak() = runBlocking {
    val firstBundle = createBundle(FIRST_LOGIN)
    val seeded = seedLegacyFavorites(FIRST_LOGIN)
    assertFavoritesIntact(seeded)

    firstBundle.authRepository.logout()
    assertFalse(privateFile.exists())

    // Switching to another account must never inherit legacy favorites from the previous account.
    val secondBundle = createBundle(SECOND_LOGIN)
    withContext(store.accountContext) {
      secondBundle.profileRepository.saveProfile(
        UserProfile(role = AccountType.STUDENT, name = "Второй Аккаунт"),
      )
      secondBundle.cacheStore.saveSchedules(listOf(personalTable(week = 1)))
    }
    assertFalse("favorites" in readDecryptedAccountSchedules())

    // Re-logging in under the original login after logout must start cleanly without old favorites.
    secondBundle.authRepository.logout()
    assertFalse(privateFile.exists())

    val returnedBundle = createBundle(FIRST_LOGIN)
    withContext(store.accountContext) {
      returnedBundle.profileRepository.saveProfile(
        UserProfile(role = AccountType.STUDENT, name = "Повторный Вход"),
      )
    }
    assertFalse("favorites" in readDecryptedAccountSchedules())
  }

  private fun assertFavoritesIntact(expected: JsonElement) {
    val actual = readDecryptedAccountSchedules()["favorites"]
    assertEquals(expected, actual)
    assertEquals(expected.toString(), actual.toString())
  }

  private fun seedLegacyFavorites(login: String): JsonElement {
    val raw = """{
      "login":"$login",
      "selectedSubgroups":{"42":101},
      "favorites":[
        {
          "id":99,
          "name":"ГР-99",
          "kind":"group",
          "customRank":3,
          "meta":{"pinned":true,"order":[3,1,2],"note":null,"nested":{"tag":"zeta"}}
        },
        {
          "id":11,
          "name":"Преподаватель Омега",
          "kind":"teacher",
          "extraFlags":["z","a",null],
          "active":false
        },
        {
          "id":42,
          "name":"Ауд. 210",
          "kind":"room",
          "unknownNumber":12.5
        }
      ]
    }"""
    val cipher = accountSchedulesCipher(Cipher.ENCRYPT_MODE)
    val encrypted = cipher.doFinal(raw.encodeToByteArray())
    privateFile.writeBytes(byteArrayOf(1, 12) + cipher.iv + encrypted)
    return Json.parseToJsonElement(raw).jsonObject.getValue("favorites")
  }

  private fun readDecryptedAccountSchedules(): JsonObject {
    val bytes = privateFile.readBytes()
    val cipher = accountSchedulesCipher(Cipher.DECRYPT_MODE, bytes)
    val plain = cipher.doFinal(bytes, 14, bytes.size - 14)
    return Json.parseToJsonElement(plain.decodeToString()).jsonObject
  }

  private fun accountSchedulesCipher(mode: Int, bytes: ByteArray? = null): Cipher {
    val key = KeyStore.getInstance("AndroidKeyStore")
      .apply { load(null) }
      .getKey("eios-session-v2", null)
    return Cipher.getInstance("AES/GCM/NoPadding").apply {
      if (bytes == null) {
        init(mode, key)
      } else {
        init(mode, key, GCMParameterSpec(128, bytes, 2, 12))
      }
      updateAAD("account-schedules:v1".encodeToByteArray())
    }
  }

  private fun personalTable(week: Int): TimeTable = ScheduleSnapshot(
    id = 42,
    name = "ПИ-251",
    kind = ScheduleKind.GROUP,
    week = if (week % 2 == 1) Week.ODD else Week.EVEN,
    body = Json.decodeFromString<JsonObject>(GROUP_JSON),
    savedAt = "2027-07-05T10:00:00.000",
    personal = true,
    referenceDay = REFERENCE_MONDAY,
    referenceWeek = 1,
    semesterWeeks = listOf(1, 2),
    weekIds = mapOf(1 to 201, 2 to 202),
    sourceWeekId = 200 + week,
    semesterId = 101,
    receivedAt = FIXED_TIMESTAMP,
    firstDay = REFERENCE_MONDAY,
    lastDay = REFERENCE_MONDAY + 13,
  ).table()

  private data class TestBundle(
    val authRepository: AuthRepository,
    val studyRepository: StudyRepository,
    val profileRepository: ProfileRepository,
    val cacheStore: ScheduleCacheStore,
    val facade: LegacyScheduleRepository,
  )

  private suspend fun createBundle(login: String): TestBundle {
    val api = testApi { request ->
      when (request.url.encodedPath) {
        "/api/schedule/integration/currentGroupList" -> request.reply(200, OWN_GROUPS_JSON)
        else -> error("Unexpected path: ${request.url.encodedPath}")
      }
    }
    val session = Session(
      login = login,
      access = "access-$login",
      refresh = "refresh-$login",
      teacherName = null,
      password = "password-$login",
      accountType = AccountType.STUDENT,
    )
    store.saveSession(session)

    val manager = EiosSessionManager(api) {}
    val authRepository = AuthRepository(manager, clearAccountStorage = store::clearAccount)
    val authorizedClient = SessionAuthorizedClient(manager)
    val requestGate = ScheduleRequestGate(authorizedClient)
    val directoryRepository = DirectoryRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      authorization = authRepository.authorization,
      directoryPause = api::paused,
      local = store,
    )
    val cacheStore = ScheduleCacheStore(authorizedClient, store)
    val calendarRepository = AcademicCalendarRepository(
      authorizedClient,
      requestGate,
      cacheStore,
    )
    val studyRepository = StudyRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      local = store,
      onSemesterChanged = calendarRepository::invalidateSemesterCalendar,
    )
    val profileRepository = ProfileRepository(
      authorizedClient = authorizedClient,
      studyRepository = studyRepository,
      authorization = authRepository.authorization,
      local = store,
      photoCodec = AndroidPhotoCodec,
    )
    val tableLoader = ScheduleTableLoader(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      calendarRepository = calendarRepository,
      studyRepository = studyRepository,
      isPersonal = cacheStore::isPersonal,
    )
    val semesterSynchronizer = SemesterSynchronizer(
      requestGate = requestGate,
      cacheStore = cacheStore,
      calendarRepository = calendarRepository,
      tableLoader = tableLoader,
    )
    val ownScheduleRepository = OwnScheduleRepository(
      authorizedClient = authorizedClient,
      studyRepository = studyRepository,
      directoryRepository = directoryRepository,
      requestGate = requestGate,
      cacheStore = cacheStore,
      tableLoader = tableLoader,
      semesterSynchronizer = semesterSynchronizer,
    )
    val externalScheduleRepository = ExternalScheduleRepository(
      requestGate = requestGate,
      cacheStore = cacheStore,
      tableLoader = tableLoader,
      semesterSynchronizer = semesterSynchronizer,
    )
    val settingsRepository = SettingsRepository(
      cacheStore = cacheStore,
      authorizedClient = authorizedClient,
      local = store,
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
    authRepository.session = session
    return TestBundle(
      authRepository = authRepository,
      studyRepository = studyRepository,
      profileRepository = profileRepository,
      cacheStore = cacheStore,
      facade = facade,
    )
  }

  private companion object {
    const val FIRST_LOGIN = "fixture-fav-a"
    const val SECOND_LOGIN = "fixture-fav-b"
    const val FIXED_TIMESTAMP = 1_796_363_400_000L
    const val REFERENCE_MONDAY = 20_997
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
