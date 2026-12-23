package com.unmuteguard.app.service

import android.app.Notification
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.unmuteguard.app.data.GuardPreferences
import com.unmuteguard.app.data.GuardStateBus

/**
 * Optional background layer: when WhatsApp is minimized during a call, WhatsApp's ongoing
 * call notification includes an "Unmute" action button when you are muted.
 * This service triggers that action automatically while the Guard is active and not self-muted.
 */
class CallNotificationUnmuteService : NotificationListenerService() {

    private val prefs by lazy { GuardPreferences(this) }
    private var lastNotificationUnmuteMs: Long = 0L

    override fun onListenerConnected() {
        super.onListenerConnected()
        GuardStateBus.log("Notification unmute listener connected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (!prefs.isGuardEnabled) return
        if (!prefs.isPackageMonitored(sbn.packageName)) return

        // If the user intentionally muted themselves in Smart Mode, respect that state
        if (GuardStateBus.state.value.isSelfMutedPaused) return

        val notification = sbn.notification ?: return
        val isOngoingCall = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            notification.category == Notification.CATEGORY_CALL
        if (!isOngoingCall) return

        val actions = notification.actions ?: return
        val customKeywords = prefs.parsedCustomKeywords()
        val unmuteKeywords = DEFAULT_UNMUTE_ACTION_KEYWORDS + customKeywords

        val unmuteAction = actions.firstOrNull { action ->
            val title = action.title?.toString()?.trim()?.lowercase().orEmpty()
            title.isNotEmpty() && unmuteKeywords.any { title.contains(it) }
        } ?: return

        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastNotificationUnmuteMs < prefs.cooldownMs) return

        try {
            unmuteAction.actionIntent?.send()
            lastNotificationUnmuteMs = nowMs
            GuardStateBus.recordAutoUnmute("background call notification ('${unmuteAction.title}')")
        } catch (e: Exception) {
            GuardStateBus.log("Background notification unmute failed: ${e.localizedMessage}")
        }
    }

    companion object {
        private val DEFAULT_UNMUTE_ACTION_KEYWORDS = listOf(
            "unmute",
            "mic on",
            "turn on mic"
        )
    }
}
