package ru.schedulekemsu.app

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.SystemClock
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

// Compiled only in the temporary checkpoint's test APK. Each phase runs in a new process.
// No StorageFixture reset between versions. Never open a user installation.
internal class RoomUpgradeProbe {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext.also {
        check(it.packageName == "ru.schedulekemsu.app.storagecheck")
    }
    private val file get() = context.getDatabasePath(UNIVERSITY_SCHEDULE_DB)
    private val login = "synthetic-upgrade"
    private val profile = UserProfile(AccountType.STUDENT, "Контрольный профиль", photo = "AQID")

    @Test fun cleanVersionEight(): Unit = runBlocking {
        LocalData(context).use { local ->
            assertNull(local.readSession())
            assertNull(local.activeAcademicPeriod())
            assertTrue(local.scheduleDirectory(ScheduleKind.GROUP).isEmpty())
            assertNull(local.universitySchedule(teacher))
        }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals(8, db.version)
            assertEquals("1", db.scalar("SELECT count(*) FROM university_sync_state"))
            assertNotNull(db.scalar("SELECT identity_hash FROM room_master_table WHERE id=42"))
            assertEquals("ok", db.scalar("PRAGMA integrity_check"))
        }
    }

    @Test fun seedVersionSeven(): Unit = runBlocking {
        assertFalse(file.exists())
        LocalData(context).use { local ->
            assertNull(local.activeAcademicPeriod()) // create via the actual 4.7 default factory
            local.saveSession(Session(login, null, null, null, accountType = AccountType.STUDENT))
            local.saveProfile(login, profile)
            local.setSelectedSubgroup(login, 91, 101)
            val body = Json.parseToJsonElement("""
                {"result":{"WeekList":[{"DayNum":1,"DayName":"Пн"},{"DayNum":2,"DayName":"Вт"}],
                "CoupleList":[{"Num":1,"Description":"08:00–09:35"}],
                "Table":{"weekDay1":{"coupleAll1":[{"DiscName":"Личное"}]},"weekDay2":{}}}}
            """).jsonObject
            val personal = ScheduleSnapshot(91, "Своя-91", ScheduleKind.GROUP, Week.ODD, body,
                "2027-07-05T10:00:00.000", personal = true, referenceDay = MONDAY, referenceWeek = 1,
                semesterWeeks = listOf(1,2,3,4), weekIds = mapOf(1 to 201,2 to 202,3 to 203,4 to 204),
                sourceWeekId = 201, semesterId = 2, receivedAt = 500, firstDay = MONDAY, lastDay = MONDAY + 27)
            local.saveSchedules(login, listOf(personal.table()))
            AppearanceSettings(context).setTheme(AppThemeMode.DARK)
        }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            assertEquals(7, db.version)
            db.setForeignKeyConstraintsEnabled(true)
            db.beginTransaction()
            try {
                db.loadAsset("v7-data")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        inspect(7)
    }

    private fun inspect(expected: Int) {
        assertTrue(file.isFile)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            assertEquals(expected, db.version)
            assertEquals("ok", db.scalar("PRAGMA integrity_check"))
            assertTrue(db.rows("PRAGMA foreign_key_check").isEmpty())
            if (expected == 8) {
                assertNotNull(db.scalar("SELECT identity_hash FROM room_master_table WHERE id=42"))
                assertEquals("12", db.scalar("SELECT count(*) FROM sqlite_master WHERE type='trigger' AND name LIKE 'check_%'"))
            }
            SQLiteDatabase.create(null).use { reference ->
                reference.loadAsset("v7-schema")
                reference.loadAsset("v7-data")
                val tables = reference.rows("""SELECT name FROM sqlite_master WHERE type='table'
                    AND name NOT GLOB 'sqlite_*' AND name!='android_metadata'""")
                assertEquals(19, tables.size)
                var count = 0
                for ((name) in tables) {
                    val cols = reference.rows("PRAGMA table_info($name)")
                    val keys = cols.filter { it[5] != "0" }.sortedBy { it[5]!!.toInt() }.joinToString { "`${it[1]}`" }
                    val types = cols.joinToString { "typeof(`${it[1]}`)" }
                    val sql = "SELECT *, $types FROM `$name` ORDER BY $keys"
                    val rows = reference.rows(sql)
                    count += rows.size
                    assertEquals(name, rows, db.rows(sql))
                }
                assertEquals(63, count)
            }
        }
    }

    @Test fun verifyVersionEight() = inspect(8)

    @Test fun launchOffline(): Unit = runBlocking {
        val expected = InstrumentationRegistry.getArguments().getString("before")!!.toInt()
        inspect(expected)
        // Simulate unavailable connectivity in this process only. Do not change emulator settings.
        val offline = object : ContextWrapper(context.applicationContext) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? =
                if (name == Context.CONNECTIVITY_SERVICE) null else super.getSystemService(name)
        }
        val runtime = ScheduleRuntime.get(offline)
        assertNull(runtime.connectivity)
        assertSame(runtime, ScheduleRuntime.get(context))
        val before = Debug.getPss()
        val start = SystemClock.elapsedRealtime()
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as MainActivity
        try {
            withTimeout(25_000) {
                val model = withContext(Dispatchers.Main) { ViewModelProvider(activity)[ScheduleViewModel::class.java] }
                val state = model.scheduleState.first { it.offline && it.personalStudentTimetable != null }
                val ready = SystemClock.elapsedRealtime() - start
                assertEquals("Личное", state.personalStudentTimetable!!.lessonsOn(MONDAY)!!.single().subject)
                assertEquals(101, state.savedSubgroups[91])
                assertEquals(PERIOD, state.academicPeriod!!.key)
                assertEquals(Week.EVEN, state.observedWeeks[MONDAY + 7]!!.parity)
                assertEquals(AppThemeMode.DARK, model.theme.value)
                assertEquals(profile, model.profileState.first { it.profile != null }.profile)
                val repo = runtime.repository
                assertEquals(login, repo.session!!.login)
                assertTrue(repo.cacheUsage(login)!!.shared > 0)
                val search = model.searchState.first { it.directories.size == 2 }
                assertEquals(2, search.directories.getValue(Catalog.GROUPS).size)
                assertEquals(2, search.directories.getValue(Catalog.TEACHERS).size)
                for (choice in listOf(group, teacher)) {
                    withContext(Dispatchers.Main) {
                        model.openScheduleSearch()
                        model.chooseSearchResult(choice, MONDAY)
                    }
                    val opened = model.scheduleState.first { it.visibleSchedule?.choice == choice }
                    val table = opened.visibleSchedule!!
                    assertEquals("Модели", table.lessonsOn(MONDAY)!!.first().subject)
                    if (choice == group) {
                        assertEquals("Системы", table.lessonsOn(MONDAY + 7)!!.single().subject)
                        assertTrue(table.lessonsOn(MONDAY + 1)!!.isEmpty())
                        assertEquals("Архив", table.previousPeriods.single().days.first().lessons.single().subject)
                    }
                    withContext(Dispatchers.Main) {
                        model.ensureScheduleDay(choice, MONDAY + 1)
                        model.refreshVisibleSchedule(MONDAY, missingDay = false)
                    }
                    assertTrue(model.scheduleState.value.manualRefreshes.isEmpty())
                }
                withContext(Dispatchers.Main) { model.closeSchedule() }
                model.scheduleState.first { it.openedSchedule == group && it.visibleSchedule?.choice == group }
                withContext(Dispatchers.Main) { model.returnToOwnSchedule() }
                model.scheduleState.first { it.personalStudentTimetable != null }
                instrumentation.sendStatus(2, android.os.Bundle().apply {
                    putString("metrics", "readyMs=$ready pssBeforeKiB=$before pssAfterKiB=${Debug.getPss()}")
                })
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }
}
