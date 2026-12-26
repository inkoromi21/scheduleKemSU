package ru.schedulekemsu.app

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class ScheduleNavigationRoutesTest {
  private val json = Json

  @Test
  fun forScheduleChoiceCreatesTypedRoutesAndRejectsInvalidArguments() {
    val group = ScheduleRoute.forScheduleChoice(
      choice = Choice(42, "  ПИ-251  ", ScheduleKind.GROUP),
      day = 20_810,
      visitId = 5L,
    )
    assertEquals(GroupDestination(42, "ПИ-251", 20_810, 5L), group)

    val teacher = ScheduleRoute.forScheduleChoice(
      choice = Choice(42, " Иванов И. И. ", ScheduleKind.TEACHER),
      day = 20_810,
      visitId = 6L,
    )
    assertEquals(TeacherDestination(42, "Иванов И. И.", 20_810, 6L), teacher)
    assertNotEquals(group, teacher)

    assertNull(
      ScheduleRoute.forScheduleChoice(Choice(0, "ПИ-251", ScheduleKind.GROUP), 20_810, 1L),
    )
    assertNull(
      ScheduleRoute.forScheduleChoice(Choice(-7, "Иванов", ScheduleKind.TEACHER), 20_810, 1L),
    )
    assertNull(
      ScheduleRoute.forScheduleChoice(Choice(12, "3104", ScheduleKind.ROOM), 20_810, 1L),
    )
    assertNull(
      ScheduleRoute.forScheduleChoice(Choice(12, "ИЦТ", null), 20_810, 1L),
    )
  }

  @Test
  fun routeValidationSanitizesOutOfRangeDaysAndNegativeVisitIds() {
    val groupRoute = GroupDestination(id = 42, name = " ПИ-251 ", day = -5, visitId = -3L)
    val groupTarget = groupRoute.toScheduleTarget()
    assertEquals(Choice(42, "ПИ-251", ScheduleKind.GROUP), groupTarget?.choice)
    assertNull(groupTarget?.day)
    assertEquals(0L, groupTarget?.visitId)

    val teacherRoute = TeacherDestination(id = 77, name = "Петров", day = 999_999, visitId = 9L)
    val teacherTarget = teacherRoute.toScheduleTarget()
    assertEquals(Choice(77, "Петров", ScheduleKind.TEACHER), teacherTarget?.choice)
    assertNull(teacherTarget?.day)
    assertEquals(9L, teacherTarget?.visitId)

    assertNull(
      GroupDestination(id = 0, name = "ПИ-251", day = 20_810, visitId = 1L).toScheduleTarget(),
    )
    assertNull(
      TeacherDestination(id = -1, name = "Петров", day = 20_810, visitId = 1L).toScheduleTarget(),
    )
  }

  @Test
  fun allSixTypedRoutesRoundTripThroughKotlinxSerialization() {
    assertEquals(
      OwnRoute,
      json.decodeFromString<OwnRoute>(json.encodeToString(OwnRoute)),
    )
    assertEquals(
      SearchDestination,
      json.decodeFromString<SearchDestination>(json.encodeToString(SearchDestination)),
    )
    assertEquals(
      ProfileRoute,
      json.decodeFromString<ProfileRoute>(json.encodeToString(ProfileRoute)),
    )
    assertEquals(
      SettingsRoute,
      json.decodeFromString<SettingsRoute>(json.encodeToString(SettingsRoute)),
    )

    val group = GroupDestination(id = 42, name = "ПИ-251", day = 20_810, visitId = 3L)
    assertEquals(
      group,
      json.decodeFromString<GroupDestination>(json.encodeToString(group)),
    )

    val teacher = TeacherDestination(id = 77, name = "Иванов И. И.", day = null, visitId = 0L)
    assertEquals(
      teacher,
      json.decodeFromString<TeacherDestination>(json.encodeToString(teacher)),
    )
  }
}
