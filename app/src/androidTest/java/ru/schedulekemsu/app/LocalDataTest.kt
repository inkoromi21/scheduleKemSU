package ru.schedulekemsu.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import ru.schedulekemsu.app.data.settings.AppearanceSettings
import ru.schedulekemsu.app.domain.model.AppThemeMode
import java.io.File
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

internal class LocalDataTest : StorageFixture() {
    private val first = "fixture-a"
    private val second = "fixture-b"
    private val privateFile get() = File(context.noBackupFilesDir, "account-schedules.bin")
    private val profile = UserProfile(AccountType.STUDENT, "Профиль A")
    private val own = OwnGroup(11, group.name, 1, "Институт Альфа", null, 2)

    private suspend fun login(store: LocalData, name: String = first) {
        store.saveSession(Session(name, null, null, null, accountType = AccountType.STUDENT))
    }

    private fun personal(subject: String = "Практика, п/г 3", time: Long = 100, week: Int = 1): TimeTable {
        val body = Json.parseToJsonElement("""
            {"result":{"WeekList":[{"DayNum":1,"DayName":"Пн"},{"DayNum":2,"DayName":"Вт"}],
            "CoupleList":[{"Num":1,"Description":"08:00–09:35"}],
            "Table":{"weekDay1":{"coupleAll1":[{"DiscName":"$subject"},{"DiscName":"Общее"}]},"weekDay2":{}}}}
        """).jsonObject
        return ScheduleSnapshot(11, group.name, ScheduleKind.GROUP, Week.ODD, body,
            "2027-07-05T10:00:00.000", personal = true, referenceDay = MONDAY, referenceWeek = 1,
            semesterWeeks = listOf(1,2,3,4), weekIds = mapOf(1 to 201,2 to 202,3 to 203,4 to 204),
            sourceWeekId = 200 + week, semesterId = 2, receivedAt = time,
            firstDay = MONDAY, lastDay = MONDAY + 27).table()
    }

    private fun browserPersonal(): TimeTable {
        val body = Json.parseToJsonElement("""
            {"success":true,"groupName":"${group.name}","weekTypeList":[],
             "weekDayList":[{"DayNum":1,"DayName":"Понедельник"},{"DayNum":2,"DayName":"Вторник"}],
             "coupleList":[{"Num":1,"Description":"08:30–10:00"},{"Num":2,"Description":"10:10–11:40"}],
             "table":[
               [{"coupleAll":[
                    {"DiscName":"Программирование (п/г 1)","PrepName":"Иванов","AuditoryName":"201",
                     "lessonType":"Практика","minWeekNum":2,"maxWeekNum":15},
                    {"DiscName":"Программирование (п/г 2)","PrepName":"Петров","AuditoryName":"202",
                     "lessonType":"Практика","minWeekNum":4,"maxWeekNum":6}
                ],"coupleEven":[{"DiscName":"Физика","PrepName":"Сидоров","AuditoryName":"301",
                    "lessonType":"Лекция","minWeekNum":2,"maxWeekNum":10}],"coupleOdd":[]},
                {"coupleAll":[],"coupleEven":[],"coupleOdd":[]}],
               [{"coupleAll":[],"coupleEven":[],"coupleOdd":[]},
                {"coupleAll":[],"coupleEven":[],"coupleOdd":[{"DiscName":"История","PrepName":"Орлов",
                    "AuditoryName":"105","lessonType":"Семинар","minWeekNum":1,"maxWeekNum":15}]}]
             ]}
        """).jsonObject
        return ScheduleSnapshot(
            11, group.name, ScheduleKind.GROUP, Week.ODD, body,
            "2027-07-05T10:00:00.000", personal = true,
            referenceDay = MONDAY, referenceWeek = 3, receivedAt = 700,
            firstDay = MONDAY, lastDay = MONDAY + 6, storedPeriodKey = "browser:$MONDAY"
        ).table()
    }

  private suspend fun restoreOffline(store: LocalData = accountStore()): RestoredLocalData {
    val api = EiosApi("test", "test", "https://offline.invalid/".toHttpUrl(), isOffline = { true })
    return try {
      val graph = scheduleRepositoryTestGraph(
        api,
        local = store,
        restoreStoredSession = store::readSession,
      )
      requireNotNull(graph.localSessionRestorer.restoreLocalData())
    } finally {
      api.close()
    }
  }

    @Test fun offlineRestartRestoresFreshPrivateSlicesProfileAndCalendar(): Unit = runBlocking {
        createV7(context.getDatabasePath(UNIVERSITY_SCHEDULE_DB))
        val store = accountStore()
        login(store)
        store.saveOwnGroups(first, listOf(own))
        store.saveProfile(first, profile)
        store.saveSchedules(first, listOf(personal(time = 500), personal("Неделя 2", 300, 2)))
        store.saveSchedules(first, listOf(personal("Старое", 400)))
        store.setSelectedSubgroup(first, group.id, Int.MIN_VALUE + 3)
        closeStores()
        val restored = restoreOffline()
    assertEquals(first, restored.account.login)
        assertEquals(profile, restored.profile)
        assertEquals(PERIOD, restored.academicPeriod!!.key)
        assertEquals(Week.EVEN, restored.observedWeeks[MONDAY + 7]!!.parity)
        assertEquals(Int.MIN_VALUE + 3, restored.selectedSubgroups[group.id])
        val table = restored.schedules.single()
        assertTrue(table.snapshot.personal)
        assertEquals(500L, table.snapshot.receivedAt)
        assertEquals(personal().snapshot.body, table.snapshot.body)
        assertEquals("Практика, п/г 3", table.lessonsOn(MONDAY)!!.first().subject)
        assertEquals("Неделя 2", table.lessonsOn(MONDAY + 7)!!.first().subject)
        assertTrue(table.lessonsOn(MONDAY + 1)!!.isEmpty())
        assertNull(table.lessonsOn(MONDAY + 14))
        assertEquals("Левая", table.subgroupNamesById[101])
        assertEquals("Подгруппа 3", table.subgroupNamesById[Int.MIN_VALUE + 3])
        assertEquals(listOf(own), accountStore().readOwnGroups(first))
    }

    @Test fun offlineRestartRestoresBrowserMatrixAndCalendarAnchor(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        store.saveSchedules(first, listOf(browserPersonal()))
        closeStores()
        val restored = restoreOffline()
        val table = restored.schedules.single()
        assertTrue(table.snapshot.personal)
        assertEquals("browser:$MONDAY", table.snapshot.storedPeriodKey)
        assertEquals("browser:$MONDAY", table.snapshot.periodKey)
        assertEquals(MONDAY, table.snapshot.referenceDay)
        assertEquals(3, table.snapshot.referenceWeek)
        assertEquals(Week.ODD, table.snapshot.week)
        assertEquals(MONDAY, table.snapshot.firstDay)
        assertEquals(MONDAY + 6, table.snapshot.lastDay)
        assertTrue(table.snapshot.semesterWeeks.isEmpty())
        assertEquals(browserPersonal().snapshot.body, table.snapshot.body)
        assertEquals(listOf(Week.BOTH, Week.BOTH, Week.EVEN, Week.ODD),
            table.days.flatMap { it.lessons }.map { it.week })
    assertEquals(
      listOf(
        WeekRange.Bounded(2, 15),
        WeekRange.Bounded(4, 6),
        WeekRange.Bounded(2, 10),
        WeekRange.Bounded(1, 15),
      ),
      table.days.flatMap { it.lessons }.map { it.weeks },
    )
        assertEquals(listOf("Программирование (п/г 1)"),
            table.lessonsOn(MONDAY)!!.map { it.subject })
        assertEquals(listOf("История"), table.lessonsOn(MONDAY + 1)!!.map { it.subject })
        assertNull(table.lessonsOn(MONDAY + 7))
        assertEquals(ObservedAcademicWeek(MONDAY, 3, Week.ODD),
            table.academicWeekOn(MONDAY, null, emptyMap()))
    }

    @Test fun mixedWriteKeepsPrivateAndSharedVersionsSeparate(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        val shared = personal("Общий вариант").snapshot.copy(personal = false).table()
        store.saveSchedules(first, listOf(personal("Личный вариант"), shared))
        closeStores()
        val fresh = accountStore()
        assertEquals("Личный вариант", fresh.readSchedules(first).single().days.first().lessons.first().subject)
        assertEquals("Общий вариант", fresh.universitySchedule(group)!!.days.first().lessons.first().subject)
        assertTrue(runCatching { fresh.readSchedules(second) }.exceptionOrNull() is AuthStorageUnavailable)
        closeStores()
        val path = context.getDatabasePath(UNIVERSITY_SCHEDULE_DB).path
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals("0", db.scalar("SELECT count(*) FROM lesson WHERE subject='Личный вариант'"))
        }
    }

    @Test fun logoutAndReloginRetainOnlyPerLoginChoicesAndSharedData(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        store.saveSchedules(first, listOf(personal()))
        store.saveProfile(first, profile)
        store.saveOwnGroups(first, listOf(own))
        store.setSelectedSubgroup(first, 11, 101)
        store.markDirectoryUpdated(Catalog.GROUPS, 1010)
        store.clearAccount()
        closeStores()
        val other = accountStore()
        assertNull(other.readSession())
        assertFalse(privateFile.exists())
        assertFalse(File(context.noBackupFilesDir, "account-logout.pending").exists())
        login(other, second)
        assertTrue(other.readSchedules(second).isEmpty())
        assertTrue(other.readOwnGroups(second).isEmpty())
        assertNull(other.readProfile(second))
        assertTrue(other.selectedSubgroups(second).isEmpty())
        assertEquals(1010L, other.directoryUpdatedAt(Catalog.GROUPS))
        other.setSelectedSubgroup(second, 11, 102)
        other.clearAccount()
        login(other)
    assertTrue(other.selectedSubgroups(first).isEmpty())
        assertTrue(other.readSchedules(first).isEmpty())
    }

    @Test fun clearCachePreservesSessionSelectionAppearanceAndLimits(): Unit = runBlocking {
        createV7(context.getDatabasePath(UNIVERSITY_SCHEDULE_DB))
        val store = accountStore()
        login(store)
        store.saveSchedules(first, listOf(personal()))
        store.saveOwnGroups(first, listOf(own))
        store.saveProfile(first, profile.copy(photo = "AQID"))
        store.setSelectedSubgroup(first, 11, 101)
        val limit = SavedLimit(4102444800000L, 3, 429)
        PreferencesLimitStore(context).save(NetworkTarget.API, limit)
        AppearanceSettings(context).setTheme(AppThemeMode.DARK)
        val temporary = File(context.cacheDir, "storage-test.tmp").apply { writeText("temporary") }
        val usage = store.cacheUsage(first)
        assertEquals(3L, usage.photos)
        assertEquals(usage.shared + usage.personal + usage.temporary, usage.total)
        store.clearCachedData(first)
        closeStores()
        val cleared = accountStore()
        assertEquals(first, cleared.readSession()!!.login)
        assertTrue(cleared.readSchedules(first).isEmpty())
        assertTrue(cleared.readOwnGroups(first).isEmpty())
        assertNull(cleared.readProfile(first))
        assertNull(cleared.universitySchedule(group))
        assertNull(cleared.activeAcademicPeriod())
        assertFalse(temporary.exists())
        assertEquals(mapOf(11 to 101), cleared.selectedSubgroups(first))
        assertEquals(AppThemeMode.DARK, AppearanceSettings(context).theme.value)
        assertEquals(limit, PreferencesLimitStore(context).load(NetworkTarget.API))
    }

    @Test fun pendingLogoutIsFinishedBeforeReadingSession(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        store.saveSchedules(first, listOf(personal()))
        val marker = File(context.noBackupFilesDir, "account-logout.pending")
        check(marker.createNewFile())
        closeStores()
        assertNull(accountStore().readSession())
        assertFalse(marker.exists())
        assertFalse(privateFile.exists())
        assertFalse(File(context.noBackupFilesDir, "eios-session.bin").exists())
    }

    @Test fun lateProfileAndSelectionAreRejectedAfterLogout(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        store.clearAccount()
        assertTrue(runCatching { store.saveProfile(first, profile) }.exceptionOrNull() is AuthStorageUnavailable)
        assertTrue(runCatching { store.setSelectedSubgroup(first, 11, 101) }.exceptionOrNull() is AuthStorageUnavailable)
        assertFalse(privateFile.exists())
        assertTrue(store.selectedSubgroups(first).isEmpty())
    }

    @Test fun staleWriterCannotOverwriteExistingSecondAccountFile(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        store.clearAccount()
        login(store, second)
        store.saveSchedules(second, listOf(personal("Версия B")))
        val before = privateFile.readBytes()
        assertTrue(runCatching { store.saveSchedules(first, listOf(personal())) }
            .exceptionOrNull() is AuthStorageUnavailable)
        assertArrayEquals(before, privateFile.readBytes())
        assertEquals("Версия B", store.readSchedules(second).single().lessonsOn(MONDAY)!!.first().subject)
    }

    @Test fun personalDataSurvivesUnavailableSharedSchedule(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        store.saveSchedules(first, listOf(personal()))
        store.saveProfile(first, profile)
        closeStores()
        database().writableDatabase.execSQL("DROP TABLE schedule_lesson")
        closeStores()
        val restored = restoreOffline()
        assertEquals(profile, restored.profile)
        assertEquals(personal().days, restored.schedules.single().days)
    }

    @Test fun legacySnapshotsRemainPrivateAndImportOnlyOnce(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        val old = personal().snapshot.copy(personal = false)
        val prefs = context.getSharedPreferences("schedule", Context.MODE_PRIVATE)
        check(prefs.edit().putString("schedule:$first", Json.encodeToString(listOf(old))).commit())
        assertEquals(old, store.readSchedules(first).single().snapshot)
        closeStores()
        val reopened = accountStore()
        assertEquals(old, reopened.readSchedules(first).single().snapshot)
        assertNull(reopened.universitySchedule(group))
        assertFalse(context.getSharedPreferences("schedule", Context.MODE_PRIVATE).contains("schedule:$first"))
    }

    // Only the synthetic account-schedules container in the isolated test UID. No session contents.
    private fun fixtureCipher(mode: Int, bytes: ByteArray? = null): Cipher {
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey("eios-session-v2", null)
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (bytes == null) init(mode, key) else init(mode, key, GCMParameterSpec(128, bytes, 2, 12))
            updateAAD("account-schedules:v1".encodeToByteArray())
        }
    }

    private fun seedLegacyAccount(): JsonObject {
        val json = """{"login":"fixture-a","selectedSubgroups":{"11":101},"favorites":[
            {"id":11,"name":"ТЕСТ-11","kind":"group"},{"id":11,"name":"Лектор Альфа","kind":"teacher"}]}"""
        val cipher = fixtureCipher(Cipher.ENCRYPT_MODE)
        privateFile.writeBytes(byteArrayOf(1, 12) + cipher.iv + cipher.doFinal(json.encodeToByteArray()))
        return Json.parseToJsonElement(json).jsonObject
    }

    private fun readFixture(): JsonObject {
        val bytes = privateFile.readBytes()
        val plain = fixtureCipher(Cipher.DECRYPT_MODE, bytes).doFinal(bytes, 14, bytes.size - 14)
        return Json.parseToJsonElement(plain.decodeToString()).jsonObject
    }

    @Test fun clearedSelectionSupersedesLegacyMapWithoutRewritingFavorites(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        val original = seedLegacyAccount()
        assertEquals(mapOf(11 to 101), store.selectedSubgroups(first))
        store.setSelectedSubgroup(first, 11, null)
        closeStores()
        assertTrue(accountStore().selectedSubgroups(first).isEmpty())
        assertEquals(original, readFixture())
    }

    // Safety expectations retained from the pre-migration baseline.
    @Test fun legacyFavoritesMustSurviveProfileRewrite(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        val original = seedLegacyAccount()
        assertEquals(original, readFixture())
        store.saveProfile(first, profile)
        assertEquals(original.getValue("favorites"), readFixture()["favorites"])
    }

    @Test fun lateScheduleMustNotRecreateFileAfterLogout(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        store.clearAccount()
        try {
            store.saveSchedules(first, listOf(personal()))
        } catch (_: AuthStorageUnavailable) {
            // Refusing a stale write is safe only if no file was created.
        }
        assertFalse(privateFile.exists())
    }

    @Test fun staleGroupsMustNotClaimNewAccountBeforeItsFirstWrite(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        store.clearAccount()
        login(store, second)
        try {
            store.saveOwnGroups(first, listOf(own))
        } catch (_: AuthStorageUnavailable) {
            // The new account must still be readable.
        }
        assertEquals(second, store.readSession()!!.login)
        assertTrue(store.readOwnGroups(second).isEmpty())
    }

    @Test fun offlineRestoreMustReturnPrivateDataWhenCalendarIsBroken(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        store.saveProfile(first, profile)
        store.saveSchedules(first, listOf(personal()))
        closeStores()
        database().writableDatabase.execSQL("DROP TABLE observed_academic_period")
        closeStores()
        assertEquals(personal().days, accountStore().readSchedules(first).single().days)
        val restored = restoreOffline()
        assertEquals(profile, restored.profile)
        assertEquals(personal().days, restored.schedules.single().days)
        assertNull(restored.academicPeriod)
    }

    @Test fun writerInsideCriticalSectionFinishesBeforeLogoutAndAccountSwitch(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        // saveOwnGroups traverses this list after validating the owner under the storage lock.
        val paused = object : AbstractList<OwnGroup>() {
            override val size = 1
            override fun get(index: Int): OwnGroup {
                entered.complete(Unit)
                check(release.await(15, TimeUnit.SECONDS))
                return own
            }
        }
        val writer = async(Dispatchers.IO + store.accountContext) { store.saveOwnGroups(first, paused) }
        val switch = try {
            withTimeout(15_000) { entered.await() }
            async(start = CoroutineStart.UNDISPATCHED) {
                store.clearAccount()
                login(store, second)
                store.saveProfile(second, profile.copy(name = "Профиль B"))
            }.also { assertFalse(it.isCompleted) }
        } finally {
            release.countDown()
        }
        writer.await()
        switch.await()
        assertEquals(second, store.readSession()!!.login)
        assertEquals("Профиль B", store.readProfile(second)!!.name)
        assertTrue(store.readOwnGroups(second).isEmpty())
        assertFalse(File(context.noBackupFilesDir, "account-schedules.tmp").exists())
    }

    @Test fun deferredWriteFromPreviousLoginCannotWinAfterSameLoginReturns(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        val resume = CompletableDeferred<Unit>()
        val previous = async(store.accountContext, start = CoroutineStart.UNDISPATCHED) {
            resume.await()
            runCatching { store.saveSchedules(first, listOf(personal("Поздняя", 999))) }.exceptionOrNull()
        }
        try {
            store.clearAccount()
            login(store)
            store.saveSchedules(first, listOf(personal("Новая сессия", 100)))
        } finally {
            resume.complete(Unit)
        }
        assertTrue(previous.await() is AuthStorageUnavailable)
        assertEquals("Новая сессия", store.readSchedules(first).single().lessonsOn(MONDAY)!!.first().subject)
    }

    @Test fun concurrentProfileScheduleAndGroupWritesPreserveAllFields(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        val start = CompletableDeferred<Unit>()
        val scope = Dispatchers.IO + store.accountContext
        val writes = listOf(
            async(scope) { start.await(); store.saveProfile(first, profile) },
            async(scope) { start.await(); store.saveOwnGroups(first, listOf(own)) },
            async(scope) { start.await(); store.saveSchedules(first, listOf(personal())) },
            async(scope) { start.await(); store.saveSchedules(first, listOf(personal(week = 2))) }
        )
        start.complete(Unit)
        writes.forEach { it.await() }
        closeStores()
        val reopened = accountStore()
        assertEquals(first, reopened.readSession()!!.login)
        assertEquals(profile, reopened.readProfile(first))
        assertEquals(listOf(own), reopened.readOwnGroups(first))
        assertEquals(setOf(1, 2), reopened.readSchedules(first).single().weekTables.keys)
    }

    @Test fun oldHandleCannotWriteAfterSeveralAccountChanges(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        val oldHandle = accountStore()
        for (next in listOf(second, first, second, first)) {
            store.clearAccount()
            login(store, next)
            assertTrue(runCatching { oldHandle.saveOwnGroups(first, listOf(own)) }
                .exceptionOrNull() is AuthStorageUnavailable)
            assertFalse(privateFile.exists())
            store.saveOwnGroups(next, listOf(own))
            assertEquals(listOf(own), store.readOwnGroups(next))
        }
    }

    @Test fun renewalKeepsWritersButLogoutInvalidatesEveryPrivateOperation(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        val previous = store.accountContext
        login(store)
        withContext(previous) { store.saveProfile(first, profile) }
        assertEquals(profile, store.readProfile(first))
        store.clearAccount()
        login(store)
        store.setSelectedSubgroup(first, group.id, 101)
        store.saveProfile(first, profile)
        val before = privateFile.readBytes()
        withContext(previous) {
            suspend fun rejected(action: suspend () -> Unit) {
                assertTrue(runCatching { action() }.exceptionOrNull() is AuthStorageUnavailable)
            }
            rejected { store.saveOwnGroups(first, listOf(own)) }
            rejected { store.saveProfile(first, profile.copy(name = "Поздний профиль")) }
            rejected { store.setSelectedSubgroup(first, group.id, null) }
            rejected { store.clearCachedData(first) }
            rejected { store.clearAccount() }
            rejected { login(store) }
        }
        assertArrayEquals(before, privateFile.readBytes())
        assertEquals(mapOf(11 to 101), store.selectedSubgroups(first))
    }

    @Test fun legacyFavoritesSurviveImportSchedulesGroupsAndCacheClear(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        val legacy = seedLegacyAccount()
        val prefs = context.getSharedPreferences("schedule", Context.MODE_PRIVATE)
        check(prefs.edit().putString("schedule:$first", Json.encodeToString(listOf(personal().snapshot))).commit())
        store.cacheUsage(first)
        assertEquals(legacy.getValue("favorites"), readFixture()["favorites"])
        store.saveSchedules(first, listOf(personal(week = 2)))
        store.saveOwnGroups(first, listOf(own))
        assertEquals(legacy.getValue("favorites"), readFixture()["favorites"])
        store.clearCachedData(first)
        assertEquals(legacy, readFixture())
        store.clearAccount()
        login(store, second)
        store.saveProfile(second, profile)
        assertFalse("favorites" in readFixture())
    }

    @Test fun unreadableSharedStoreKeepsPrivateProfilePhotoSettingsAndGroups(): Unit = runBlocking {
        val store = accountStore { throw IllegalStateException("fixture unavailable") }
        login(store)
        val photoProfile = profile.copy(photo = "AQID")
        store.saveProfile(first, photoProfile)
        store.saveOwnGroups(first, listOf(own.copy(instituteName = null)))
        store.saveSchedules(first, listOf(personal()))
        store.setSelectedSubgroup(first, group.id, 101)
        val state = restoreOffline(store)
        assertEquals(photoProfile, state.profile)
        assertEquals(mapOf(11 to 101), state.selectedSubgroups)
        assertEquals(personal().days, state.schedules.single().days)
        assertNull(state.academicPeriod)
        assertTrue(state.observedWeeks.isEmpty())
    assertEquals(
      listOf(ProfileStudy(group.name, null, serverGroupId = 11)),
      store.readProfileStudies(first),
    )
        assertTrue(runCatching { store.markDirectoryUpdated(Catalog.GROUPS, 10) }
            .exceptionOrNull() is IllegalStateException)
    }

    @Test fun calendarReadsFailIndependentlyAndCancellationPropagates(): Unit = runBlocking {
        createV7(context.getDatabasePath(UNIVERSITY_SCHEDULE_DB))
        val shared = UniversityScheduleDb(context)
        val store = accountStore {
            object : UniversityStorage by shared {
                override fun observedWeeks(): Map<Int, ObservedAcademicWeek> = error("missing weeks")
            }
        }
        login(store)
        val restored = restoreOffline(store)
        assertEquals(PERIOD, restored.academicPeriod!!.key)
        assertTrue(restored.observedWeeks.isEmpty())
        val cancelled = accountStore { throw CancellationException("cancelled read") }
        assertTrue(runCatching { cancelled.cachedCalendar() }.exceptionOrNull() is CancellationException)
    }

    @Test fun missingPeriodDoesNotDiscardObservedWeeksOrDeleteDatabase(): Unit = runBlocking {
        createV7(context.getDatabasePath(UNIVERSITY_SCHEDULE_DB))
        val store = accountStore()
        login(store)
        database().writableDatabase.execSQL("DROP TABLE observed_academic_period")
        closeStores()
        // This fixture deliberately removes a v7 table. Only the v7 helper can read the remaining
        // weeks without migrating an incomplete schema. Room refusal is covered in RoomIntegrationTest.
        val restored = restoreOffline(accountStore { UniversityScheduleDb(context) })
        assertNull(restored.academicPeriod)
        assertEquals(Week.EVEN, restored.observedWeeks[MONDAY + 7]!!.parity)
        assertEquals("6", database().readableDatabase.scalar("SELECT count(*) FROM schedule"))
    }

    @Test fun logoutDuringBatchPreparationInvalidatesWriteEvenForSameLogin(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val batch = object : AbstractList<TimeTable>() {
            override val size = 1
            override fun get(index: Int): TimeTable {
                entered.complete(Unit)
                check(release.await(15, TimeUnit.SECONDS))
                return personal()
            }
        }
        // Simulate a direct caller without a generation supplied by the ViewModel.
        val writer = async(Dispatchers.IO) {
            runCatching { store.saveSchedules(first, batch) }.exceptionOrNull()
        }
        try {
            withTimeout(15_000) { entered.await() }
            store.clearAccount()
            login(store)
        } finally {
            release.countDown()
        }
        assertTrue(writer.await() is AuthStorageUnavailable)
        assertFalse(privateFile.exists())
        assertTrue(store.readSchedules(first).isEmpty())
    }

    @Test fun corruptSharedFileIsPreservedDuringOfflineRestore(): Unit = runBlocking {
        val store = accountStore()
        login(store)
        store.saveSchedules(first, listOf(personal()))
        store.saveProfile(first, profile)
        closeStores()
        val file = context.getDatabasePath(UNIVERSITY_SCHEDULE_DB)
        file.parentFile!!.mkdirs()
        val damaged = ByteArray(4096) { 0x56 }
        file.writeBytes(damaged)
        val restored = restoreOffline()
        assertEquals(profile, restored.profile)
        assertEquals(personal().days, restored.schedules.single().days)
        assertNull(restored.academicPeriod)
        assertTrue(restored.observedWeeks.isEmpty())
        closeStores()
        assertArrayEquals(damaged, file.readBytes())
    }

  @Test
  fun rotatedBrowserCookiesAndUserIdPersistAcrossRestartAndClearOnLogout(): Unit = runBlocking {
    val store = accountStore()
    val rotated = Session(
      login = first,
      access = "rotated-access",
      refresh = "rotated-refresh",
      teacherName = null,
      accountType = AccountType.STUDENT,
      cookies = listOf(
        "accessToken=rotated-access; Path=/; Secure; HttpOnly",
        "refreshToken=rotated-refresh; Path=/; Secure; HttpOnly",
      ),
      userId = 77_001L,
    )
    store.saveSession(rotated)
    closeStores()

    val reopened = accountStore()
    val restored = checkNotNull(reopened.readSession())
    assertEquals(first, restored.login)
    assertEquals("rotated-access", restored.access)
    assertEquals("rotated-refresh", restored.refresh)
    assertEquals(77_001L, restored.userId)
    assertEquals(rotated.cookies, restored.cookies)

    reopened.clearAccount()
    closeStores()
    assertNull(accountStore().readSession())
    assertFalse(File(context.noBackupFilesDir, "eios-session.bin").exists())
  }

  private val sessionFile get() = File(context.noBackupFilesDir, "eios-session.bin")

  private fun oldRecord(alias: String = "eios-session-v2", id: Long = 42L): ByteArray {
    val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key)
    val version = if (alias == "eios-session") byteArrayOf() else byteArrayOf(1)
    if (version.isNotEmpty()) cipher.updateAAD(version)
    val json = """
      {"login":"$first","teacherName":null,"accountType":"STUDENT","userId":$id,
      "access":"a","refresh":"r","cookies":["c=v"],"passwordRejected":true,
      "password":"obsolete-marker"}
    """.trimIndent()
    return version + byteArrayOf(12) + cipher.iv + cipher.doFinal(json.encodeToByteArray())
  }

  private fun verifyMigratedFile() {
    val data = sessionFile.readBytes()
    val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
      .getKey("eios-session-v2", null)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 2, 12))
    cipher.updateAAD(byteArrayOf(1))
    val json = cipher.doFinal(data, 14, data.size - 14).decodeToString()
    assertFalse("password" in Json.parseToJsonElement(json).jsonObject)
    assertFalse("obsolete-marker" in json)
  }

  @Test
  fun encryptedUpgradePreservesOfflineOwnerAndIsIdempotent() = runBlocking {
    val store = accountStore()
    login(store)
    val saved = profile.copy(photo = "AQID", userId = 42L)
    store.saveProfile(first, saved)
    store.saveSchedules(first, listOf(personal()))
    store.setSelectedSubgroup(first, group.id, 101)
    val original = privateFile.readBytes()
    val prefs = context.getSharedPreferences("schedule", Context.MODE_PRIVATE)
    check(prefs.edit().putString("eios-session", "duplicate").putString("other", "ok").commit())
    val pending = File(context.noBackupFilesDir, "eios-session.tmp")
    pending.writeBytes(oldRecord())
    sessionFile.writeBytes(oldRecord())
    closeStores()
    val reopened = accountStore()
    val migrated = checkNotNull(reopened.readSession())
    assertTrue(migrated.passwordRejected)
    assertEquals(42L, migrated.userId)
    assertEquals(AccountType.STUDENT, migrated.role)
    assertTrue(migrated.access == "a" && migrated.refresh == "r")
    assertTrue(migrated.cookies == listOf("c=v"))
    assertFalse(pending.exists())
    assertFalse(prefs.contains("eios-session"))
    assertTrue(prefs.contains("other"))
    verifyMigratedFile()
    val clean = sessionFile.readBytes()
    assertTrue(original.contentEquals(privateFile.readBytes()))
    assertEquals(saved, reopened.readProfile(first))
    assertEquals(101, reopened.selectedSubgroups(first)[group.id])
    assertTrue(reopened.readSchedules(first).single().snapshot.personal)
    closeStores()
    assertNotNull(accountStore().readSession())
    assertTrue(clean.contentEquals(sessionFile.readBytes()))

    accountStore().clearAccount()
    closeStores()
    assertFalse(sessionFile.exists())
    assertFalse(pending.exists())
    assertFalse(privateFile.exists())
    assertNull(accountStore().readSession())
  }

  @Test
  fun legacyPreferencesMigrateWithoutRemovingOtherEntries() = runBlocking {
    val alias = "eios-session"
    val spec = android.security.keystore.KeyGenParameterSpec.Builder(
      alias,
      android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
        android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
    ).setBlockModes("GCM").setEncryptionPaddings("NoPadding").build()
    javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
      init(spec)
      generateKey()
    }
    val prefs = context.getSharedPreferences("schedule", Context.MODE_PRIVATE)
    val encoded = android.util.Base64.encodeToString(oldRecord(alias), android.util.Base64.NO_WRAP)
    check(prefs.edit().putString(alias, encoded).putString("other", "ok").commit())
    assertEquals(first, accountStore().readSession()?.login)
    verifyMigratedFile()
    assertFalse(prefs.contains(alias))
    assertTrue(prefs.contains("other"))
  }

  @Test
  fun conflictingOwnerAndBlockedTemporaryFilePreserveOriginalForRetry() = runBlocking {
    val store = accountStore()
    login(store)
    store.saveProfile(first, profile.copy(userId = 42L))
    val conflict = oldRecord(id = 43L)
    sessionFile.writeBytes(conflict)
    assertTrue(runCatching { store.readSession() }.exceptionOrNull() is AuthStorageUnavailable)
    assertTrue(conflict.contentEquals(sessionFile.readBytes()))
    val valid = oldRecord()
    sessionFile.writeBytes(valid)
    val pending = File(context.noBackupFilesDir, "eios-session.tmp")
    check(pending.mkdir())
    val obstacle = File(pending, "blocked")
    check(obstacle.createNewFile())
    try {
      assertTrue(runCatching { store.readSession() }.exceptionOrNull() is AuthStorageUnavailable)
      assertTrue(valid.contentEquals(sessionFile.readBytes()))
    } finally {
      obstacle.delete()
      pending.delete()
    }
    assertEquals(first, store.readSession()?.login)
    verifyMigratedFile()
  }
}
