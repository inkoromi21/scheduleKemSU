package ru.schedulekemsu.app

import android.content.Context

// Separate from account data and clearable schedule caches. No URL, raw header or user identifier.
internal class PreferencesLimitStore(context: Context) : LimitStore {
    private val preferences = context.getSharedPreferences("network_limits_v1", Context.MODE_PRIVATE)

    override fun load(target: NetworkTarget): SavedLimit? {
        val key = target.name
        if (!preferences.contains(key)) return null
        return SavedLimit(
            preferences.getLong(key, 0),
            preferences.getInt("${key}_step", 0).coerceIn(0, 30),
            preferences.getInt("${key}_status", 0).takeIf { it > 0 }
        )
    }

    override fun save(target: NetworkTarget, limit: SavedLimit?) {
        val key = target.name
        preferences.edit().apply {
            if (limit == null) {
                remove(key)
                remove("${key}_step")
                remove("${key}_status")
            } else {
                putLong(key, limit.untilEpochMillis)
                putInt("${key}_step", limit.step)
                putInt("${key}_status", limit.status ?: 0)
            }
        }.apply()
    }
}
