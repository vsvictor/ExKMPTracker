package com.exkmptracker.android

import android.content.Context

/** Persistent host opt-in for restoring only a previously confirmed shift. */
object TrackerRestoreGate {
    private const val PREFERENCES = "exkmptracker.restore"
    private const val KEY_ENABLED = "enabled"

    fun isEnabled(context: Context): Boolean {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        return if (preferences.contains(KEY_ENABLED)) {
            preferences.getBoolean(KEY_ENABLED, false)
        } else {
            EncryptedSessionStore.hasPersistedSession(context)
        }
    }

    fun enable(context: Context) {
        check(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, true).commit()) {
            "Unable to persist tracker restore permission"
        }
    }

    fun disable(context: Context) {
        check(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, false).commit()) {
            "Unable to clear tracker restore permission"
        }
    }
}
