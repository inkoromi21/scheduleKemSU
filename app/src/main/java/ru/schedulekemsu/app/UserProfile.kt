package ru.schedulekemsu.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

internal data class ProfileCache(
    val profile: UserProfile?,
    val hasLocalData: Boolean,
    val updatedAt: Long? = null,
    val isFresh: Boolean = false
)

internal fun Session.matchesScheduleAccount(current: Session?): Boolean {
    current ?: return false
    return login == current.login && teacherName == current.teacherName &&
        (role == current.role || (role == null && current.role == AccountType.STUDENT))
}

internal data class ProfileStudy(
    val group: String,
    val institute: String?,
    val course: Int? = null
)

// Older profile caches can contain study-card fields.
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
internal data class UserProfile(
    val role: AccountType? = null,
    val name: String? = null,
    val photo: String? = null,
    // DEP has no confirmed institute/department/job-title breakdown.
    val departments: List<String> = emptyList()
)

internal fun decodeProfileBitmap(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
        ProfileDiagnostics.log("photo_decode", "invalid_image_bounds")
        return null
    }
    val options = BitmapFactory.Options().apply {
        var sample = 1
        while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) sample *= 2
        inSampleSize = sample
    }
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    ProfileDiagnostics.log("photo_decode", if (bitmap == null) "bitmap_decode_failed" else "bitmap_decoded")
    return bitmap
}
