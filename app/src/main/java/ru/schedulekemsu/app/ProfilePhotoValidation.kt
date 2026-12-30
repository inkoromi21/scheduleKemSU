package ru.schedulekemsu.app

internal const val MAX_PROFILE_PHOTO_BYTES = 5_000_000
internal const val MAX_PROFILE_PHOTO_PX = 512
internal const val MAX_SOURCE_PHOTO_DIMENSION_PX = 16_384
internal const val MAX_SOURCE_PHOTO_PIXELS = 100_000_000L

/**
 * Supported binary image formats for profile photos.
 *
 * JPEG is confirmed on live EIOS responses; PNG is supported for compatibility and synthetic tests.
 */
internal enum class PhotoImageFormat {
  JPEG,
  PNG,
}

/** Maps a parsed HTTP MIME type/subtype pair to a supported [PhotoImageFormat]. */
internal fun mimeToPhotoImageFormat(
  contentType: String?,
  contentSubtype: String?,
): PhotoImageFormat? {
  if (!contentType.equals("image", ignoreCase = true)) {
    return null
  }
  return when (contentSubtype?.lowercase()) {
    "jpeg" -> PhotoImageFormat.JPEG
    "png" -> PhotoImageFormat.PNG
    else -> null
  }
}

/** Inspects leading file magic bytes to identify a supported [PhotoImageFormat]. */
internal fun detectPhotoImageFormat(bytes: ByteArray): PhotoImageFormat? = when {
  isJpegMagic(bytes) -> PhotoImageFormat.JPEG
  isPngMagic(bytes) -> PhotoImageFormat.PNG
  else -> null
}

/**
 * Computes a safe power-of-two `inSampleSize` using ceiling division so decoded bounds do not
 * exceed [maxDimensionPx] (preventing truncating-division edge cases like `1025 / 2 == 512`) and
 * rejects invalid or excessively large declared source dimensions before pixel allocation.
 */
internal fun calculatePhotoSampleSize(
  width: Int,
  height: Int,
  maxDimensionPx: Int = MAX_PROFILE_PHOTO_PX,
): Int? {
  if (width <= 0 ||
    height <= 0 ||
    maxDimensionPx <= 0 ||
    width > MAX_SOURCE_PHOTO_DIMENSION_PX ||
    height > MAX_SOURCE_PHOTO_DIMENSION_PX
  ) {
    return null
  }
  if (width.toLong() * height.toLong() > MAX_SOURCE_PHOTO_PIXELS) {
    return null
  }
  var sample = 1
  while ((width.toLong() + sample - 1L) / sample > maxDimensionPx ||
    (height.toLong() + sample - 1L) / sample > maxDimensionPx
  ) {
    if (sample > Int.MAX_VALUE / 2) {
      return null
    }
    sample *= 2
  }
  return sample
}

/**
 * Computes aspect-ratio-preserving target dimensions bounded by [maxDimensionPx] on the longest
 * side, returning `null` if input dimensions are non-positive.
 */
internal fun calculateBoundedDimensions(
  width: Int,
  height: Int,
  maxDimensionPx: Int = MAX_PROFILE_PHOTO_PX,
): Pair<Int, Int>? {
  if (width <= 0 || height <= 0 || maxDimensionPx <= 0) {
    return null
  }
  if (width <= maxDimensionPx && height <= maxDimensionPx) {
    return width to height
  }
  val longer = maxOf(width, height).toLong()
  val scaledWidth = maxOf(1, ((width.toLong() * maxDimensionPx) / longer).toInt())
  val scaledHeight = maxOf(1, ((height.toLong() * maxDimensionPx) / longer).toInt())
  return scaledWidth to scaledHeight
}

/** Validates a relative EIOS web photo path (`private/user-photos/<filename>`). */
internal fun isSafeBrowserPhotoPath(rawPath: String): Boolean {
  val clean = rawPath.trim()
  if (clean.isEmpty() || !browserPhotoPathRegex.matches(clean)) {
    return false
  }
  val segment = clean.substringAfterLast('/')
  return segment !in invalidPhotoPathSegments
}

/** Rejects raw URL patterns carrying traversal, encoded separators, fragments, or control chars. */
internal fun containsUnsafePhotoUrlPattern(rawUrl: String): Boolean {
  if (rawUrl.isBlank() || rawUrl.any { ch -> ch <= ' ' || ch == '\u007f' || ch == '\\' }) {
    return true
  }
  val lower = rawUrl.lowercase()
  return '#' in lower ||
    ".." in lower ||
    "%2e" in lower ||
    "%2f" in lower ||
    "%5c" in lower
}

private fun isJpegMagic(bytes: ByteArray): Boolean = bytes.size >= JPEG_MAGIC_LENGTH &&
  bytes[0] == JPEG_BYTE_0 &&
  bytes[1] == JPEG_BYTE_1 &&
  bytes[2] == JPEG_BYTE_2

private fun isPngMagic(bytes: ByteArray): Boolean {
  if (bytes.size < pngMagic.size) {
    return false
  }
  for (index in pngMagic.indices) {
    if (bytes[index] != pngMagic[index]) {
      return false
    }
  }
  return true
}

private const val JPEG_MAGIC_LENGTH = 3
private const val JPEG_BYTE_0 = 0xFF.toByte()
private const val JPEG_BYTE_1 = 0xD8.toByte()
private const val JPEG_BYTE_2 = 0xFF.toByte()
private val pngMagic = byteArrayOf(
  0x89.toByte(),
  0x50,
  0x4E,
  0x47,
  0x0D,
  0x0A,
  0x1A,
  0x0A,
)
private val browserPhotoPathRegex = Regex("private/user-photos/[A-Za-z0-9._-]+")
private val invalidPhotoPathSegments = setOf(".", "..")
