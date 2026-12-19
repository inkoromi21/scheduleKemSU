package ru.schedulekemsu.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ParticipantLinksTest {
    private val teacher = ScheduleKind.TEACHER
    private val group = ScheduleKind.GROUP

    @Test fun spacesTeacherInitialsAcrossSchedules() {
        for (name in listOf("Бохан В.К.", "Бохан В. К.", "Бохан В.  К.")) {
            assertEquals("Бохан В. К.", name.withSpacedInitials())
            assertEquals("Бохан В. К.", name.abbreviatedTeacherName())
        }
        assertEquals("Ли Анна Викторовна", "Ли Анна Викторовна".withSpacedInitials())
    }

    @Test fun resolvesEachTeacherSeparately() {
        val people = listOf(Choice(41, "Семёнов Иван Ильич", teacher), Choice(52, "Ли А. В.", teacher))
        val links = "Семенов И.И.; Ли А.В.".participantNames()
        assertEquals(people, links.map { participantMatches(it, teacher, people).single() })
    }

    @Test fun rejectsAmbiguousInitialsEvenWithExactAbbreviatedEntry() {
        val people = listOf(Choice(41, "Петров И.И.", teacher), Choice(52, "Петров Иван Игоревич", teacher))
        assertEquals(2, participantMatches("Петров И.И.", teacher, people).size)
        assertEquals(52, participantMatches("Петров Иван Игоревич", teacher, people).single().id)
        assertNull(participantMatches("Петров И.И.", teacher, people + people).singleOrNull())
    }

    @Test fun matchesEachGroupByIdWithoutGuessing() {
        val groups = listOf(Choice(11, "ПИ-251", group), Choice(12, "ПИ-252", group), Choice(13, "ПИ-253", group))
        val links = "ПИ-251, пи-252 / ПИ-253".participantNames()
        assertEquals(groups, links.map { participantMatches(it, group, groups + groups).single() })
        assertNull(participantMatches("ПИ-251", group, groups + Choice(14, "ПИ-251", group)).singleOrNull())
    }

    @Test fun resolvesGroupLinkWhenDashSpacingDiffersFromDirectoryName() {
        val choice = Choice(11, "ПИ-251", group)

        assertEquals(listOf(choice), participantMatches("ПИ – 251", group, listOf(choice)))
    }

    @Test fun ignoresInvalidIdsAndWrongDirectory() {
        val choices = listOf(Choice(0, "ПИ-251", group), Choice(7, "ПИ-251", teacher))
        assertEquals(emptyList<Choice>(), participantMatches("ПИ-251", group, choices))
        assertEquals(emptyList<Choice>(), participantMatches("", group, choices))
    }
}
