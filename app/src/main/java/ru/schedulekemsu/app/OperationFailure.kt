package ru.schedulekemsu.app

import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStoreException
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException

internal enum class FailedOperation { CACHE_READ, PERSONAL, GROUP, TEACHER, DAY, TEACHERS, GROUPS, PROFILE, AUTH }

internal class UnconfirmedSchedule : EiosError("Это расписание пока недоступно через ЭИОС.")

private const val LOCAL_STORAGE_MESSAGE =
  "Не удалось обратиться к локальному хранилищу. Попробуйте ещё раз."

/** Preserves a sanitized local storage failure cause without exposing sensitive payloads. */
internal class LocalStorageFailure : Exception(LOCAL_STORAGE_MESSAGE)

internal fun authStorageUnavailable(cause: Throwable? = null): AuthStorageUnavailable =
  AuthStorageUnavailable().apply {
    cause?.let { initCause(sanitizeLocalStorageCause(it)) }
  }

internal fun authSessionLost(cause: Throwable? = null): AuthSessionLost = AuthSessionLost().apply {
  cause?.let { initCause(sanitizeLocalStorageCause(it)) }
}

private fun storageFailureMessage(operation: FailedOperation, chain: List<Throwable>): String =
  when {
    chain.any { it is AuthSessionLost } -> requireNotNull(AuthSessionLost().message)
    operation == FailedOperation.AUTH -> requireNotNull(AuthStorageUnavailable().message)
    else -> LOCAL_STORAGE_MESSAGE
  }

internal fun sanitizeLocalStorageCause(error: Throwable): Throwable {
  if (error is CancellationException) {
    throw error
  }
  return when (error) {
    is AuthStorageUnavailable, is AuthSessionLost, is LocalStorageFailure ->
      error.cause?.let(::sanitizeLocalStorageCause)
        ?: IllegalStateException("Local storage error")

    is SerializationException -> SerializationException("Invalid local storage payload")

    is IOException -> IOException("Local storage I/O error")

    is IllegalArgumentException -> IllegalArgumentException("Invalid local storage argument")

    is IllegalStateException -> IllegalStateException("Invalid local storage state")

    is SecurityException -> SecurityException("Local storage security error")

    is AEADBadTagException -> AEADBadTagException()

    is KeyStoreException -> KeyStoreException("Local storage key error")

    is GeneralSecurityException -> {
      if (error.javaClass.simpleName == "KeyPermanentlyInvalidatedException" &&
        error.cause == null &&
        error.suppressed.isEmpty()
      ) {
        error
      } else {
        GeneralSecurityException("Local storage security error")
      }
    }

    else -> {
      if (error.cause == null && error.suppressed.isEmpty() && error.message.isNullOrBlank()) {
        error
      } else {
        RuntimeException("Local storage error")
      }
    }
  }
}

internal fun asLocalStorageFailure(error: Throwable): Exception {
  if (error is CancellationException) {
    throw error
  }
  return when (error) {
    is AuthStorageUnavailable, is AuthSessionLost, is LocalStorageFailure -> error
    else -> LocalStorageFailure().apply { initCause(sanitizeLocalStorageCause(error)) }
  }
}

// Keep only safe values outside the exception boundary. In particular, never retain HTTP headers.
internal data class OperationFailure(
    val operation: FailedOperation,
    val category: NetworkFailureKind,
    val status: Int?,
    val exceptionType: String,
    val causeType: String,
    val cached: Boolean,
    val paused: Boolean,
    val recovery: EiosAuthPhase?,
    val message: String
) {
  val retryable
    get() = recovery == null &&
      category != NetworkFailureKind.FORBIDDEN &&
      exceptionType != "AuthSessionLost" &&
      !paused
    fun record(): OperationFailure {
        if (BuildConfig.DEBUG) runCatching {
            ProfileDiagnostics.log(operation.name, "category=$category status=$status exception=$exceptionType " +
                "cause=$causeType cached=$cached paused=$paused retryable=$retryable recovery=$recovery")
        }
        return this
    }
}

internal fun Exception.failureFor(
    operation: FailedOperation, cached: Boolean, phase: EiosAuthPhase
): OperationFailure {
    val failure = NetworkFailure.classify(this) // Also rethrows nested cancellation.
    val chain = generateSequence<Throwable>(this) { it.cause }.take(32).toList()
    val paused = chain.any { it is NetworkPaused }
    val status = failure.http?.status
    val kind = when {
        this is UnconfirmedSchedule -> NetworkFailureKind.NOT_FOUND
        paused && status == null -> NetworkFailureKind.RATE_LIMITED
        failure.kind == NetworkFailureKind.SERVICE_UNAVAILABLE && status != null && status in 200..299 ->
            NetworkFailureKind.INVALID_RESPONSE
        else -> failure.kind
    }
    val problem = failure.authProblem
    val recovery = phase.takeIf {
        it.waitsForUser && !paused && this is EiosSessionUnavailable && this !is EiosTransientFailure &&
            (this is EiosRecoveryCodeRequired || problem == EiosAuthProblem.SESSION_EXPIRED ||
                problem == EiosAuthProblem.PASSWORD_REJECTED ||
                (problem == null && kind in setOf(NetworkFailureKind.AUTHORIZATION, NetworkFailureKind.UNAUTHORIZED)))
    }
    val message = when {
        paused || kind == NetworkFailureKind.RATE_LIMITED -> "Обновление временно ограничено. Попробуйте позже."
        kind == NetworkFailureKind.OFFLINE -> EiosAuthProblem.OFFLINE.message
        problem == EiosAuthProblem.CODE_REJECTED || problem == EiosAuthProblem.CODE_EXPIRED ||
      problem == EiosAuthProblem.PASSWORD_REJECTED ||
      problem == EiosAuthProblem.CHALLENGE_MISSING -> requireNotNull(problem).message
        recovery != null || problem == EiosAuthProblem.SESSION_EXPIRED -> EiosAuthProblem.SESSION_EXPIRED.message
        kind == NetworkFailureKind.FORBIDDEN -> "ЭИОС отказала в доступе."
        kind == NetworkFailureKind.UNAUTHORIZED -> "ЭИОС не подтвердила авторизацию."
        kind == NetworkFailureKind.TIMEOUT || kind == NetworkFailureKind.REQUEST_TIMEOUT ->
            "Не удалось обновить данные. Попробуйте позже."
        kind == NetworkFailureKind.SERVER -> "ЭИОС временно недоступна."
        this is UnconfirmedSchedule -> "Это расписание пока недоступно через ЭИОС."
        kind == NetworkFailureKind.NOT_FOUND -> "Запрошенные данные не найдены."
        kind == NetworkFailureKind.INVALID_RESPONSE -> "Не удалось получить данные ЭИОС."

    kind == NetworkFailureKind.STORAGE -> storageFailureMessage(operation, chain)

        failure.isTransportFailure -> "Не удалось подключиться к ЭИОС. Попробуйте позже."
        kind == NetworkFailureKind.TLS || kind == NetworkFailureKind.CONNECTION_SECURITY ->
            "Не удалось установить защищённое соединение с ЭИОС."
        operation == FailedOperation.AUTH -> "Не удалось подтвердить вход в ЭИОС."
        operation == FailedOperation.PROFILE -> "Не удалось загрузить данные аккаунта."
        operation == FailedOperation.TEACHERS || operation == FailedOperation.GROUPS -> "Не удалось обновить справочник."
        cached -> "Не удалось обновить расписание. Показаны последние успешно полученные данные."
        else -> "Не удалось загрузить расписание."
    }
    return OperationFailure(operation, kind, status, javaClass.simpleName, chain.last().javaClass.simpleName,
        cached, paused, recovery, message)
}

internal fun Exception.cacheReadFailure(cached: Boolean): OperationFailure {
  val classified = NetworkFailure.classify(this)
  val timeout = classified.kind == NetworkFailureKind.TIMEOUT
  val storage = classified.kind == NetworkFailureKind.STORAGE
  val cause = generateSequence<Throwable>(this) { it.cause }.take(32).last()
  return OperationFailure(
    FailedOperation.CACHE_READ,
    when {
      timeout -> NetworkFailureKind.TIMEOUT
      storage -> NetworkFailureKind.STORAGE
      else -> NetworkFailureKind.IO
    },
    null,
    javaClass.simpleName,
    cause.javaClass.simpleName,
    cached,
    paused = false,
    recovery = null,
    message = if (timeout) {
      "Истекло время чтения сохранённого расписания."
    } else {
      "Не удалось прочитать сохранённое расписание."
    },
  )
}
