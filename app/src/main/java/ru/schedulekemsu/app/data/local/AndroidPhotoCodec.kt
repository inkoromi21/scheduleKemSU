package ru.schedulekemsu.app.data.local

import android.graphics.Bitmap
import android.util.Base64
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.MAX_PROFILE_PHOTO_PX
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.data.profile.PhotoCodec
import ru.schedulekemsu.app.platform.photo.decodeProfileImageBitmap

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

  internal fun decodeProfileBitmap(bytes: ByteArray): Bitmap? = decodeProfileImageBitmap(bytes) {
    ProfileDiagnostics.log("photo_decode", "bitmap_decode_failed")
  }
}
