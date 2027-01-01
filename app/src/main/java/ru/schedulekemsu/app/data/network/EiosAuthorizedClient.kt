package ru.schedulekemsu.app.data.network

import kotlinx.serialization.json.JsonObject
import ru.schedulekemsu.app.EiosSessionManager
import ru.schedulekemsu.app.domain.model.AccountIdentity

/**
 * Narrow internal contract for authorized EIOS operations without exposing session secrets
 * (passwords, access/refresh tokens, cookies, or raw [ru.schedulekemsu.app.Session] instances).
 */
internal interface EiosAuthorizedClient {
  fun currentAccount(): AccountIdentity?

  fun isSameAccount(expected: AccountIdentity): Boolean

  fun isSameScheduleAccount(expected: AccountIdentity): Boolean

  suspend fun ensureSessionReady()

  suspend fun read(path: String, query: Map<String, Int> = emptyMap()): JsonObject

  suspend fun downloadPhoto(
    expected: AccountIdentity,
    url: String,
    sameOriginOnly: Boolean,
  ): ByteArray

  suspend fun recognizeStudentIfUnresolved(expected: AccountIdentity): AccountIdentity

  fun consumeInitialProfile(expected: AccountIdentity): JsonObject?
}

internal class SessionAuthorizedClient(private val sessionManager: EiosSessionManager) :
  EiosAuthorizedClient {
  override fun currentAccount(): AccountIdentity? = sessionManager.currentAccount()

  override fun isSameAccount(expected: AccountIdentity): Boolean =
    sessionManager.isSameAccount(expected)

  override fun isSameScheduleAccount(expected: AccountIdentity): Boolean =
    sessionManager.isSameScheduleAccount(expected)

  override suspend fun ensureSessionReady() {
    sessionManager.ensureSessionReady()
  }

  override suspend fun read(path: String, query: Map<String, Int>): JsonObject =
    sessionManager.read(path, query)

  override suspend fun downloadPhoto(
    expected: AccountIdentity,
    url: String,
    sameOriginOnly: Boolean,
  ): ByteArray = sessionManager.photo(expected, url, sameOriginOnly)

  override suspend fun recognizeStudentIfUnresolved(expected: AccountIdentity): AccountIdentity =
    sessionManager.recognizeStudent(expected)

  override fun consumeInitialProfile(expected: AccountIdentity): JsonObject? =
    sessionManager.consumeInitialProfile(expected)
}
