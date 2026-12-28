package ru.schedulekemsu.app

import android.database.sqlite.SQLiteDatabase
import android.os.Looper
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
import ru.schedulekemsu.app.room.RoomUniversityStorage
import ru.schedulekemsu.app.room.UniversityRoomDatabase
import ru.schedulekemsu.app.data.settings.AppearanceSettings
import ru.schedulekemsu.app.domain.model.AppThemeMode
import java.io.File
import kotlin.coroutines.CoroutineContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Uses the runtime's default LocalData constructor against the isolated storageCheck package. */
internal class RoomIntegrationTest : StorageFixture() {
    private val file get() = context.getDatabasePath(UNIVERSITY_SCHEDULE_DB)
    private val login = "integration-a"
    private val profile = UserProfile(AccountType.STUDENT, "Тестовый профиль", photo = "AQID")

    private suspend fun signedIn(name: String = login) = accountStore().also {
        it.saveSession(Session(name, null, null, null, accountType = AccountType.STUDENT))
    }

  private suspend fun offline(
    store: LocalData,
    test: suspend (ScheduleRepositoryTestGraph, RestoredLocalData) -> Unit,
  ) {
    val api = EiosApi("test", "test", "https://offline.invalid/".toHttpUrl(), isOffline = { true })
    try {
      val graph = scheduleRepositoryTestGraph(
        api,
        local = store,
        restoreStoredSession = store::readSession,
      )
      test(graph, requireNotNull(graph.localSessionRestorer.restoreLocalData()))
    } finally {
      api.close()
    }
  }

    private fun table(owner: Choice = group, time: Long = 500,
                      lessons: List<Lesson> = listOf(Lesson(1, "08:00", Week.BOTH, "Обновление"))): TimeTable {
        val snapshot = ScheduleSnapshot(owner.id, owner.name, requireNotNull(owner.kind), Week.ODD,
            JsonObject(emptyMap()), "2027-07-05T10:00:00.000", referenceDay = MONDAY, referenceWeek = 1,
            semesterWeeks = listOf(1, 2, 3, 4), weekIds = mapOf(1 to 201, 2 to 202, 3 to 203, 4 to 204),
            sourceWeekId = 201, receivedAt = time, semesterId = 2, firstDay = MONDAY, lastDay = MONDAY + 27)
        return TimeTable(snapshot, listOf(ScheduleDay("Пн", lessons, 1)))
    }

    private suspend fun seedPrivate(store: LocalData) {
        val body = Json.parseToJsonElement("""
            {"result":{"WeekList":[{"DayNum":1,"DayName":"Пн"}],
            "CoupleList":[{"Num":1,"Description":"08:00–09:35"}],
            "Table":{"weekDay1":{"coupleAll1":[{"DiscName":"Только личное"}]}}}}
        """).jsonObject
        store.saveProfile(login, profile)
        store.setSelectedSubgroup(login, group.id, 101)
        store.saveSchedules(login, listOf(table().snapshot.copy(body = body, personal = true).table()))
        AppearanceSettings(context).setTheme(AppThemeMode.DARK)
    }

    private fun assertPrivate(data: RestoredLocalData) {
        assertEquals(login, data.session.login)
        assertEquals(profile, data.profile)
        assertEquals(101, data.selectedSubgroups[group.id])
        assertEquals("Только личное", data.schedules.single().days.first().lessons.single().subject)
        assertEquals(AppThemeMode.DARK, AppearanceSettings(context).theme.value)
    }

    // Never open a second connection while the application owns the file.
    private fun inspect(action: (SQLiteDatabase) -> Unit) {
        closeStores()
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use(action)
    }

    private fun assertRoom() = inspect { db ->
        assertEquals(8, db.version)
        assertFalse(db.scalar("SELECT identity_hash FROM room_master_table WHERE id=42").isNullOrEmpty())
        assertEquals("12", db.scalar("SELECT count(*) FROM sqlite_master WHERE type='trigger' AND name LIKE 'check_%'"))
        assertEquals("1", db.scalar("SELECT count(*) FROM university_sync_state WHERE id=1"))
        assertEquals("ok", db.scalar("PRAGMA integrity_check"))
        assertTrue(db.rows("PRAGMA foreign_key_check").isEmpty())
    }

    @Test fun cleanInstallLazilyCreatesRoomAndReopensWithoutReseeding(): Unit = runBlocking {
        val store = signedIn()
        assertFalse(file.exists())
        assertNull(store.activeAcademicPeriod())
        store.markDirectoryUpdated(Catalog.GROUPS, 1234)
        assertRoom()
        assertEquals(1234L, accountStore().directoryUpdatedAt(Catalog.GROUPS))
        assertRoom()
    }

  @Test
  fun repositoryRestoresMigratedCatalogCalendarAndWeeklyHistoryOffline(): Unit = runBlocking {
    createV7(file)
    val store = signedIn()
    seedPrivate(store)
    closeStores()
    val reopened = accountStore()
    offline(reopened) { graph, data ->
      assertPrivate(data)
      assertEquals(PERIOD, data.academicPeriod!!.key)
      assertEquals(Week.EVEN, data.observedWeeks[MONDAY + 7]!!.parity)
      assertEquals(2, graph.directoryRepository.scheduleDirectory(ScheduleKind.GROUP).size)
      assertEquals(listOf(group), reopened.universityChoices(Catalog.GROUPS, "тест-11", 1))
      assertEquals(listOf(teacher), reopened.universityChoices(Catalog.TEACHERS, "альфа"))
      assertEquals(1000L, reopened.directoryUpdatedAt(Catalog.GROUPS))
      val restored = requireNotNull(graph.cacheStore.readUniversitySchedule(group))
      assertEquals("Модели", restored.lessonsOn(MONDAY)!!.first().subject)
      assertEquals("Системы", restored.lessonsOn(MONDAY + 7)!!.single().subject)
      assertEquals("Архив", restored.previousPeriods.single().days.first().lessons.single().subject)
      val opened = graph.cacheStore.readOpenedSchedule(teacher, emptyList())!!
      assertEquals("Модели", opened.days.first().lessons.first().subject)
    }
    assertRoom()
    inspect {
      assertEquals("0", it.scalar("SELECT count(*) FROM lesson WHERE subject='Только личное'"))
    }
  }

  @Test
  fun repositoryUpdatePreservesOtherWeeksAndRejectsLateSliceAfterRestart(): Unit = runBlocking {
    createV7(file)
    offline(signedIn()) { graph, _ ->
      graph.cacheStore.saveSchedules(listOf(table()))
      graph.cacheStore.saveSchedules(listOf(table(time = 400, lessons = emptyList())))
    }
    closeStores()
    offline(accountStore()) { graph, _ ->
      val saved = requireNotNull(graph.cacheStore.readUniversitySchedule(group))
      assertEquals("Обновление", saved.lessonsOn(MONDAY)!!.single().subject)
      assertEquals("Системы", saved.lessonsOn(MONDAY + 7)!!.single().subject)
      assertEquals(1, saved.previousPeriods.size)
    }
  }

    @Test fun versionSixUsesRegisteredChainAndRetainsHistory(): Unit = runBlocking {
        createV7(file)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TABLE directory_refresh")
            it.version = 6
        }
        val store = accountStore()
        assertNull(store.directoryUpdatedAt(Catalog.GROUPS))
        assertEquals(1, store.universitySchedule(group)!!.previousPeriods.size)
        assertRoom()
    }

  @Test
  fun clearPreservesSessionPreferencesAndLastCompletedSync(): Unit = runBlocking {
    createV7(file)
    val store = signedIn()
    seedPrivate(store)
    offline(store) { graph, _ ->
      val usage = requireNotNull(graph.settingsRepository.cacheUsage(login))
      assertTrue(usage.shared > 0)
      assertEquals(
        listOf("", "-wal", "-shm", "-journal").sumOf { File(file.path + it).length() },
        usage.shared,
      )
      graph.settingsRepository.clearCachedData(login)
    }
    closeStores()
    val next = accountStore()
    offline(next) { graph, data ->
      assertEquals(login, data.session.login)
      assertTrue(data.schedules.isEmpty())
      assertEquals(101, data.selectedSubgroups[group.id])
      assertEquals(AppThemeMode.DARK, AppearanceSettings(context).theme.value)
      assertNull(data.profile)
      assertNull(graph.cacheStore.readUniversitySchedule(group))
      assertNull(next.directoryUpdatedAt(Catalog.GROUPS))
      assertTrue(graph.directoryRepository.scheduleDirectory(ScheduleKind.TEACHER).isEmpty())
    }
    inspect {
      assertEquals(
        listOf("900", null, null, null),
        it.rows(
          "SELECT last_completed_at,run_key,period_key,started_at FROM university_sync_state",
        ).single(),
      )
    }
  }

    @Test fun failedUpgradePreservesVersionAndPrivateOfflineAccess(): Unit = runBlocking {
        createV7(file)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TABLE observed_academic_period")
        }
        val store = signedIn()
        seedPrivate(store)
        offline(store) { _, restored ->
            assertPrivate(restored)
            assertNull(restored.academicPeriod)
            assertTrue(restored.observedWeeks.isEmpty())
        }
        assertTrue(runCatching { store.universitySchedule(group) }.isFailure)
        inspect {
            assertEquals(7, it.version)
            assertEquals("6", it.scalar("SELECT count(*) FROM schedule"))
            assertEquals("0", it.scalar("SELECT count(*) FROM sqlite_master WHERE name='room_master_table'"))
        }
    }

    @Test fun refusesEmptyExistingFileAndOrphanedWal(): Unit = runBlocking {
        file.parentFile!!.mkdirs()
        assertTrue(file.createNewFile())
        val store = accountStore()
        assertTrue(runCatching { store.activeAcademicPeriod() }.exceptionOrNull() is IllegalStateException)
        assertEquals(0L, file.length())
        assertTrue(file.delete())
        val wal = File(file.path + "-wal")
        try {
            wal.writeText("fixture")
            assertTrue(runCatching { store.activeAcademicPeriod() }.exceptionOrNull() is IllegalStateException)
            assertFalse(file.exists())
            assertEquals("fixture", wal.readText())
        } finally {
            wal.delete()
        }
    }

    @Test fun contextCapturedInsideCleanupCannotQueueANewWrite(): Unit = runBlocking {
        lateinit var during: CoroutineContext
        lateinit var store: LocalData
        store = accountStore {
            // First access is clearCachedData, while the storage lock is held.
            during = store.accountContext
            RoomUniversityStorage(UniversityRoomDatabase.openApplication(context))
        }
        store.saveSession(Session(login, null, null, null, accountType = AccountType.STUDENT))
        store.clearCachedData(login)
        withContext(during) {
            assertTrue(runCatching { store.saveSchedules(login, listOf(table())) }
                .exceptionOrNull() is CancellationException)
        }
        assertNull(store.universitySchedule(group))
    }

    @Test fun failedPeriodReadOnOpenRoomPreservesHealthyWeeksAndPersonalData(): Unit = runBlocking {
        createV7(file)
        val db = UniversityRoomDatabase.openApplication(context)
        val store = accountStore { RoomUniversityStorage(db) }
        store.saveSession(Session(login, null, null, null, accountType = AccountType.STUDENT))
        seedPrivate(store)
        store.activeAcademicPeriod()
        db.openHelper.writableDatabase.execSQL("DROP TABLE observed_academic_period")
        offline(store) { _, restored ->
            assertPrivate(restored)
            assertNull(restored.academicPeriod)
            assertEquals(Week.EVEN, restored.observedWeeks[MONDAY + 7]!!.parity)
        }
        inspect { assertEquals("6", it.scalar("SELECT count(*) FROM schedule")) }
    }

    @Test fun obsoleteWorkCannotRefillClearedCache(): Unit = runBlocking {
        val store = signedIn()
        val before = store.accountContext
        store.clearCachedData(login)
        withContext(before) {
            suspend fun rejected(block: suspend () -> Unit) {
                assertTrue(runCatching { block() }.exceptionOrNull() is CancellationException)
            }
            rejected { store.saveSchedules(login, listOf(table())) }
            rejected { store.saveUniversityCatalog(Catalog.GROUPS, 1, listOf(CatalogEntry(group, null, null))) }
            rejected { store.markDirectoryUpdated(Catalog.GROUPS, 123) }
            rejected { store.saveObservedAcademicWeek(ObservedAcademicWeek(MONDAY, 1, Week.ODD)) }
            rejected { store.saveProfile(login, profile) }
        }
        assertNull(store.universitySchedule(group))
        assertTrue(store.scheduleDirectory(ScheduleKind.GROUP).isEmpty())
        assertNull(store.directoryUpdatedAt(Catalog.GROUPS))
        assertTrue(store.observedAcademicWeeks().isEmpty())
        assertNull(store.readProfile(login))
        store.saveSchedules(login, listOf(table()))
        assertNotNull(store.universitySchedule(group))
    }

    @Test fun logoutAndAccountSwitchRetainSharedDataAndRejectPreviousWriters(): Unit = runBlocking {
        val store = signedIn()
        seedPrivate(store)
        store.saveSchedules(login, listOf(table()))
        val previous = store.accountContext
        store.clearAccount()
        val next = "integration-b"
        store.saveSession(Session(next, null, null, null, accountType = AccountType.STUDENT))
        withContext(previous) {
            assertTrue(runCatching { store.saveSchedules(login, listOf(table(teacher))) }
                .exceptionOrNull() is CancellationException)
            assertTrue(runCatching { store.saveProfile(login, profile) }.exceptionOrNull() is AuthStorageUnavailable)
        }
        assertNull(store.readProfile(next))
        assertTrue(store.readSchedules(next).isEmpty())
        assertTrue(store.selectedSubgroups(next).isEmpty())
        assertNotNull(store.universitySchedule(group))
        assertNull(store.universitySchedule(teacher))
        store.saveSchedules(next, listOf(table(teacher)))
        assertNotNull(store.universitySchedule(teacher))
    }

    // The first lesson is consumed inside the Room transaction after the header and day.
    private class PausedLessons : AbstractList<Lesson>() {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        override val size = 1
        override fun get(index: Int): Lesson {
            check(Thread.currentThread() !== Looper.getMainLooper().thread)
            entered.complete(Unit)
            check(release.await(20, TimeUnit.SECONDS))
            return Lesson(1, "08:00", Week.BOTH, "Перед барьером")
        }
    }

    @Test fun clearDrainsActiveTransactionEvenAfterJobCancellation(): Unit = runBlocking {
        val store = signedIn()
        val pause = PausedLessons()
        val writer = async(Dispatchers.IO + store.accountContext) {
            store.saveSchedules(login, listOf(table(lessons = pause)))
        }
        val cleanup = try {
            withTimeout(15_000) { pause.entered.await() }
            writer.cancel()
            async(store.accountContext, start = CoroutineStart.UNDISPATCHED) {
                store.clearCachedData(login)
            }.also {
                assertFalse(writer.isCompleted)
                assertFalse(it.isCompleted)
            }
        } finally {
            pause.release.countDown()
        }
        withTimeout(20_000) {
            writer.join()
            cleanup.await()
        }
        assertTrue(writer.isCancelled)
        closeStores()
        assertNull(accountStore().universitySchedule(group))
        inspect { assertEquals("0", it.scalar("SELECT count(*) FROM lesson")) }
    }

    @Test fun closeWaitsForTransactionAndRejectsFutureAccess(): Unit = runBlocking {
        val store = signedIn()
        val pause = PausedLessons()
        val writer = async(Dispatchers.IO + store.accountContext) {
            store.saveSchedules(login, listOf(table(lessons = pause)))
        }
        val closing = try {
            withTimeout(15_000) { pause.entered.await() }
            val started = CompletableDeferred<Unit>()
            async(Dispatchers.IO) {
                started.complete(Unit)
                store.close()
            }.also {
                withTimeout(15_000) { started.await() }
                assertFalse(it.isCompleted)
            }
        } finally {
            pause.release.countDown()
        }
        withTimeout(20_000) {
            writer.await()
            closing.await()
        }
        store.close()
        assertTrue(runCatching { store.universitySchedule(group) }.exceptionOrNull() is IllegalStateException)
        assertEquals("Перед барьером", accountStore().universitySchedule(group)!!.days.first().lessons.single().subject)
    }

    @Test fun delayedBatchPreparationCannotRefillCacheWithoutExplicitContext(): Unit = runBlocking {
        val store = signedIn()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val delayed = object : AbstractList<TimeTable>() {
            override val size = 1
            override fun get(index: Int): TimeTable {
                entered.complete(Unit)
                check(release.await(20, TimeUnit.SECONDS))
                return table()
            }
        }
        val writer = async(Dispatchers.IO) {
            runCatching { store.saveSchedules(login, delayed) }.exceptionOrNull()
        }
        try {
            withTimeout(15_000) { entered.await() }
            store.clearCachedData(login)
        } finally {
            release.countDown()
        }
        assertTrue(writer.await() is CancellationException)
        assertNull(store.universitySchedule(group))
    }

    @Test fun repeatedCalendarsStillApplyChangedBoundsAndWeeksAfterAStaleSlice(): Unit = runBlocking {
        createV7(file)
        val store = signedIn()
        val base = table()
        fun extended(owner: Choice, time: Long, last: Int): TimeTable {
            val row = table(owner, time)
            return TimeTable(row.snapshot.copy(storedPeriodKey = PERIOD, lastDay = last,
                semesterWeeks = (1..5).toList(), weekIds = row.snapshot.weekIds + (5 to 205)), row.days)
        }
        store.saveSchedules(login, listOf(base, table(teacher),
            extended(group, 400, MONDAY + 34), // rejected, must not suppress the next merge
            extended(teacher, 600, MONDAY + 34),
            TimeTable(base.snapshot.copy(id = 99, receivedAt = 700, lastDay = MONDAY + 35), base.days)))
        inspect { db ->
            assertEquals((MONDAY + 35).toString(), db.scalar("SELECT last_day FROM academic_period WHERE key='$PERIOD'"))
            assertEquals("205", db.scalar("SELECT eios_id FROM academic_week WHERE period_key='$PERIOD' AND number=5"))
            assertEquals("500", db.scalar("SELECT received_at FROM schedule WHERE kind='GROUP' AND owner_id=11 AND slice='201'"))
        }
    }

    @Test fun measureColdUpgradeBulkUpdateLookupReadAndClear(): Unit = runBlocking {
        // Separate copies, same payload. Timings are diagnostics, never device-specific pass thresholds.
        createV7(file)
        val legacy = accountStore { UniversityScheduleDb(context) }
        legacy.saveSession(Session(login, null, null, null, accountType = AccountType.STUDENT))
        measureStore("v7", legacy)
        closeStores()
        resetStorage()
        createV7(file)
        measureStore("v8", signedIn())
        assertRoom()
    }

    private suspend fun measureStore(version: String, store: LocalData) {
        suspend fun measure(name: String, action: suspend () -> Unit) {
            val start = System.nanoTime()
            action()
            println("RoomIntegration $version $name ${(System.nanoTime() - start) / 1_000_000.0} ms")
        }
        measure("upgradeAndOpen") { assertEquals(PERIOD, store.activeAcademicPeriod()!!.key) }
        val owners = (1..820).map { group.copy(id = it + 100, name = "Группа-$it") } +
            (1..850).map { teacher.copy(id = it + 100, name = "Преподаватель-$it") }
        val batch = owners.map { table(it) }
        measure("save1670") { store.saveSchedules(login, batch) }
        measure("search20") {
            repeat(20) {
                assertEquals(owners[819], store.universityChoices(Catalog.GROUPS, "Группа-820").single())
            }
        }
        measure("read100") {
            for (choice in owners.take(50) + owners.takeLast(50)) {
                assertEquals(choice, store.universitySchedule(choice)!!.choice)
            }
        }
        measure("clear") { store.clearCachedData(login) }
        assertNull(store.universitySchedule(owners.last()))
    }
}
