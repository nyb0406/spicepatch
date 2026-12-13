package com.nyb0406.spicepatch

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class AdGuardSnapshot(
    val serviceConnected: Boolean = false,
    val isAdActive: Boolean = false,
    val isMutedByGuard: Boolean = false,
    val lastTrackLabel: String = "Idle",
    val adsHandledCount: Int = 0,
    val lastEvent: String = "Waiting for Spotify playback"
)

object AdGuardPrefs {
    private const val PREFS_NAME = "spicepatch_ad_guard"
    private const val KEY_AUTO_MUTE = "auto_mute_enabled"
    private const val KEY_AUTO_SKIP = "auto_skip_enabled"

    fun isAutoMuteEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_MUTE, true)
    }

    fun setAutoMuteEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_AUTO_MUTE, enabled) }
    }

    fun isAutoSkipEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_SKIP, false)
    }

    fun setAutoSkipEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_AUTO_SKIP, enabled) }
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val enabledListeners = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        val targetComponent = ComponentName(context, SpotifyAdGuardService::class.java)
        return enabledListeners.split(':').any { entry ->
            val component = ComponentName.unflattenFromString(entry.trim())
            component == targetComponent
        }
    }

    fun openNotificationAccessSettings(context: Context) {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}

object AdGuardState {
    private val _snapshot = MutableStateFlow(AdGuardSnapshot())
    val snapshot: StateFlow<AdGuardSnapshot> = _snapshot.asStateFlow()

    fun update(transform: (AdGuardSnapshot) -> AdGuardSnapshot) {
        _snapshot.update(transform)
    }
}
