package com.unmuteguard.app.data

import android.content.Context
import android.content.SharedPreferences

enum class GuardMode(val key: String) {
    SMART_REMOTE_ONLY("smart_remote_only"),
    STRICT_ALWAYS_UNMUTE("strict_always_unmute");

    companion object {
        fun fromKey(key: String?): GuardMode =
            entries.firstOrNull { it.key == key } ?: SMART_REMOTE_ONLY
    }
}

class GuardPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var isGuardEnabled: Boolean
        get() = prefs.getBoolean(KEY_GUARD_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_GUARD_ENABLED, value).apply()

    var guardMode: GuardMode
        get() = GuardMode.fromKey(prefs.getString(KEY_GUARD_MODE, GuardMode.SMART_REMOTE_ONLY.key))
        set(value) = prefs.edit().putString(KEY_GUARD_MODE, value.key).apply()

    var monitorWhatsApp: Boolean
        get() = prefs.getBoolean(KEY_MONITOR_WA, true)
        set(value) = prefs.edit().putBoolean(KEY_MONITOR_WA, value).apply()

    var monitorWhatsAppBusiness: Boolean
        get() = prefs.getBoolean(KEY_MONITOR_WA_BUSINESS, true)
        set(value) = prefs.edit().putBoolean(KEY_MONITOR_WA_BUSINESS, value).apply()

    var unmuteDelayMs: Long
        get() = prefs.getLong(KEY_UNMUTE_DELAY_MS, 350L).coerceIn(100L, 2000L)
        set(value) = prefs.edit().putLong(KEY_UNMUTE_DELAY_MS, value.coerceIn(100L, 2000L)).apply()

    var cooldownMs: Long
        get() = prefs.getLong(KEY_COOLDOWN_MS, 1200L).coerceIn(500L, 5000L)
        set(value) = prefs.edit().putLong(KEY_COOLDOWN_MS, value.coerceIn(500L, 5000L)).apply()

    var autoShowOverlayOnCall: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SHOW_OVERLAY, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SHOW_OVERLAY, value).apply()

    var customMuteResourceId: String
        get() = prefs.getString(KEY_CUSTOM_MUTE_ID, "").orEmpty().trim()
        set(value) = prefs.edit().putString(KEY_CUSTOM_MUTE_ID, value.trim()).apply()

    var customUnmuteKeywords: String
        get() = prefs.getString(KEY_CUSTOM_UNMUTE_KEYWORDS, "").orEmpty().trim()
        set(value) = prefs.edit().putString(KEY_CUSTOM_UNMUTE_KEYWORDS, value.trim()).apply()

    fun isPackageMonitored(packageName: String?): Boolean {
        return when (packageName) {
            PACKAGE_WHATSAPP -> monitorWhatsApp
            PACKAGE_WHATSAPP_BUSINESS -> monitorWhatsAppBusiness
            else -> false
        }
    }

    fun parsedCustomKeywords(): List<String> =
        customUnmuteKeywords
            .split(",")
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }

    companion object {
        const val PACKAGE_WHATSAPP = "com.whatsapp"
        const val PACKAGE_WHATSAPP_BUSINESS = "com.whatsapp.w4b"

        private const val PREFS_NAME = "unmute_guard_prefs"
        private const val KEY_GUARD_ENABLED = "guard_enabled"
        private const val KEY_GUARD_MODE = "guard_mode"
        private const val KEY_MONITOR_WA = "monitor_whatsapp"
        private const val KEY_MONITOR_WA_BUSINESS = "monitor_whatsapp_business"
        private const val KEY_UNMUTE_DELAY_MS = "unmute_delay_ms"
        private const val KEY_COOLDOWN_MS = "cooldown_ms"
        private const val KEY_AUTO_SHOW_OVERLAY = "auto_show_overlay"
        private const val KEY_CUSTOM_MUTE_ID = "custom_mute_resource_id"
        private const val KEY_CUSTOM_UNMUTE_KEYWORDS = "custom_unmute_keywords"
    }
}
