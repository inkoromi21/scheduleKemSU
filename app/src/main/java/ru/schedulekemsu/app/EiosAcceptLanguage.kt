package ru.schedulekemsu.app

import kotlinx.coroutines.CancellationException

/**
 * Origin of the resolved HTTP `Accept-Language` header for anonymized diagnostics.
 */
internal enum class AcceptLanguageSource(val wireLabel: String) {
  APP("app"),
  SYSTEM("system"),
  ABSENT("absent"),
}

internal data class ResolvedAcceptLanguage(
  val headerValue: String?,
  val source: AcceptLanguageSource,
)

/**
 * Pure Kotlin, KMP-portable formatter and resolver for the HTTP `Accept-Language` header.
 *
 * Formats validated BCP 47 tags in caller priority order without hardcoding a language fallback
 * or fabricating extra base-language tags. Platform locale retrieval lives in Android-specific
 * adapters (see [EiosClientIdentity.androidAcceptLanguageProvider]).
 */
internal object EiosAcceptLanguage {
  const val MAX_LANGUAGES = 5
  const val MAX_HEADER_LENGTH = 128

  private const val MAX_TAG_LENGTH = 35
  private const val MIN_PRIMARY_LENGTH = 2
  private const val MAX_PRIMARY_LENGTH = 3
  private const val MAX_SUBTAG_LENGTH = 8
  private const val MAX_Q_TENTHS = 10
  private const val MIN_Q_TENTHS = 1
  private const val CONTROL_ASCII_MAX = 0x1F
  private const val DELETE_ASCII = 0x7F
  private const val UNDETERMINED_TAG = "und"
  private const val Q_PREFIX = ";q=0."

  /**
   * Formats validated BCP 47 tags in caller priority order with decreasing RFC 9110 `q`-weights.
   *
   * Returns `null` when no valid tags are available so callers omit the `Accept-Language` header.
   */
  fun format(
    rawTags: Iterable<String?>,
    maxLanguages: Int = MAX_LANGUAGES,
    maxHeaderLength: Int = MAX_HEADER_LENGTH,
  ): String? {
    if (maxLanguages <= 0 || maxHeaderLength <= 0) {
      return null
    }
    val seen = HashSet<String>()
    val builder = StringBuilder()
    var count = 0
    for (raw in rawTags) {
      if (count >= maxLanguages) {
        break
      }
      val tag = normalizeTag(raw) ?: continue
      if (!seen.add(tag.lowercase())) {
        continue
      }
      val entry = formatWeightedEntry(tag, count)
      val separatorLength = if (builder.isEmpty()) {
        0
      } else {
        1
      }
      if (builder.length + separatorLength + entry.length > maxHeaderLength) {
        break
      }
      if (separatorLength > 0) {
        builder.append(',')
      }
      builder.append(entry)
      count++
    }
    return builder.toString().ifEmpty { null }
  }

  /**
   * Resolves `Accept-Language` by priority:
   * 1. Explicitly configured per-app language preferences.
   * 2. Platform system language preferences.
   * 3. Absent header (`null`) when neither source yields a valid BCP 47 tag.
   */
  fun resolve(
    appLanguageTags: () -> List<String?> = { emptyList() },
    systemLanguageTags: () -> List<String?> = { emptyList() },
  ): ResolvedAcceptLanguage {
    val appHeader = format(safeReadTags(appLanguageTags))
    if (appHeader != null) {
      return ResolvedAcceptLanguage(appHeader, AcceptLanguageSource.APP)
    }
    val systemHeader = format(safeReadTags(systemLanguageTags))
    if (systemHeader != null) {
      return ResolvedAcceptLanguage(systemHeader, AcceptLanguageSource.SYSTEM)
    }
    return ResolvedAcceptLanguage(null, AcceptLanguageSource.ABSENT)
  }

  internal fun normalizeTag(raw: String?): String? {
    if (raw == null || raw.any(::isControlChar)) {
      return null
    }
    val tag = raw.trim()
    if (tag.isEmpty() || tag.length > MAX_TAG_LENGTH) {
      return null
    }
    val parts = tag.split('-')
    val valid = isValidPrimarySubtag(parts[0]) &&
      (parts.size == 1 || areValidTrailingSubtags(parts))
    return if (valid) {
      tag
    } else {
      null
    }
  }

  internal fun isValidFormattedHeader(header: String): Boolean {
    if (header.isEmpty() || header.length > MAX_HEADER_LENGTH || header.any(::isControlChar)) {
      return false
    }
    val segments = header.split(',')
    if (segments.size > MAX_LANGUAGES) {
      return false
    }
    return segments.withIndex().all { (index, segment) -> isValidSegment(segment, index) }
  }

  private fun isValidSegment(segment: String, index: Int): Boolean {
    if (index == 0) {
      return normalizeTag(segment) == segment
    }
    val separator = segment.indexOf(Q_PREFIX)
    if (separator <= 0) {
      return false
    }
    val tagPart = segment.substring(0, separator)
    val weightPart = segment.substring(separator + Q_PREFIX.length)
    val validWeight = weightPart.length == 1 && weightPart[0] in '1'..'9'
    return validWeight && normalizeTag(tagPart) == tagPart
  }

  private fun formatWeightedEntry(tag: String, index: Int): String {
    if (index == 0) {
      return tag
    }
    val tenths = (MAX_Q_TENTHS - index).coerceAtLeast(MIN_Q_TENTHS)
    return "$tag$Q_PREFIX$tenths"
  }

  private fun safeReadTags(provider: () -> List<String?>): List<String?> = try {
    provider()
  } catch (cancelled: CancellationException) {
    throw cancelled
  } catch (_: RuntimeException) {
    emptyList()
  } catch (_: LinkageError) {
    emptyList()
  }

  private fun isValidPrimarySubtag(subtag: String): Boolean =
    subtag.length in MIN_PRIMARY_LENGTH..MAX_PRIMARY_LENGTH &&
      subtag.all(::isAsciiLetter) &&
      !subtag.equals(UNDETERMINED_TAG, ignoreCase = true)

  private fun areValidTrailingSubtags(parts: List<String>): Boolean {
    if (parts.last().length <= 1) {
      return false
    }
    return parts.drop(1).all { subtag ->
      subtag.length in 1..MAX_SUBTAG_LENGTH && subtag.all(::isAsciiAlphanumeric)
    }
  }

  private fun isControlChar(ch: Char): Boolean =
    ch.code <= CONTROL_ASCII_MAX || ch.code == DELETE_ASCII

  private fun isAsciiLetter(ch: Char): Boolean = ch in 'A'..'Z' || ch in 'a'..'z'

  private fun isAsciiAlphanumeric(ch: Char): Boolean = isAsciiLetter(ch) || ch in '0'..'9'
}
