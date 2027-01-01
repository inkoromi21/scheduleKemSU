package ru.schedulekemsu.app

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import ru.schedulekemsu.app.domain.model.AccountType

internal data class ProfileCache(
  val profile: UserProfile?,
  val hasLocalData: Boolean,
  val updatedAt: Long? = null,
  val isFresh: Boolean = false,
)

internal fun Session.matchesScheduleAccount(current: Session?): Boolean {
  current ?: return false
  val sameUserId = userId == null || current.userId == null || userId == current.userId
  return login == current.login &&
    teacherName == current.teacherName &&
    sameUserId &&
    (role == current.role || (role == null && current.role == AccountType.STUDENT))
}

internal data class ProfileStudy(
  val group: String,
  val institute: String?,
  val course: Int? = null,
  val specialtyCode: String? = null,
  val serverGroupId: Int? = null,
  val groupListAmbiguous: Boolean = false,
)

/** Confirmed parsing state of EIOS `GROUP_NAME_LIST` without inventing multi-group delimiters. */
@Serializable
internal enum class GroupListState {
  ABSENT,
  SINGLE,
  AMBIGUOUS,
}

/**
 * Confirmed study metadata parsed from `GET /api/person-area-user-info` (`GROUP_NAME`,
 * `GROUP_NAME_LIST`, `SPEC_CODE`). Does not infer course, institute, study form, or active status.
 */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
internal data class ProfileStudySummary(
  val groupName: String? = null,
  val specialtyCode: String? = null,
  val groupListState: GroupListState = GroupListState.ABSENT,
  val rawGroupList: String? = null,
  val groupUnconfirmedInLatestResponse: Boolean = false,
) {
  val displayableGroupName: String?
    get() = groupName?.takeIf { !groupUnconfirmedInLatestResponse && it.isNotBlank() }

  val hasDisplayableData: Boolean
    get() = displayableGroupName != null ||
      !specialtyCode.isNullOrBlank() ||
      groupListState == GroupListState.AMBIGUOUS

  val hasStoredData: Boolean
    get() = !groupName.isNullOrBlank() ||
      !specialtyCode.isNullOrBlank() ||
      groupListState == GroupListState.AMBIGUOUS
}

// Older profile caches can contain study-card fields.
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
internal data class UserProfile(
  val role: AccountType? = null,
  val name: String? = null,
  val photo: String? = null,
  // DEP has no confirmed institute/department/job-title breakdown.
  val departments: List<String> = emptyList(),
  val userId: Long? = null,
  val study: ProfileStudySummary? = null,
) {
  /** Allows reading/saving a profile across the single permissible `null -> STUDENT` refinement. */
  fun matchesAccountRole(accountRole: AccountType?): Boolean =
    role == accountRole || (role == null && accountRole == AccountType.STUDENT)

  /**
   * Checks both permissible role refinement and optional confirmed server [userId] consistency:
   * legacy/unconfirmed `null` IDs remain compatible, while mismatched confirmed IDs are rejected.
   */
  fun matchesAccount(accountRole: AccountType?, accountUserId: Long?): Boolean {
    val sameUserId = userId == null || accountUserId == null || userId == accountUserId
    return matchesAccountRole(accountRole) && sameUserId
  }
}

internal fun extractPositiveUserId(source: JsonObject): Long? {
  val element = source["id"] as? JsonPrimitive ?: return null
  if (element.isString) {
    return null
  }
  return element.longOrNull?.takeIf { id -> id > 0L }
}

internal fun hasProfileStudyFields(identity: JsonObject): Boolean =
  "GROUP_NAME" in identity || "GROUP_NAME_LIST" in identity || "SPEC_CODE" in identity

/**
 * Parses confirmed EIOS profile study fields (`GROUP_NAME`, `GROUP_NAME_LIST`, `SPEC_CODE`).
 *
 * `GROUP_NAME_LIST` is confirmed as a single-group string in active student responses.
 * Multi-group delimiters are unconfirmed and are never guessed or split.
 */
internal fun parseProfileStudySummary(identity: JsonObject): ProfileStudySummary {
  val explicitGroup = identity.text("GROUP_NAME")?.trim()?.takeIf(String::isNotEmpty)
  val specialtyCode = identity.text("SPEC_CODE")?.trim()?.takeIf(String::isNotEmpty)
  val groupListElement = identity["GROUP_NAME_LIST"]
  val (resolvedGroup, listState, rawList) = when (groupListElement) {
    null, JsonNull -> Triple(explicitGroup, GroupListState.ABSENT, null)
    is JsonPrimitive -> parseGroupListString(explicitGroup, groupListElement)
    is JsonArray -> parseGroupListArray(explicitGroup, groupListElement)
    else -> Triple(explicitGroup, GroupListState.AMBIGUOUS, null)
  }
  return ProfileStudySummary(
    groupName = resolvedGroup,
    specialtyCode = specialtyCode,
    groupListState = listState,
    rawGroupList = rawList,
  )
}

/**
 * Merges a freshly parsed profile payload with previously saved study metadata.
 *
 * - Confirmed non-empty fields replace older values and mark the group confirmed.
 * - Missing keys, explicit `null`, blank strings, or ambiguous lists do not delete valid local
 *   data based on unconfirmed server semantics, but mark any retained prior group as unconfirmed
 *   so the UI does not display an outdated group as currently active.
 */
internal fun mergeProfileStudySummary(
  previous: ProfileStudySummary?,
  identity: JsonObject,
): ProfileStudySummary? {
  val parsed = parseProfileStudySummary(identity)
  val hasGroupKeys = "GROUP_NAME" in identity || "GROUP_NAME_LIST" in identity
  val hasSpecKey = "SPEC_CODE" in identity
  if (!hasGroupKeys && !hasSpecKey) {
    return previous?.takeIf(ProfileStudySummary::hasStoredData)?.let { saved ->
      if (saved.groupName != null) {
        saved.copy(groupUnconfirmedInLatestResponse = true)
      } else {
        saved
      }
    }
  }
  val mergedGroup = parsed.groupName ?: previous?.groupName
  val groupUnconfirmed = parsed.groupName == null && mergedGroup != null
  val mergedListState = when {
    parsed.groupListState != GroupListState.ABSENT -> parsed.groupListState
    hasGroupKeys -> GroupListState.ABSENT
    else -> previous?.groupListState ?: GroupListState.ABSENT
  }
  val mergedRawList = when {
    parsed.rawGroupList != null -> parsed.rawGroupList
    hasGroupKeys -> null
    else -> previous?.rawGroupList
  }
  val mergedSpec = parsed.specialtyCode ?: previous?.specialtyCode
  return ProfileStudySummary(
    groupName = mergedGroup,
    specialtyCode = mergedSpec,
    groupListState = mergedListState,
    rawGroupList = mergedRawList,
    groupUnconfirmedInLatestResponse = groupUnconfirmed,
  ).takeIf(ProfileStudySummary::hasStoredData)
}

private fun parseGroupListString(
  explicitGroup: String?,
  primitive: JsonPrimitive,
): Triple<String?, GroupListState, String?> {
  if (!primitive.isString) {
    return Triple(explicitGroup, GroupListState.AMBIGUOUS, null)
  }
  val trimmed = primitive.content.trim()
  if (trimmed.isEmpty()) {
    return Triple(explicitGroup, GroupListState.ABSENT, null)
  }
  val hasPotentialDelimiter = trimmed.any { ch -> ch in ambiguousGroupListChars }
  return when {
    explicitGroup != null && trimmed == explicitGroup ->
      Triple(explicitGroup, GroupListState.SINGLE, trimmed)

    explicitGroup != null ->
      Triple(explicitGroup, GroupListState.AMBIGUOUS, trimmed)

    hasPotentialDelimiter ->
      Triple(null, GroupListState.AMBIGUOUS, trimmed)

    else ->
      Triple(trimmed, GroupListState.SINGLE, trimmed)
  }
}

private fun parseGroupListArray(
  explicitGroup: String?,
  array: JsonArray,
): Triple<String?, GroupListState, String?> {
  if (array.isEmpty()) {
    return Triple(explicitGroup, GroupListState.ABSENT, null)
  }
  val singleItem = array.singleOrNull()
    ?.let { element ->
      (element as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.trim()
    }
    ?.takeIf(String::isNotEmpty)
  return when {
    singleItem != null && (explicitGroup == null || singleItem == explicitGroup) ->
      Triple(explicitGroup ?: singleItem, GroupListState.SINGLE, singleItem)

    else ->
      Triple(explicitGroup, GroupListState.AMBIGUOUS, null)
  }
}

private val ambiguousGroupListChars = setOf(',', ';', '\n', '\r', '|')
