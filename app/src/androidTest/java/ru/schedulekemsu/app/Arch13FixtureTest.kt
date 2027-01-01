package ru.schedulekemsu.app

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import ru.schedulekemsu.app.domain.model.AccountType

internal class Arch13FixtureTest {
  @Test
  fun offlineSessionRestoresScrollableScheduleAndDirectory() = runBlocking {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    check(context.packageName == "ru.schedulekemsu.app.storagecheck")
    val account = InstrumentationRegistry.getArguments().getString("arch13")
    require(account == null || account == "A" || account == "B")
    val label = account ?: "A"
    val login = "fixture-arch13-$label"
    val fixture = object : StorageFixture() {}
    if (account == null) {
      fixture.resetStorage()
    }
    try {
      LocalData(context).use { store ->
        check(store.readSession() == null) { "Log out of StorageCheck before seeding" }
        store.saveSession(Session(login, null, null, null, accountType = AccountType.STUDENT))
        store.saveProfile(login, UserProfile(AccountType.STUDENT, "Профиль $label"))
        store.saveOwnGroups(login, listOf(OwnGroup(group.id, group.name, 1, "Тест", null, 1)))
        val faculty = CatalogEntry(Choice(1, "Тест", null), null, null)
        store.saveUniversityCatalog(Catalog.FACULTIES, null, listOf(faculty))
        val groups = (11..70).map { id ->
          CatalogEntry(group.copy(id = id, name = "ТЕСТ-$id"), null, null)
        }
        store.saveUniversityCatalog(Catalog.GROUPS, 1, groups)
        val teachers = listOf(CatalogEntry(teacher, null, null))
        store.saveUniversityCatalog(Catalog.TEACHERS, null, teachers)
        val personal = personalSchedule(label)
        val shared = personalSchedule("Общий").snapshot.copy(
          id = 12,
          name = "ТЕСТ-12",
          personal = false,
        )
        val lecturer = shared.copy(
          id = teacher.id,
          name = teacher.name,
          kind = ScheduleKind.TEACHER,
        )
        store.saveSchedules(
          login,
          listOf(personal, shared.table(), TimeTable(lecturer, shared.table().days)),
        )
      }
      LocalData(context).use { store ->
        assertEquals(login, store.readSession()?.login)
        val table = store.readSchedules(login).first { it.snapshot.personal }
        assertEquals(16, table.days.first().lessons.size)
        assertEquals(60, store.scheduleDirectory(ScheduleKind.GROUP).size)
      }
    } finally {
      // Only an explicit manual run keeps the data for a separate launcher process.
      if (account == null) {
        fixture.resetStorage()
      }
    }
  }

  private fun personalSchedule(label: String): TimeTable {
    val periods = (1..16).joinToString { number ->
      """{"Num":$number,"Description":"08:00–09:35"}"""
    }
    val slots = (1..16).joinToString { number ->
      """"coupleAll$number":[{"DiscName":"Предмет $label $number","PrepName":"${teacher.name}"}]"""
    }
    val body = Json.parseToJsonElement(
      """
      {"result":{"WeekList":[{"DayNum":1,"DayName":"Пн"},{"DayNum":2,"DayName":"Вт"}],
      "CoupleList":[$periods],"Table":{"weekDay1":{$slots},"weekDay2":{$slots}}}}
      """.trimIndent(),
    ).jsonObject
    val monday = mondayOf(kemerovoDay())
    return ScheduleSnapshot(
      group.id,
      group.name,
      ScheduleKind.GROUP,
      Week.ODD,
      body,
      "2026-12-26T10:00:00.000",
      personal = true,
      referenceDay = monday,
      referenceWeek = 1,
      firstDay = monday,
      lastDay = monday + 6,
      receivedAt = System.currentTimeMillis(),
    ).table()
  }
}
