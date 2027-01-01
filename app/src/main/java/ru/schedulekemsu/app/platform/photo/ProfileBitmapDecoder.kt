package ru.schedulekemsu.app.platform.photo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import ru.schedulekemsu.app.MAX_PROFILE_PHOTO_BYTES
import ru.schedulekemsu.app.MAX_PROFILE_PHOTO_PX
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.calculateBoundedDimensions
import ru.schedulekemsu.app.calculatePhotoSampleSize
import ru.schedulekemsu.app.detectPhotoImageFormat

/** Transfers the bounded bitmap to the caller and recycles only discarded intermediates. */
internal fun decodeProfileImageBitmap(
  bytes: ByteArray,
  onInvalidDimensions: () -> Unit = {},
): Bitmap? {
  if (bytes.isEmpty() ||
    bytes.size > MAX_PROFILE_PHOTO_BYTES ||
    detectPhotoImageFormat(bytes) == null
  ) {
    ProfileDiagnostics.log("photo_decode", "invalid_image_format")
    return null
  }
  val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
  BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
  val sampleSize = calculatePhotoSampleSize(bounds.outWidth, bounds.outHeight) ?: run {
    ProfileDiagnostics.log("photo_decode", "invalid_image_bounds")
    return null
  }
  val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
  val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
  if (decoded == null) {
    ProfileDiagnostics.log("photo_decode", "bitmap_decode_failed")
    return null
  }
  val target = calculateBoundedDimensions(decoded.width, decoded.height) ?: run {
    decoded.recycle()
    onInvalidDimensions()
    return null
  }
  val bounded = if (target.first == decoded.width && target.second == decoded.height) {
    decoded
  } else {
    try {
      Bitmap.createScaledBitmap(decoded, target.first, target.second, true)
    } finally {
      decoded.recycle()
    }
  }
  val valid = bounded.width in 1..MAX_PROFILE_PHOTO_PX &&
    bounded.height in 1..MAX_PROFILE_PHOTO_PX
  if (!valid) {
    bounded.recycle()
    ProfileDiagnostics.log("photo_decode", "bitmap_decode_failed")
    return null
  }
  ProfileDiagnostics.log("photo_decode", "bitmap_decoded")
  return bounded
}
