package ru.schedulekemsu.app

internal data class CacheUsage(
    val shared: Long,
    val personal: Long,
    val photos: Long,
    val temporary: Long
) {
    // Photos are part of the encrypted personal file, not additional files.
    val total get() = shared + personal + temporary
}
