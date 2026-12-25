package com.exkmptracker.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

class TrackerRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in RESTORE_ACTIONS) return
        val app = context.applicationContext
        val provider = app as? AndroidTrackerProvider
        if (provider?.allowsStickyRestore(app) != true) return
        if (!EncryptedSessionStore.hasPersistedSession(app)) {
            Log.w(TAG, "Skipped restore: no encrypted confirmed tracking session")
            return
        }
        if (!AndroidTracker.canRestoreInBackground(app)) {
            Log.w(TAG, "Skipped restore: required background tracking permissions are unavailable")
            return
        }
        try {
            ContextCompat.startForegroundService(app, TrackerForegroundService.restoreIntent(app))
        } catch (error: Exception) {
            Log.e(TAG, "Unable to request restoration of the confirmed tracking session", error)
        }
    }

    private companion object {
        const val TAG = "ExKMPTracker"
        val RESTORE_ACTIONS = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}
