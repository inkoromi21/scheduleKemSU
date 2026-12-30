package ru.schedulekemsu.app.data.local

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.MAX_PROFILE_PHOTO_BYTES
import ru.schedulekemsu.app.MAX_PROFILE_PHOTO_PX
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.calculateBoundedDimensions
import ru.schedulekemsu.app.calculatePhotoSampleSize
import ru.schedulekemsu.app.data.profile.PhotoCodec
import ru.schedulekemsu.app.detectPhotoImageFormat

/**
 * Android implementation of [PhotoCodec] that validates supported binary format, declared source
 * dimensions, and bounded decoding (<= 512 px on the longest side) on [Dispatchers.Default]
 * before Base64-encoding bytes for encrypted local storage.
 */
internal object AndroidPhotoCodec : PhotoCodec {
  override suspend fun validateAndEncode(bytes: ByteArray): String =
    withContext(Dispatchers.Default) {
      val bitmap = decodeProfileBitmap(bytes) ?: throw IOException("Invalid profile image")
      try {
        if (bitmap.width !in 1..MAX_PROFILE_PHOTO_PX ||
          bitmap.height !in 1..MAX_PROFILE_PHOTO_PX
        ) {
          throw IOException("Decoded image exceeds maximum dimensions")
        }
      } finally {
        bitmap.recycle()
      }
      val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
      ProfileDiagnostics.log("photo_download", "base64_encoded")
      encoded
    }

  internal fun decodeProfileBitmap(bytes: ByteArray): Bitmap? {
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
    val bounded = enforceBoundedDimensions(decoded)
    ProfileDiagnostics.log(
      "photo_decode",
      if (bounded == null) "bitmap_decode_failed" else "bitmap_decoded",
    )
    return bounded
  }

  private fun enforceBoundedDimensions(decoded: Bitmap): Bitmap? {
    val target = calculateBoundedDimensions(decoded.width, decoded.height) ?: run {
      decoded.recycle()
      return null
    }
    if (target.first == decoded.width && target.second == decoded.height) {
      return decoded
    }
    val scaled = try {
      Bitmap.createScaledBitmap(decoded, target.first, target.second, true)
    } finally {
      decoded.recycle()
    }
    return if (scaled.width in 1..MAX_PROFILE_PHOTO_PX &&
      scaled.height in 1..MAX_PROFILE_PHOTO_PX
    ) {
      scaled
    } else {
      scaled.recycle()
      null
    }
  }
}
