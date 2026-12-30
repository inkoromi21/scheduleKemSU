package ru.schedulekemsu.app

import kotlin.time.TimeMark

internal enum class EiosAuthPhase {
    SIGNED_OUT, READY, EXPIRED, PASSWORD_REQUIRED, RECOVERY_REQUIRED, CODE_REQUIRED;

    val canOpenRecovery get() = this == RECOVERY_REQUIRED || this == CODE_REQUIRED
    val waitsForUser get() = this == PASSWORD_REQUIRED || canOpenRecovery
}

internal enum class EiosAuthProblem(val message: String) {
    SESSION_EXPIRED("Сессия ЭИОС истекла. Для обновления расписания нужно восстановить вход."),
    OFFLINE("Нет подключения к интернету."),
    SERVICE_UNAVAILABLE("ЭИОС временно недоступна."),
  PASSWORD_REJECTED("ЭИОС не приняла логин или пароль."),
    CODE_REJECTED("ЭИОС не приняла код. Проверьте его или запросите новый."),
  CODE_EXPIRED("Срок действия кода истёк. Запросите новый код."),
  CHALLENGE_MISSING("Попытка подтверждения входа устарела. Войдите заново."),
}

internal data class EiosAuthState(
    val phase: EiosAuthPhase = EiosAuthPhase.SIGNED_OUT,
    val problem: EiosAuthProblem? = null,
    val resendAvailableAt: TimeMark? = null
) {
    val resendSecondsRemaining: Long
        get() {
            val nanos = resendAvailableAt?.elapsedNow()?.inWholeNanoseconds ?: return 0
            return (-nanos).coerceAtLeast(0).let { (it + 999_999_999) / 1_000_000_000 }
        }
}

internal open class EiosAuthFailure(
    val problem: EiosAuthProblem,
    message: String = problem.message,
    http: NetworkHttpInfo? = null
) : EiosSessionUnavailable(message, http)
