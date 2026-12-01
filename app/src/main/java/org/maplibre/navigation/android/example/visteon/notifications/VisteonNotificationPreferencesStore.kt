package org.maplibre.navigation.android.example.visteon.notifications

import android.content.Context
import android.content.SharedPreferences

/**
 * Persists only notification settings locally.
 * Never persists notification history, senders, or private message previews to disk.
 */
class VisteonNotificationPreferencesStore(context: Context) {

    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun load(): VisteonNotificationPreferences {
        val privacy = runCatching {
            NotificationPrivacyMode.valueOf(
                prefs.getString(KEY_PRIVACY_MODE, NotificationPrivacyMode.SENDER_AND_PREVIEW.name)
                    ?: NotificationPrivacyMode.SENDER_AND_PREVIEW.name
            )
        }.getOrDefault(NotificationPrivacyMode.SENDER_AND_PREVIEW)

        val sound = runCatching {
            NotificationSoundMode.valueOf(
                prefs.getString(KEY_SOUND_MODE, NotificationSoundMode.ORIGINAL_APP_SOUND.name)
                    ?: NotificationSoundMode.ORIGINAL_APP_SOUND.name
            )
        }.getOrDefault(NotificationSoundMode.ORIGINAL_APP_SOUND)

        return VisteonNotificationPreferences(
            smsEnabled = prefs.getBoolean(KEY_SMS_ENABLED, true),
            whatsappEnabled = prefs.getBoolean(KEY_WHATSAPP_ENABLED, true),
            instagramEnabled = prefs.getBoolean(KEY_INSTAGRAM_ENABLED, true),
            internetCallsEnabled = prefs.getBoolean(KEY_INTERNET_CALLS_ENABLED, true),
            privacyMode = privacy,
            popupDurationSec = prefs.getInt(
                KEY_POPUP_DURATION_SEC,
                VisteonNotificationPreferences.DEFAULT_POPUP_DURATION_SEC
            ),
            soundMode = sound,
            historyEnabled = prefs.getBoolean(KEY_HISTORY_ENABLED, true)
        ).normalized()
    }

    fun save(settings: VisteonNotificationPreferences) {
        val clean = settings.normalized()
        prefs.edit()
            .putBoolean(KEY_SMS_ENABLED, clean.smsEnabled)
            .putBoolean(KEY_WHATSAPP_ENABLED, clean.whatsappEnabled)
            .putBoolean(KEY_INSTAGRAM_ENABLED, clean.instagramEnabled)
            .putBoolean(KEY_INTERNET_CALLS_ENABLED, clean.internetCallsEnabled)
            .putString(KEY_PRIVACY_MODE, clean.privacyMode.name)
            .putInt(KEY_POPUP_DURATION_SEC, clean.popupDurationSec)
            .putString(KEY_SOUND_MODE, clean.soundMode.name)
            .putBoolean(KEY_HISTORY_ENABLED, clean.historyEnabled)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "visteon_notification_prefs"
        private const val KEY_SMS_ENABLED = "sms_enabled"
        private const val KEY_WHATSAPP_ENABLED = "whatsapp_enabled"
        private const val KEY_INSTAGRAM_ENABLED = "instagram_enabled"
        private const val KEY_INTERNET_CALLS_ENABLED = "internet_calls_enabled"
        private const val KEY_PRIVACY_MODE = "privacy_mode"
        private const val KEY_POPUP_DURATION_SEC = "popup_duration_sec"
        private const val KEY_SOUND_MODE = "sound_mode"
        private const val KEY_HISTORY_ENABLED = "history_enabled"
    }
}
