package ru.schedulekemsu.app

import org.junit.Assert.assertEquals
import org.junit.Test

class RoomBadgeLabelTest {
    @Test
    fun cleansOnlyTrailingLessonMarker() {
        assertEquals("Безопасность жизнедеятельности", lessonSubjectLabel("Безопасность жизнедеятельности, зан"))
        assertEquals("Дизайн, п/г\u00A01", lessonSubjectLabel("Дизайн, п/г 1"))
        assertEquals("Физика, занятие 2", lessonSubjectLabel("Физика, занятие 2"))
    }

    @Test
    fun keepsRoomNumbersWhenShorteningVenueNames() {
        assertEquals("7125 Спорт. зал «Барс»", roomBadgeLabel("7125 Спортивный зал \"Барс\""))
        assertEquals("Ауд. №2 КОКБ", roomBadgeLabel("Аудитория №2. Помещение для клинических занятий КОКБ"))
        assertEquals("Пом. №3 ОКБ СМП", roomBadgeLabel("Помещение №3 для клинических занятий ОКБ СМП"))
        assertEquals("Клин. занятия КГКП №5", roomBadgeLabel("Помещение для клинических занятий КГКП №5"))
        assertEquals("8 блочная ауд.", roomBadgeLabel("8 блочная аудитория"))
        assertEquals(
            "Офтальм. №1 · КОКБ, А",
            roomBadgeLabel(
                "Отделение Офтальмологии №1 ГАУЗ \"Кузбасская областная клиническая больница им.С.В. Беляева\" " +
                    "(Лечебный корпус офтальмологический литер А)"
            )
        )
    }

    @Test
    fun shortensKnownNamesAndKeepsOtherVenueNamesReadable() {
        assertEquals("Спорт. зал «Пантера»", roomBadgeLabel("  спортивный зал «Пантера». "))
        assertEquals("Легкоатл. манеж", roomBadgeLabel("Легкоатлетический манеж"))
        assertEquals("2143в", roomBadgeLabel("2143в"))
        assertEquals("Корпус 2, аудитория 305а", roomBadgeLabel("Корпус 2, аудитория 305а"))
    }
}
