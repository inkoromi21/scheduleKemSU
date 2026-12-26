package ru.schedulekemsu.app.data.profile

/**
 * Platform boundary for validating downloaded profile image bytes and encoding them for
 * encrypted local storage without leaking Android BitmapFactory or Base64 into [ProfileRepository].
 */
internal interface PhotoCodec {
  /**
   * Validates that [bytes] represent a decodable image within platform decode limits and returns
   * a Base64-encoded representation suitable for [ru.schedulekemsu.app.UserProfile.photo].
   *
   * Throws [java.io.IOException] if the image bytes cannot be decoded safely.
   */
  suspend fun validateAndEncode(bytes: ByteArray): String
}
