package ru.schedulekemsu.app

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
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
import ru.schedulekemsu.app.data.directory.DirectoryRepository
import ru.schedulekemsu.app.data.local.AndroidPhotoCodec
import ru.schedulekemsu.app.data.network.ScheduleRequestGate
import ru.schedulekemsu.app.data.network.SessionAuthorizedClient
import ru.schedulekemsu.app.data.profile.ProfileRepository
import ru.schedulekemsu.app.data.schedule.ScheduleRepository as DomainScheduleRepository
import ru.schedulekemsu.app.data.settings.AppearanceSettings
import ru.schedulekemsu.app.data.settings.SettingsRepository
import ru.schedulekemsu.app.domain.model.AppThemeMode

@RunWith(AndroidJUnit4::class)
internal class SettingsStorageTest : EiosApiTestSupport() {
  private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
  private val subgroupPrefsFile
    get() = File(context.applicationInfo.dataDir, "shared_prefs/subgroup-preferences.xml")
  private val privateFile get() = File(context.noBackupFilesDir, "account-schedules.bin")
  private val logoutMarker get() = File(context.noBackupFilesDir, "account-logout.pending")
  private lateinit var store: LocalData

  @Before
  fun setUp() {
    store = LocalData(context)
    runBlocking { store.clearAccount() }
    context.deleteSharedPreferences("app-appearance")
  }

  @After
  fun tearDown() {
    runBlocking { store.clearAccount() }
    store.close()
    context.deleteSharedPreferences("app-appearance")
  }

  @Test
  fun logoutWipesSubgroupPreferencesFileWhilePreservingAppAppearanceTheme() = runBlocking {
    val appearance = AppearanceSettings(context)
    val bundle = createBundle(FIRST_LOGIN, appearance = appearance)

    bundle.settingsRepository.setTheme(AppThemeMode.DARK)
    val saved = bundle.settingsRepository.saveSelectedSubgroup(groupId = 42, subgroupId = 101)
    assertEquals(mapOf(42 to 101), saved)
    assertTrue(subgroupPrefsFile.exists())
    assertTrue(
      context.getSharedPreferences("subgroup-preferences", Context.MODE_PRIVATE).all.isNotEmpty(),
    )

    // SEC-03: logout must completely delete subgroup-preferences.xml (including hashed login key).
    bundle.authRepository.logout()
    assertFalse(subgroupPrefsFile.exists())
    assertTrue(
      context.getSharedPreferences("subgroup-preferences", Context.MODE_PRIVATE).all.isEmpty(),
    )
    assertFalse(privateFile.exists())

    // App-wide appearance persists across logout and component recreation.
    assertEquals(AppThemeMode.DARK, bundle.settingsRepository.theme.value)
    assertEquals(AppThemeMode.DARK, AppearanceSettings(context).theme.value)

    // Re-login under the SAME login must not restore deleted subgroup choices.
    val relogged = createBundle(FIRST_LOGIN, appearance = AppearanceSettings(context))
    assertEquals(emptyMap<Int, Int>(), relogged.settingsRepository.selectedSubgroups())
    assertEquals(AppThemeMode.DARK, relogged.settingsRepository.theme.value)
  }

  @Test
  fun interruptedLogoutAndLegacyAccountSubgroupsBehaveSafely() = runBlocking {
    val firstBundle = createBundle(FIRST_LOGIN)
    seedLegacyAccountWithSubgroupAndFavorites(FIRST_LOGIN)

    // Backward compatibility: legacy AccountSchedules.selectedSubgroups still migrates while active.
    assertEquals(mapOf(42 to 101), firstBundle.settingsRepository.selectedSubgroups())
    assertTrue(subgroupPrefsFile.exists())

    // Simulate interrupted logout: marker exists on disk when app restarts.
    check(logoutMarker.createNewFile())
    store.close()
    store = LocalData(context)

    assertNull(store.readSession())
    assertFalse(logoutMarker.exists())
    assertFalse(privateFile.exists())
    assertFalse(subgroupPrefsFile.exists())

    // Fresh login under same login has no resurrected legacy subgroups.
    val fresh = createBundle(FIRST_LOGIN)
    assertEquals(emptyMap<Int, Int>(), fresh.settingsRepository.selectedSubgroups())
  }

  @Test
  fun staleLogoutCannotWipeNewSessionSubgroupSettings() = runBlocking {
    val firstBundle = createBundle(FIRST_LOGIN)
    val staleContext = store.accountContext
    firstBundle.settingsRepository.saveSelectedSubgroup(groupId = 42, subgroupId = 101)

    firstBundle.authRepository.logout()
    assertFalse(subgroupPrefsFile.exists())

    val secondBundle = createBundle(SECOND_LOGIN)
    secondBundle.settingsRepository.saveSelectedSubgroup(groupId = 42, subgroupId = 202)

    // A stale clearAccount carrying the previous session's AccountGeneration must be rejected.
    val staleError = runCatching {
      withContext(staleContext) {
        store.clearAccount()
      }
    }.exceptionOrNull()
    assertTrue(staleError is AuthStorageUnavailable)
    assertEquals(mapOf(42 to 202), secondBundle.settingsRepository.selectedSubgroups())
    assertEquals(SECOND_LOGIN, store.readSession()?.login)
  }

  @Test
  fun concurrentClearCachedDataPreventsStaleDiskWritesAndPreservesSessionThemeSubgroupsFavorites() =
    runBlocking {
      val ownGroupsEntered = CompletableDeferred<Unit>()
      val ownGroupsRelease = CompletableDeferred<Unit>()
      val teachersEntered = CompletableDeferred<Unit>()
      val teachersRelease = CompletableDeferred<Unit>()
      val api = testApi { request ->
        when (request.url.encodedPath) {
          "/api/schedule/integration/currentGroupList" -> {
            ownGroupsEntered.complete(Unit)
            ownGroupsRelease.await()
            request.reply(200, OWN_GROUPS_JSON)
          }

          "/api/schedule/integration/teacherList" -> {
            teachersEntered.complete(Unit)
            teachersRelease.await()
            request.reply(200, """{"teacherList":[{"prepId":7,"fio":"Иванов И. И."}]}""")
          }

          else -> error("Unexpected path: ${request.url.encodedPath}")
        }
      }
      val appearance = AppearanceSettings(context)
      val bundle = createBundle(FIRST_LOGIN, api = api, appearance = appearance)
      val expectedFavorites = seedLegacyAccountWithSubgroupAndFavorites(FIRST_LOGIN)

      bundle.settingsRepository.setTheme(AppThemeMode.DARK)
      bundle.settingsRepository.saveSelectedSubgroup(groupId = 42, subgroupId = 101)
      bundle.profileRepository.saveProfile(UserProfile(AccountType.STUDENT, "Студент Тест"))
      assertNotNull(bundle.settingsRepository.cacheUsage(FIRST_LOGIN))

      // Run in-flight network writes WITHOUT caller-supplied accountContext while clearCachedData runs.
      val (ownGroupsFailure, teachersFailure) = coroutineScope {
        val ownGroupsJob = async {
          runCatching { bundle.profileRepository.loadOwnGroups() }.exceptionOrNull()
        }
        val teachersJob = async {
          runCatching { bundle.directoryRepository.catalog(Catalog.TEACHERS) }.exceptionOrNull()
        }
        ownGroupsEntered.await()
        teachersEntered.await()

        bundle.settingsRepository.clearCachedData(FIRST_LOGIN)

        ownGroupsRelease.complete(Unit)
        teachersRelease.complete(Unit)
        ownGroupsJob.await() to teachersJob.await()
      }

      assertTrue(
        "Expected stale ownGroups write rejection, got $ownGroupsFailure",
        ownGroupsFailure is CancellationException || ownGroupsFailure is EiosSessionUnavailable,
      )
      assertTrue(
        "Expected stale directory write rejection, got $teachersFailure",
        teachersFailure is CancellationException || teachersFailure is EiosSessionUnavailable,
      )

      // Disk and in-memory caches remain empty (no stale restoration after clearCachedData).
      assertTrue(store.readOwnGroups(FIRST_LOGIN).isEmpty())
      assertNull(store.readProfile(FIRST_LOGIN))
      assertTrue(store.scheduleDirectory(ScheduleKind.TEACHER).isEmpty())
      assertTrue(bundle.profileRepository.currentOwnGroups().isEmpty())

      // Session, theme, subgroups, and legacy favorites all survived clearCachedData.
      assertEquals(FIRST_LOGIN, store.readSession()?.login)
      assertEquals(AppThemeMode.DARK, bundle.settingsRepository.theme.value)
      assertEquals(mapOf(42 to 101), bundle.settingsRepository.selectedSubgroups())
      assertEquals(expectedFavorites, readDecryptedAccountSchedules()["favorites"])
    }

  private fun seedLegacyAccountWithSubgroupAndFavorites(login: String): JsonObject {
    val raw = """{
      "login":"$login",
      "selectedSubgroups":{"42":101},
      "favorites":{"items":[{"id":99,"kind":"group"}],"order":[99]}
    }"""
    val cipher = accountSchedulesCipher(Cipher.ENCRYPT_MODE)
    val encrypted = cipher.doFinal(raw.encodeToByteArray())
    privateFile.writeBytes(byteArrayOf(1, 12) + cipher.iv + encrypted)
    return Json.parseToJsonElement(raw).jsonObject.getValue("favorites").jsonObject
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

  private data class TestBundle(
    val authRepository: AuthRepository,
    val directoryRepository: DirectoryRepository,
    val profileRepository: ProfileRepository,
    val scheduleRepository: DomainScheduleRepository,
    val settingsRepository: SettingsRepository,
  )

  private suspend fun createBundle(
    login: String,
    api: EiosApi = testApi { error("No network expected") },
    appearance: AppearanceSettings = AppearanceSettings(context),
  ): TestBundle {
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
    val profileRepository = ProfileRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      authorization = authRepository.authorization,
      local = store,
      photoCodec = AndroidPhotoCodec,
    )
    val scheduleRepository = DomainScheduleRepository(
      authorizedClient = authorizedClient,
      requestGate = requestGate,
      local = store,
      loadCatalog = { catalog ->
        if (catalog == Catalog.OWN) {
          profileRepository.loadOwnGroups()
        } else {
          directoryRepository.catalog(catalog)
        }
      },
      readOwnGroups = profileRepository::currentOwnGroups,
    )
    val settingsRepository = SettingsRepository(
      authorizedClient = authorizedClient,
      appearanceStore = appearance,
      local = store,
      clearMemoryCaches = {
        directoryRepository.clearMemoryCache()
        profileRepository.clearMemoryCache()
        scheduleRepository.clearMemoryCache()
        requestGate.resetScope()
      },
    )
    authRepository.addSessionChangeListener(requestGate::onSessionChanged)
    authRepository.addSessionChangeListener(directoryRepository::onSessionChanged)
    authRepository.addSessionChangeListener(profileRepository::onSessionChanged)
    authRepository.addSessionChangeListener(scheduleRepository::onSessionChanged)
    authRepository.session = session
    return TestBundle(
      authRepository = authRepository,
      directoryRepository = directoryRepository,
      profileRepository = profileRepository,
      scheduleRepository = scheduleRepository,
      settingsRepository = settingsRepository,
    )
  }

  private companion object {
    const val FIRST_LOGIN = "sec03-student-a"
    const val SECOND_LOGIN = "sec03-student-b"
    const val OWN_GROUPS_JSON =
      """{"success":true,"currentGroupList":[{"groupId":42,"groupName":"ПИ-251",""" +
        """"facultyId":5,"facultyName":"ИЦ","studyYear":2,"semesterId":101}]}"""
  }
}
