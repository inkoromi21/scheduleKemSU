package ru.schedulekemsu.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

internal class DirectoryStorageTest : StorageFixture() {
    @Test fun partialDirectorySurvivesReopenAndOnlyFullSnapshotRetiresMissingRows(): Unit = runBlocking {
        var now = 1_000_000L
        val clock = object : NetworkClock by SystemNetworkClock {
            override fun epochMillis() = now
        }
        val account = Session("fixture-a", "a", "r", null, accountType = AccountType.STUDENT,
            cookies = listOf("accessToken=a; Path=/; Secure", "refreshToken=r; Path=/; Secure"))
        val round = AtomicInteger()
        val calls = ConcurrentLinkedQueue<String>()
        val fixture = object : EiosApiTestSupport() {
            fun api() = testApi(browser = true) { request ->
                val method = request.url.encodedPath.substringAfterLast('/')
                calls.add(method)
                val body = when (method) {
                    "teacherList2" -> """{"teacherList":[{"prepId":3,"fio":"Иванов"}]}"""
                    "facultyList" -> """{"result":[{"Id":1,"Faculty":"А"},{"Id":2,"Faculty":"Б"}]}"""
                    "groupList" -> when (request.url.parameters["facultyId"]) {
                        "1" -> if (round.get() == 0) """{"result":[{"Id":11,"GroupName":"Г-1"}]}"""
                            else """{"result":[{"Id":12,"GroupName":"Г-2"}]}"""
                        "2" -> when (round.get()) {
                            0 -> """{"result":[{"Id":21,"GroupName":"Г-3"}]}"""
                            1 -> "{}"
                            else -> """{"result":[]}"""
                        }
                        else -> error("Missing faculty")
                    }
                    else -> error("Unexpected request")
                }
                Response(200, body)
            }
        }
        try {
            val store = accountStore()
            store.saveSession(account)
            val repo = scheduleRepository(fixture.api(), local = store, clock = clock)
            repo.session = account
            assertTrue(store.scheduleDirectory(ScheduleKind.GROUP).isEmpty())
            assertTrue(repo.loadScheduleDirectory(Catalog.TEACHERS))
            assertTrue(repo.loadScheduleDirectory(Catalog.GROUPS))
            assertEquals("Иванов", store.scheduleDirectory(ScheduleKind.TEACHER).single().choice.name)
            assertEquals(setOf("А", "Б"), store.scheduleDirectory(ScheduleKind.GROUP).map { it.faculty }.toSet())
            val first = now
            assertEquals(first, store.directoryUpdatedAt(Catalog.GROUPS))
            now += 86_400_000L
            round.incrementAndGet()
            assertTrue(runCatching { repo.loadScheduleDirectory(Catalog.GROUPS) }.isFailure)
            assertEquals(first, store.directoryUpdatedAt(Catalog.GROUPS))
            closeStores()
            val reopened = accountStore()
            reopened.readSession()
            suspend fun ids() = reopened.scheduleDirectory(ScheduleKind.GROUP).map { it.choice.id }.toSet()
            assertEquals(setOf(11, 12, 21), ids())
            round.incrementAndGet()
            val next = scheduleRepository(fixture.api(), local = reopened, clock = clock)
            next.session = account
            assertTrue(next.loadScheduleDirectory(Catalog.GROUPS))
            assertEquals(setOf(12), ids())
            assertEquals(now, reopened.directoryUpdatedAt(Catalog.GROUPS))
            val count = calls.size
            assertFalse(next.loadScheduleDirectory(Catalog.GROUPS))
            assertEquals(count, calls.size)
            assertEquals(1, calls.count { it == "teacherList2" })
            assertEquals(3, reopened.scheduleDirectory(ScheduleKind.TEACHER).single().choice.id)
        } finally {
            fixture.closeApis()
        }
    }
}
