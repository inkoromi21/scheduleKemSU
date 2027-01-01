package ru.schedulekemsu.app

import ru.schedulekemsu.app.domain.model.AccountType

internal fun studentTestSession(login: String, access: String, browser: Boolean = false): Session =
  Session(
    login = login,
    access = access,
    refresh = "refresh-$access",
    teacherName = null,
    accountType = AccountType.STUDENT,
    cookies = if (browser) {
      listOf(
        "accessToken=$access; Path=/; Secure; HttpOnly",
        "refreshToken=refresh-$access; Path=/; Secure; HttpOnly",
      )
    } else {
      emptyList()
    },
  )
