package ru.schedulekemsu.app

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import ru.schedulekemsu.app.domain.model.AccountIdentity
import ru.schedulekemsu.app.domain.model.AccountType
import ru.schedulekemsu.app.domain.model.EiosAuthPhase
import ru.schedulekemsu.app.domain.model.EiosAuthProblem
import ru.schedulekemsu.app.presentation.schedule.ScheduleDayRequest
import ru.schedulekemsu.app.presentation.schedule.ScheduleDisplay
import ru.schedulekemsu.app.presentation.schedule.ScheduleRefreshSlot
import ru.schedulekemsu.app.presentation.schedule.ScheduleSection
import ru.schedulekemsu.app.presentation.schedule.ScheduleVisit
import ru.schedulekemsu.app.presentation.schedule.withDayResult
import ru.schedulekemsu.app.presentation.schedule.withOpenedSchedule
import ru.schedulekemsu.app.presentation.schedule.withRefreshWarning
import ru.schedulekemsu.app.presentation.schedule.withScheduleFailure
import ru.schedulekemsu.app.presentation.schedule.withScheduleRefreshFinished
import ru.schedulekemsu.app.presentation.schedule.withScheduleRefreshSlotStarted

internal class OperationFailureTest {
  private val day = 20_810
  private val account = AccountIdentity("a", AccountType.STUDENT)

  private fun Exception.failure(phase: EiosAuthPhase = EiosAuthPhase.READY) =
    failureFor(FailedOperation.GROUP, false, phase)

  @Test
  fun transportAndServiceErrorsNeverRequestRecovery() {
    val failures = listOf(
      EiosAuthFailure(EiosAuthProblem.OFFLINE) to NetworkFailureKind.OFFLINE,
      EiosTransientFailure().apply { initCause(SocketTimeoutException()) } to
        NetworkFailureKind.TIMEOUT,
      EiosTransientFailure().apply { initCause(UnknownHostException()) } to
        NetworkFailureKind.DNS,
      IOException("private") to NetworkFailureKind.IO,
      EiosAuthFailure(EiosAuthProblem.SERVICE_UNAVAILABLE, http = NetworkHttpInfo(408)) to
        NetworkFailureKind.REQUEST_TIMEOUT,
      EiosRefreshFailure(EiosHttpFailure(NetworkHttpInfo(503))) to NetworkFailureKind.SERVER,
      EiosInvalidResponse(NetworkHttpInfo(200)) to NetworkFailureKind.INVALID_RESPONSE,
      EiosHttpFailure(NetworkHttpInfo(404)) to NetworkFailureKind.NOT_FOUND
    )
    for ((error, kind) in failures) {
      val result = error.failure(EiosAuthPhase.RECOVERY_REQUIRED)
      assertEquals(kind, result.category)
      assertNull(result.recovery)
      assertEquals(
        kind == NetworkFailureKind.SERVER,
        result.message == "ЭИОС временно недоступна."
      )
      assertFalse(result.toString().contains("private"))
    }
  }

  @Test
  fun pauseAndNestedHttpFailureKeepOnlySafeFields() {
    val pause = NetworkPaused(NetworkTarget.API, 45000L, NetworkHttpInfo(429, "private"))
    val result = EiosRefreshFailure(pause).failure()
    assertTrue(result.paused)
    assertNull(result.recovery)
    assertEquals(429, result.status)
    assertEquals("NetworkPaused", result.causeType)
    assertFalse(result.toString().contains("private"))
    assertTrue(result.message.contains("ограничено"))
    assertEquals(45000L, pause.remainingMillis)
    val denied = EiosSessionUnavailable(
      http = NetworkHttpInfo(403)
    ).failure(EiosAuthPhase.RECOVERY_REQUIRED)
    assertEquals("ЭИОС отказала в доступе.", denied.message)
    assertNull(denied.recovery)
  }

  @Test
  fun onlyConfirmedAuthStateRequestsRecovery() {
    val http = NetworkHttpInfo(401)
    val read = EiosHttpFailure(http).failure()
    val login = EiosAuthFailure(EiosAuthProblem.PASSWORD_REJECTED, http = http)
      .failureFor(FailedOperation.AUTH, false, EiosAuthPhase.SIGNED_OUT)
    assertNotEquals(login.message, read.message)
    assertNull(read.recovery)
    assertEquals(EiosAuthProblem.PASSWORD_REJECTED.message, login.message)
    assertEquals(
      EiosAuthPhase.CODE_REQUIRED,
      EiosRecoveryCodeRequired().failure(EiosAuthPhase.CODE_REQUIRED).recovery
    )
    assertEquals(
      EiosAuthPhase.PASSWORD_REQUIRED,
      EiosAuthFailure(
        EiosAuthProblem.PASSWORD_REJECTED
      ).failure(EiosAuthPhase.PASSWORD_REQUIRED).recovery
    )
    assertEquals(
      EiosAuthPhase.RECOVERY_REQUIRED,
      EiosAuthFailure(
        EiosAuthProblem.SESSION_EXPIRED,
        http = http
      ).failure(EiosAuthPhase.RECOVERY_REQUIRED).recovery
    )
  }

  @Test
  fun deadlineIsTimeoutAndParentCancellationEscapes() = runBlocking {
    val error = runCatching {
      awaitScheduleResult<Unit>(0L) { fail() }
    }.exceptionOrNull() as Exception
    assertEquals(NetworkFailureKind.TIMEOUT, error.failure().category)
    assertNull(error.failure().recovery)
    val cancelled = CancellationException()
    val thrown = runCatching { awaitScheduleResult<Unit> { throw cancelled } }.exceptionOrNull()
    assertTrue(thrown is CancellationException)
    assertSame(cancelled, runCatching { IOException(cancelled).failure() }.exceptionOrNull())
  }

  private fun cached(kind: ScheduleKind, personal: Boolean) {
    val table =
      TimeTable(
        ScheduleSnapshot(
          7,
          "Test",
          kind,
          Week.ODD,
          JsonObject(emptyMap()),
          "",
          personal = personal,
          referenceDay = day,
          firstDay = day,
          lastDay = day,
          receivedAt = 123L
        ),
        emptyList()
      )
    val key = table.choice.key
    val target = ScheduleDayRequest(key, mondayOf(day))
    val other = ScheduleKind.GROUP to 12
    val screen = ScheduleDisplay(
      hasSession = true,
      section = ScheduleSection.OWN,
    ).withAccount(account)
      .copy(
        schedule = table,
        saved = listOf(table),
        scheduleVisit = if (personal) {
          null
        } else {
          ScheduleVisit(1, day, table.choice)
        },
      )
      .withRefreshWarning(other, "other")
      .withScheduleRefreshSlotStarted(key, target, ScheduleRefreshSlot.MANUAL, true)
    val failed = screen.withScheduleFailure(target, day, ScheduleRefreshSlot.MANUAL, "failed")
      .withScheduleRefreshFinished(key, target, ScheduleRefreshSlot.MANUAL)
    val ui = failed
    assertSame(table, ui.visibleSchedule)
    assertEquals(123L, ui.saved.single().snapshot.receivedAt)
    assertEquals("failed", ui.refreshMessages[key])
    assertTrue(ui.manualRefreshes.isEmpty())
    assertFalse(ui.isLoadingForDay(day))
    assertFalse(ui.needsEnsureForDay(day))
    assertSame(
      failed,
      failed.withScheduleFailure(
        target.copy(key = other),
        day,
        ScheduleRefreshSlot.MANUAL,
        "late"
      )
    )
    val success = failed.withRefreshWarning(key, null)
    assertEquals(mapOf(other to "other"), success.refreshMessages)
    assertEquals(setOf(other), success.refreshErrors)
    assertTrue(failed.withAccount(AccountIdentity("b")).refreshMessages.isEmpty())
  }

  @Test
  fun personalCacheSurvivesRefreshFailure() = cached(ScheduleKind.GROUP, true)

  @Test
  fun teacherCacheSurvivesRefreshFailure() = cached(ScheduleKind.TEACHER, false)

  @Test
  fun groupCacheSurvivesRefreshFailure() = cached(ScheduleKind.GROUP, false)

  @Test
  fun missingWeekStopsAutomaticRetryAndKeepsOtherWeeksIndependent() {
    val choice = Choice(1, "Group", ScheduleKind.GROUP)
    val target = ScheduleDayRequest(choice.key, mondayOf(day))
    val next = target.copy(weekStart = target.weekStart + 7)
    val state = ScheduleDisplay(
      hasSession = true,
      section = ScheduleSection.OWN,
    ).withAccount(account)
      .withOpenedSchedule(null, ScheduleVisit(1, day, choice))
      .withScheduleFailure(target, day, ScheduleRefreshSlot.DAY, "missing")
    assertFalse(state.needsEnsureForDay(day))
    assertTrue(state.needsEnsureForDay(day + 7))
    assertEquals("missing", state.dayMessages[target])
    assertTrue(state.refreshErrors.isEmpty())
    assertEquals(
      mapOf(next to "next"),
      state.withDayResult(next, "next").withDayResult(target, null).dayMessages
    )
    assertTrue(state.withAccount(null).dayMessages.isEmpty())
  }

  @Test
  fun storageFailureReportsLocalStorageMessageInsteadOfGenericNetworkError() {
    val ioStorage = authStorageUnavailable(IOException("secret-file"))
    val result = ioStorage.failureFor(
      FailedOperation.PERSONAL,
      cached = true,
      phase = EiosAuthPhase.READY,
    )
    assertEquals(NetworkFailureKind.STORAGE, result.category)
    assertEquals("AuthStorageUnavailable", result.exceptionType)
    assertEquals("IOException", result.causeType)
    assertTrue(result.cached)
    assertEquals(
      "Не удалось обратиться к локальному хранилищу. Попробуйте ещё раз.",
      result.message,
    )
    assertTrue(result.retryable)
    assertFalse(result.toString().contains("secret-file"))

    val corruptStorage = authStorageUnavailable(
      SerializationException("{\"token\":\"secret-tok\"}"),
    )
    val cacheRead = corruptStorage.cacheReadFailure(cached = true)
    assertEquals(NetworkFailureKind.STORAGE, cacheRead.category)
    assertEquals("SerializationException", cacheRead.causeType)
    assertEquals("Не удалось прочитать сохранённое расписание.", cacheRead.message)
    assertFalse(cacheRead.toString().contains("secret-tok"))

    val lost = authSessionLost(AEADBadTagException())
    val lostFailure = lost.failureFor(
      FailedOperation.AUTH,
      cached = false,
      phase = EiosAuthPhase.SIGNED_OUT,
    )
    assertEquals(NetworkFailureKind.STORAGE, lostFailure.category)
    assertEquals("AuthSessionLost", lostFailure.exceptionType)
    assertEquals("AEADBadTagException", lostFailure.causeType)
    assertEquals(AuthSessionLost().message, lostFailure.message)
    assertFalse(lostFailure.retryable)
    assertNotEquals(result.message, lostFailure.message)
    assertEquals("storage_unavailable", ProfileDiagnostics.failure(ioStorage))
    assertEquals("session_lost", ProfileDiagnostics.failure(lost))
    assertEquals("storage_failure", ProfileDiagnostics.failure(LocalStorageFailure()))
  }

  @Test
  fun cyclicStorageCauseTerminatesWithoutStackOverflow() {
    val first = LocalStorageFailure()
    val second = AuthStorageUnavailable()
    first.initCause(second)
    second.initCause(first)

    val sanitized = sanitizeLocalStorageCause(first)
    assertTrue(sanitized is IllegalStateException)
    assertEquals("Local storage error", sanitized.message)
    assertNull(sanitized.cause)
  }
}
