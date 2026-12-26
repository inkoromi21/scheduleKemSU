package ru.schedulekemsu.app.data.local

import android.util.Base64
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.schedulekemsu.app.ProfileDiagnostics
import ru.schedulekemsu.app.data.profile.PhotoCodec
import ru.schedulekemsu.app.decodeProfileBitmap

/**
 * Android implementation of [PhotoCodec] that validates image bounds and bounded decoding
 * (`inSampleSize` scaling to <= 512 px) via [decodeProfileBitmap] before Base64-encoding bytes.
 */
internal object AndroidPhotoCodec : PhotoCodec {
  override suspend fun validateAndEncode(bytes: ByteArray): String {
    withContext(Dispatchers.Default) {
      val bitmap = decodeProfileBitmap(bytes) ?: throw IOException()
      bitmap.recycle()
    }
    val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
    ProfileDiagnostics.log("photo_download", "base64_encoded")
    return encoded
  }
}
