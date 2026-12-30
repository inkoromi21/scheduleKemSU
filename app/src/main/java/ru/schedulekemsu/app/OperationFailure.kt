package ru.schedulekemsu.app

internal enum class FailedOperation { CACHE_READ, PERSONAL, GROUP, TEACHER, DAY, TEACHERS, GROUPS, PROFILE, AUTH }

internal class UnconfirmedSchedule : EiosError("Это расписание пока недоступно через ЭИОС.")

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
    val retryable get() = recovery == null && category != NetworkFailureKind.FORBIDDEN && !paused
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
    val timeout = NetworkFailure.classify(this).kind == NetworkFailureKind.TIMEOUT
    val cause = generateSequence<Throwable>(this) { it.cause }.take(32).last()
    return OperationFailure(
        FailedOperation.CACHE_READ, if (timeout) NetworkFailureKind.TIMEOUT else NetworkFailureKind.IO,
        null, javaClass.simpleName, cause.javaClass.simpleName, cached, paused = false, recovery = null,
        message = if (timeout) "Истекло время чтения сохранённого расписания."
            else "Не удалось прочитать сохранённое расписание."
    )
}
