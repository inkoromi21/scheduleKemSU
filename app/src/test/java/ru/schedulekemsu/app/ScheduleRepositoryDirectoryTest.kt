package ru.schedulekemsu.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.junit.Assert.*
import org.junit.Test
import ru.schedulekemsu.app.presentation.ScheduleSearchController
import ru.schedulekemsu.app.ui.schedule.ScheduleSearchCategory
import ru.schedulekemsu.app.ui.state.ScheduleSection
import ru.schedulekemsu.app.ui.state.ScreenState
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.hours

internal class ScheduleRepositoryDirectoryTest : EiosApiTestSupport() {
    private val account = Session("tester", "access", null, null, accountType = AccountType.STUDENT)
    private val clock = FakeNetworkClock(1_000_000)
    private val network = NetworkCoordinator(clock = clock, jitter = { 0 })
    private val screen = MutableStateFlow(
        ScreenState(ready = true, hasSession = true, section = ScheduleSection.OWN).withAccount(account)
    )
    private var online = true
    private val faculties = (1..5).joinToString(",", """{"result":[""", "]}") {
        """{"Id":$it,"Faculty":"И-$it"}"""
    }

    private fun repository(handler: suspend (Request) -> Response) =
        scheduleRepository(testApi(coordinator = network, responder = handler), clock = clock)
            .also { it.session = account }

    private fun CoroutineScope.search(repo: ScheduleRepository) =
        ScheduleSearchController(screen, this, repo, network, { EmptyCoroutineContext }, { online })

    private suspend fun ScheduleSearchController.finish() {
        activeRequests().forEach { it.join() }
        assertTrue(screen.value.directoryLoading.isEmpty())
    }

    @Test fun participantBudgetIncludesLocalLookupAndLeavesSharedJobRunning() = runBlocking {
        val timer = DeadlineDispatcher(coroutineContext)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val repo = repository {
            entered.complete(Unit)
            release.await()
            Response(200, """{"teacherList":[]}""")
        }
        val controller = CoroutineScope(coroutineContext + timer).search(repo)
        val producer = controller.loadDirectory(Catalog.TEACHERS, NetworkPriority.SYNC)!!
        entered.await()
        val waiting = CompletableDeferred<Unit>()
        val lookup = async(timer) {
            runCatching {
                controller.lookupParticipant(ScheduleKind.TEACHER) {
                    timer.advanceBy(40_000)
                    waiting.complete(Unit)
                    emptyList()
                }
            }.exceptionOrNull()
        }
        waiting.await()
        timer.advanceBy(20_000)
        assertTrue(lookup.await() is EiosTransientFailure)
        assertTrue(producer.isActive)
        release.complete(Unit)
        producer.join()
        assertTrue(screen.value.directoryErrors.isEmpty())
    }

    @Test fun foregroundTimeoutKeepsCompletedFacultiesAndRetryFinishesSnapshot() = runBlocking {
        val timer = DeadlineDispatcher(coroutineContext)
        val blocked = CompletableDeferred<Unit>()
        val calls = ConcurrentLinkedQueue<Int>()
        val repo = repository { request ->
            val id = request.url.parameters["facultyId"]?.toInt()
            if (id == null) Response(200, faculties) else {
                calls.add(id)
                if (id == 5 && blocked.complete(Unit)) awaitCancellation()
                Response(200, """{"result":[{"Id":$id,"GroupName":"Г-$id"}]}""")
            }
        }
        val controller = CoroutineScope(coroutineContext + timer).search(repo)
        val job = controller.loadDirectory(Catalog.GROUPS)!!
        blocked.await()
        timer.advanceBy(59_999)
        assertTrue(job.isActive)
        timer.advanceBy(1)
        job.join()
        assertTrue(screen.value.directoryLoading.isEmpty())
        assertEquals(NetworkFailureKind.TIMEOUT, NetworkFailure.classify(controller.lastFailure(Catalog.GROUPS)!!).kind)
        assertTrue(screen.value.directories.getValue(Catalog.GROUPS).any { it.choice.id == 1 })
        controller.loadDirectory(Catalog.GROUPS)!!.join()
        assertEquals(1, calls.count { it == 1 })
        assertEquals(2, calls.count { it == 5 })
        assertEquals(5, screen.value.directories.getValue(Catalog.GROUPS).size)
        assertFalse(repo.loadScheduleDirectory(Catalog.GROUPS))
    }

    @Test fun interactiveDeadlineDoesNotCancelBackgroundOwner() = runBlocking {
        val timer = DeadlineDispatcher(coroutineContext)
        val entered = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val repo = repository {
            calls.incrementAndGet()
            entered.complete(Unit)
            awaitCancellation()
        }
        val controller = CoroutineScope(coroutineContext + timer).search(repo)
        val producer = controller.loadDirectory(Catalog.TEACHERS, NetworkPriority.SYNC)!!
        entered.await()
        val waiter = controller.loadDirectory(Catalog.TEACHERS)!!
        kotlinx.coroutines.yield()
        timer.advanceBy(60_000)
        waiter.join()
        assertTrue(producer.isActive)
        assertTrue(screen.value.directoryLoading.isEmpty())
        assertTrue(Catalog.TEACHERS in screen.value.directoryErrors)
        timer.advanceBy(119_999)
        assertTrue(producer.isActive)
        timer.advanceBy(1)
        producer.join()
        assertEquals(1, calls.get())
        assertEquals(NetworkFailureKind.TIMEOUT, NetworkFailure.classify(controller.lastFailure(Catalog.TEACHERS)!!).kind)
        assertTrue(controller.activeRequests().isEmpty())
    }

    @Test fun diagnosticsOnlyExposeKnownShapeAndCounts() {
        val json = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"success":true,"SyntheticUser_123":"secret","result":[{"SyntheticUser_123":1,"message":"secret"}]}"""
        ) as kotlinx.serialization.json.JsonObject
        val summary = diagnosticSummary(json)
        val shape = diagnosticShape(json).joinToString()
        assertTrue(summary.contains("success"))
        assertTrue(summary.contains("unknown=1"))
        assertTrue(shape.contains("root.result[].message: primitive"))
        assertFalse((summary + shape).contains("SyntheticUser_123"))
        assertFalse((summary + shape).contains("secret"))
    }

    @Test fun reconnectDuringFailedPublicationRetriesOnce() = reconnectDuringPublication(false)

    @Test fun reconnectDuringSuccessfulPublicationDoesNotReload() = reconnectDuringPublication(true)

    @Test fun accountChangeDropsPendingReconnect() = reconnectDuringPublication(false, switchAccount = true)

    private fun reconnectDuringPublication(success: Boolean, switchAccount: Boolean = false) = runBlocking {
        val publishing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val repo = repository { request ->
            if (request.url.encodedPath.endsWith("/facultyList")) Response(200, """{"result":[]}""")
            else if (calls.incrementAndGet() == 1 && !success) Response(200, "{}")
            else Response(200, """{"teacherList":[]}""")
        }
        var reads = 0
        val controller = ScheduleSearchController(screen, this, repo, network, { EmptyCoroutineContext }, { online },
            readLocal = { kind ->
                if (kind == ScheduleKind.TEACHER && ++reads == 2) {
                    online = false
                    publishing.complete(Unit)
                    release.await()
                }
                repo.scheduleDirectory(kind)
            })
        controller.openScheduleSearch()
        publishing.await()
        val first = controller.activeRequests()
        online = true
        repeat(2) { controller.refreshVisibleDirectories() }
        assertEquals(1, calls.get())
        if (switchAccount) {
            controller.cancelDirectories()
            repo.session = Session("other", "next", null, null, accountType = AccountType.STUDENT)
            screen.value = screen.value.withAccount(repo.session)
        }
        release.complete(Unit)
        first.forEach { it.join() }
        controller.finish()
        assertEquals(if (success || switchAccount) 1 else 2, calls.get())
        assertTrue(screen.value.directoryErrors.isEmpty())
    }

    @Test fun failedForcedUpdateSurvivesCacheHitUntilSuccessfulRetry() = runBlocking {
        val calls = AtomicInteger()
        val repo = repository {
            if (calls.incrementAndGet() == 2) Response(200, "{}")
            else Response(200, """{"teacherList":[{"prepId":7,"fio":"Test"}]}""")
        }
        val controller = search(repo)
        val catalog = Catalog.TEACHERS
        controller.loadDirectory(catalog)!!.join()
        controller.loadDirectory(catalog, force = true)!!.join()
        val warning = screen.value.directoryErrors.getValue(catalog)
        assertEquals("Не удалось получить данные ЭИОС.", warning)
        assertEquals(7, screen.value.directories.getValue(catalog).single().choice.id)
        clock.advanceBy(1.hours)
        controller.loadDirectory(catalog)!!.join()
        assertEquals(2, calls.get())
        assertEquals(warning, screen.value.directoryErrors[catalog])
        controller.retryDirectories(ScheduleSearchCategory.TEACHERS)
        controller.finish()
        assertNull(controller.lastFailure(catalog))
        assertTrue(screen.value.directoryErrors.isEmpty())
        assertEquals(3, calls.get())
    }

    @Test fun partialLoadPublishesLastBatchAndOnlyRetriesMissingFaculty() = runBlocking {
        val calls = ConcurrentLinkedQueue<Int>()
        val repo = repository { request ->
            val id = request.url.parameters["facultyId"]?.toInt()
            if (id == null) Response(200, faculties) else {
                calls.add(id)
                if (id == 2 && calls.count { it == 2 } == 1) Response(200, "{}")
                else Response(200, """{"result":[{"Id":$id,"GroupName":"Г-$id"}]}""")
            }
        }
        val controller = search(repo)
        controller.loadDirectory(Catalog.GROUPS)!!.join()
        val partial = screen.value.directories.getValue(Catalog.GROUPS)
        assertEquals(setOf(1, 3, 4, 5), partial.map { it.choice.id }.toSet())
        assertTrue(partial.all { it.faculty == "И-${it.choice.id}" })
        assertTrue(controller.lastFailure(Catalog.GROUPS)?.cause is SerializationException)
        assertTrue(Catalog.GROUPS in screen.value.directoryErrors)
        controller.retryDirectories(ScheduleSearchCategory.GROUPS)
        controller.finish()
        assertEquals(listOf(1, 2, 2, 3, 4, 5), calls.sorted())
        assertEquals(5, screen.value.directories.getValue(Catalog.GROUPS).size)
        assertNull(controller.lastFailure(Catalog.GROUPS))
        assertTrue(screen.value.directoryErrors.isEmpty())
        assertFalse(repo.loadScheduleDirectory(Catalog.GROUPS))
    }

    @Test fun reopeningRecoversTeachersAndHonorsEmptyGroupsAndTtl() = runBlocking {
        val teachers = AtomicInteger()
        val institutes = AtomicInteger()
        val repo = repository { request ->
            when (request.url.encodedPath.substringAfterLast('/')) {
                "teacherList" -> when (teachers.incrementAndGet()) {
                    1, 3 -> Response(200, "{}")
                    2 -> Response(200, """{"teacherList":[{"prepId":7,"fio":"Иванов"}]}""")
                    else -> Response(200, """{"teacherList":[]}""")
                }
                "facultyList" -> {
                    institutes.incrementAndGet()
                    Response(200, """{"result":[]}""")
                }
                else -> error("Unexpected directory request")
            }
        }
        val controller = search(repo)
        assertEquals(0, teachers.get() + institutes.get())
        suspend fun reopen() {
            controller.closeScheduleSearch()
            controller.openScheduleSearch()
            controller.finish()
        }
        reopen()
        assertEquals(setOf(Catalog.TEACHERS), screen.value.directoryErrors.keys)
        assertTrue(screen.value.directories.getValue(Catalog.GROUPS).isEmpty())
        controller.updateScheduleSearchQuery("Ива")
        reopen()
        assertEquals("Ива", screen.value.scheduleSearchQuery)
        assertTrue(screen.value.directoryErrors.isEmpty())
        clock.advanceBy(23.hours)
        reopen()
        assertEquals(2, teachers.get())
        assertEquals(1, institutes.get())
        clock.advanceBy(1.hours)
        online = false
        screen.value = screen.value.copy(directories = emptyMap())
        reopen()
        assertEquals(2, teachers.get())
        assertEquals(7, screen.value.directories.getValue(Catalog.TEACHERS).single().choice.id)
        online = true
        controller.refreshVisibleDirectories()
        controller.finish()
        assertEquals(3, teachers.get())
        assertTrue(Catalog.TEACHERS in screen.value.directoryErrors)
        assertEquals(7, screen.value.directories.getValue(Catalog.TEACHERS).single().choice.id)
        reopen()
        assertTrue(screen.value.directories.getValue(Catalog.TEACHERS).isEmpty())
        assertTrue(screen.value.directoryErrors.isEmpty())
        assertEquals(4, teachers.get())
        assertEquals(2, institutes.get())
    }

    @Test fun restoredSessionOnlyRefreshesVisibleSearch() = runBlocking {
        val calls = AtomicInteger()
        val repo = repository {
            calls.incrementAndGet()
            Response(200, """{"teacherList":[],"result":[]}""")
        }
        val controller = search(repo)
        repo.session = account.withPasswordRejected()
        controller.openScheduleSearch()
        controller.finish()
        assertEquals(0, calls.get())
        controller.closeScheduleSearch()
        repo.session = account
        controller.refreshVisibleDirectories()
        controller.finish()
        assertEquals(0, calls.get())
        controller.openScheduleSearch()
        controller.finish()
        assertEquals(2, calls.get())
        assertTrue(screen.value.directoryErrors.isEmpty())
    }

    @Test fun signedOutAccountCannotPublishLateFailure() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val repo = repository {
            entered.complete(Unit)
            release.await()
            Response(200, """{"teacherList":[{"prepId":1,"fio":"Старый"}]}""")
        }
        val controller = search(repo)
        val job = controller.loadDirectory(Catalog.TEACHERS)!!
        entered.await()
        repo.session = null
        screen.value = ScreenState(ready = true)
        release.complete(Unit)
        job.join()
        assertEquals(ScreenState(ready = true), screen.value)
    }

    @Test fun forbiddenStopsBeforeNextFacultyBatch() = runBlocking {
        val ids = ConcurrentLinkedQueue<Int>()
        val repo = repository { request ->
            val id = request.url.parameters["facultyId"]?.toInt()
            if (id == null) Response(200, faculties) else {
                ids.add(id)
                Response(403, "{}")
            }
        }
        val error = runCatching { repo.loadScheduleDirectory(Catalog.GROUPS) }.exceptionOrNull()
        assertTrue(error is EiosError)
        assertTrue(ids.isNotEmpty() && ids.all { it <= 3 })
    }

    @Test fun rateLimitBlocksFurtherDirectoryRequests() = runBlocking {
        val calls = AtomicInteger()
        val repo = repository {
            calls.incrementAndGet()
            Response(429, "{}", retryAfter = "900")
        }
        assertTrue(runCatching { repo.loadScheduleDirectory(Catalog.GROUPS) }.isFailure)
        val failure = runCatching { repo.loadScheduleDirectory(Catalog.TEACHERS) }.exceptionOrNull()
        assertTrue(failure is NetworkPaused)
        assertEquals(1, calls.get())
    }

    @Test fun tabsAndRepeatedLoadShareJobAndCancellationReleasesIt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val repo = repository {
            calls.incrementAndGet()
            entered.complete(Unit)
            awaitCancellation()
        }
        val controller = search(repo)
        val job = controller.loadDirectory(Catalog.TEACHERS)!!
        entered.await()
        controller.updateScheduleSearchCategory(ScheduleSearchCategory.GROUPS)
        controller.updateScheduleSearchCategory(ScheduleSearchCategory.TEACHERS)
        controller.closeScheduleSearch()
        assertSame(job, controller.loadDirectory(Catalog.TEACHERS))
        job.cancelAndJoin()
        assertEquals(1, calls.get())
        assertTrue(controller.activeRequests().isEmpty())
        assertTrue(screen.value.directoryLoading.isEmpty())
        assertTrue(screen.value.directoryErrors.isEmpty())
    }

    @Test fun cancelledParentNeverStartsOrLeavesLoading() = runBlocking {
        val repo = repository { error("No request expected") }
        val controller = CoroutineScope(Job().apply { cancel() }).search(repo)
        val job = controller.loadDirectory(Catalog.TEACHERS)!!
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(controller.activeRequests().isEmpty())
        assertTrue(screen.value.directoryLoading.isEmpty())
    }

    @Test fun accountChangeRejectsLatePublicationAndOldCleanup() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val repo = repository {
            if (calls.incrementAndGet() == 1) {
                entered.complete(Unit)
                release.await()
            }
            Response(200, """{"teacherList":[{"prepId":7,"fio":"Иванов"}]}""")
        }
        val controller = search(repo)
        val old = controller.loadDirectory(Catalog.TEACHERS)!!
        entered.await()
        controller.cancelDirectories()
        repo.session = Session("second", "next", null, null, accountType = AccountType.STUDENT)
        screen.value = screen.value.withAccount(repo.session).copy(directories = emptyMap())
        val replacement = controller.loadDirectory(Catalog.TEACHERS)!!
        release.complete(Unit)
        old.join()
        replacement.join()
        assertTrue(old.isCancelled)
        assertEquals(2, calls.get())
        assertTrue(screen.value.directoryErrors.isEmpty())
        assertTrue(screen.value.directoryLoading.isEmpty())
        assertEquals(7, screen.value.directories.getValue(Catalog.TEACHERS).single().choice.id)
    }
}
