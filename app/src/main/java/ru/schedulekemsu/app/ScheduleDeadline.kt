package ru.schedulekemsu.app

import java.net.SocketTimeoutException
import kotlinx.coroutines.withTimeoutOrNull

/** Only the local deadline becomes a transient error. Parent cancellation still propagates. */
internal suspend fun <Result : Any> awaitScheduleResult(
  timeoutMillis: Long = 60_000L,
  load: suspend () -> Result,
): Result = withTimeoutOrNull(timeoutMillis) { load() } ?: throw EiosTransientFailure().also {
  it.initCause(SocketTimeoutException())
}
