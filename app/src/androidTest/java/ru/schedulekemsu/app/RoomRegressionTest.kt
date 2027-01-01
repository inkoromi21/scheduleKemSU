package ru.schedulekemsu.app

import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.schedulekemsu.app.domain.calendar.lessonsOn

internal class RoomRegressionTest : StorageFixture() {
  @Test
  fun sameLocalHandleRetriesAfterFailedUpgradeWithoutLosingData(): Unit = runBlocking {
    val file = context.getDatabasePath(UNIVERSITY_SCHEDULE_DB)
    createV7(file)
    fun inspect(block: (SQLiteDatabase) -> Unit) =
      SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use(block)
    inspect { it.execSQL("CREATE TABLE unexpected_fixture(id INTEGER PRIMARY KEY)") }
    val store = accountStore()
    repeat(2) {
      assertTrue(runCatching { store.universitySchedule(group) }.isFailure)
      inspect { db ->
        assertEquals(7, db.version)
        assertEquals("6", db.scalar("SELECT count(*) FROM schedule"))
        assertEquals(
          "1",
          db.scalar("SELECT count(*) FROM sqlite_master WHERE name='unexpected_fixture'")
        )
        assertEquals("ok", db.scalar("PRAGMA integrity_check"))
      }
    }
    // Only the test removes its own injected fault. The app must never repair data this way.
    inspect { it.execSQL("DROP TABLE unexpected_fixture") }
    val schedule = requireNotNull(store.universitySchedule(group))
    assertEquals(
      "Архив",
      schedule.previousPeriods.single().days.first().lessons.single().subject
    )
    assertEquals("Системы", schedule.lessonsOn(MONDAY + 7)!!.single().subject)
    assertEquals(1000L, store.directoryUpdatedAt(Catalog.GROUPS))
    closeStores()
    inspect {
      assertEquals(8, it.version)
      assertTrue(it.rows("PRAGMA foreign_key_check").isEmpty())
    }
    assertEquals(PERIOD, accountStore().activeAcademicPeriod()!!.key)
  }

  @Test
  fun directoryRefreshFromMainDispatchesStorageAndSurvivesReopen(): Unit = runBlocking {
    for (version in listOf(7, 8)) {
      if (version == 8) {
        resetStorage()
      }
      val store = if (version == 7) {
        accountStore { UniversityScheduleDb(context) }
      } else {
        accountStore()
      }
      val groups = (1..810).map {
        CatalogEntry(
          Choice(it, "Группа-$it", ScheduleKind.GROUP),
          "Программа-${it % 10}",
          "Очная",
          course = 2,
          programId = it % 10
        )
      }
      val staff = (1..840).map {
        CatalogEntry(
          Choice(it, "Лектор-$it", ScheduleKind.TEACHER),
          null,
          null,
          department = UniversityDepartment(it % 20, "Кафедра-${it % 20}", 1)
        )
      }
      val checked = object : AbstractList<CatalogEntry>() {
        override val size = groups.size

        override fun get(index: Int): CatalogEntry {
          check(Thread.currentThread() !== Looper.getMainLooper().thread)
          return groups[index]
        }
      }
      assertNull(store.directoryUpdatedAt(Catalog.GROUPS))
      val pss = Debug.getPss()
      repeat(2) { pass ->
        val start = SystemClock.elapsedRealtime()
        withContext(Dispatchers.Main) {
          store.saveUniversityCatalog(Catalog.GROUPS, 1, checked)
          store.saveUniversityCatalog(Catalog.TEACHERS, null, staff)
          store.markDirectoryUpdated(Catalog.GROUPS, pass + 1L)
          store.markDirectoryUpdated(Catalog.TEACHERS, pass + 1L)
        }
        val save = SystemClock.elapsedRealtime() - start
        val read = SystemClock.elapsedRealtime()
        assertEquals(810, store.scheduleDirectory(ScheduleKind.GROUP).size)
        assertEquals(840, store.scheduleDirectory(ScheduleKind.TEACHER).size)
        val elapsed = SystemClock.elapsedRealtime() - read
        println(
          "RoomRegression v$version pass=$pass saveMs=$save readMs=$elapsed " +
            "pssBeforeKiB=$pss pssAfterKiB=${Debug.getPss()}"
        )
      }
      closeStores()
      val next = if (version == 7) {
        accountStore { UniversityScheduleDb(context) }
      } else {
        accountStore()
      }
      assertEquals(2L, next.directoryUpdatedAt(Catalog.TEACHERS))
      assertEquals(2L, next.directoryUpdatedAt(Catalog.GROUPS))
      assertEquals(
        listOf(groups.last().choice),
        next.universityChoices(Catalog.GROUPS, "Группа-810", 1)
      )
      assertEquals(
        listOf(staff.last().choice),
        next.universityChoices(Catalog.TEACHERS, "Лектор-840")
      )
      closeStores()
    }
  }
}
