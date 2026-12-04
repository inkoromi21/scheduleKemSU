package ru.schedulekemsu.app

internal enum class EiosAuthPhase {
    SIGNED_OUT, READY, EXPIRED, PASSWORD_REQUIRED, CODE_REQUIRED;

    val waitsForUser get() = this == PASSWORD_REQUIRED || this == CODE_REQUIRED
}

internal enum class EiosAuthProblem(val message: String) {
    SESSION_EXPIRED("Сессия ЭИОС истекла. Для обновления расписания нужно восстановить вход."),
    OFFLINE("Нет подключения к интернету."),
    SERVICE_UNAVAILABLE("ЭИОС временно недоступна."),
    PASSWORD_REJECTED("ЭИОС отклонила пароль."),
    CODE_REJECTED("ЭИОС не приняла код. Проверьте его или запросите новый."),
    CODE_EXPIRED("Срок действия кода истёк. Запросите новый код.")
}

internal data class EiosAuthState(
    val phase: EiosAuthPhase = EiosAuthPhase.SIGNED_OUT,
    val problem: EiosAuthProblem? = null
)

internal class EiosAuthFailure(
    val problem: EiosAuthProblem,
    message: String = problem.message
) : EiosSessionUnavailable(message)
