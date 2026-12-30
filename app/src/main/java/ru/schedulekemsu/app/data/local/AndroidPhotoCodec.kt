package ru.schedulekemsu.app.data.local

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.data.profile.PhotoCodec

/**
 * Android implementation of [PhotoCodec] that validates image bounds and bounded decoding
 * (`inSampleSize` scaling to <= 512 px) before Base64-encoding bytes.
 */
internal object AndroidPhotoCodec : PhotoCodec {
  private const val MAX_PHOTO_DIMENSION_PX = 512

  override suspend fun validateAndEncode(bytes: ByteArray): String {
    withContext(Dispatchers.Default) {
      val bitmap = decodeProfileBitmap(bytes) ?: throw IOException()
      bitmap.recycle()
    }
    val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
    ProfileDiagnostics.log("photo_download", "base64_encoded")
    return encoded
  }

  private fun decodeProfileBitmap(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
      ProfileDiagnostics.log("photo_decode", "invalid_image_bounds")
      return null
    }
    val options = BitmapFactory.Options().apply {
      var sample = 1
      while (bounds.outWidth / sample > MAX_PHOTO_DIMENSION_PX ||
        bounds.outHeight / sample > MAX_PHOTO_DIMENSION_PX
      ) {
        sample *= 2
      }
      inSampleSize = sample
    }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    ProfileDiagnostics.log(
      "photo_decode",
      if (bitmap == null) "bitmap_decode_failed" else "bitmap_decoded",
    )
    return bitmap
  }
}
