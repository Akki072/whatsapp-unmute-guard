package com.unmuteguard.app.engine

import com.unmuteguard.app.data.GuardMode

sealed class UnmuteDecision {
    data object DoNothing : UnmuteDecision()
    data class RespectSelfMute(val reason: String) : UnmuteDecision()
    data class WakeControlsToUnmute(
        val delayMs: Long,
        val reason: String
    ) : UnmuteDecision()
    data class TriggerUnmute(
        val muteButtonIndex: Int,
        val delayMs: Long,
        val reason: String
    ) : UnmuteDecision()
    data class CircuitBreakerTripped(val reason: String) : UnmuteDecision()
}

/**
 * Pure-Kotlin state machine that decides whether to click Unmute, wake auto-hidden video call
 * controls first, respect a user's manual self-mute, enforce cooldowns, or trip the circuit
 * breaker if repeated clicks fail to unmute.
 */
class MuteDecisionEngine {

    private var lastUserMuteClickMs: Long = 0L
    private var lastSyntheticUnmuteMs: Long = 0L
    private var lastControlsWakeMs: Long = 0L
    private var lastRemoteBannerMs: Long = 0L
    private var selfMutedPaused: Boolean = false
    private var consecutiveUnmuteAttempts: Int = 0
    private var firstAttemptWindowMs: Long = 0L

    val isSelfMutedPaused: Boolean
        get() = selfMutedPaused

    fun onCallEnded() {
        selfMutedPaused = false
        consecutiveUnmuteAttempts = 0
        firstAttemptWindowMs = 0L
        lastRemoteBannerMs = 0L
    }

    fun onUserClickedMuteButton(nowMs: Long) {
        if (nowMs - lastSyntheticUnmuteMs <= SYNTHETIC_CLICK_ECHO_WINDOW_MS) {
            return
        }
        lastUserMuteClickMs = nowMs
    }

    fun onRemoteMuteBannerSeen(nowMs: Long) {
        lastRemoteBannerMs = nowMs
        selfMutedPaused = false
    }

    fun onManualResumeFromOverlay() {
        selfMutedPaused = false
        consecutiveUnmuteAttempts = 0
    }

    fun onControlsWakeExecuted(nowMs: Long) {
        lastControlsWakeMs = nowMs
    }

    fun onSyntheticUnmuteExecuted(nowMs: Long) {
        lastSyntheticUnmuteMs = nowMs
        if (consecutiveUnmuteAttempts == 0 || nowMs - firstAttemptWindowMs > CIRCUIT_BREAKER_WINDOW_MS) {
            firstAttemptWindowMs = nowMs
            consecutiveUnmuteAttempts = 1
        } else {
            consecutiveUnmuteAttempts += 1
        }
    }

    fun decide(
        detection: MuteDetectionResult,
        guardEnabled: Boolean,
        mode: GuardMode,
        unmuteDelayMs: Long,
        cooldownMs: Long,
        nowMs: Long
    ): UnmuteDecision {
        if (!guardEnabled) {
            selfMutedPaused = false
            return UnmuteDecision.DoNothing
        }

        when (detection) {
            is MuteDetectionResult.NotInCall -> {
                onCallEnded()
                return UnmuteDecision.DoNothing
            }

            is MuteDetectionResult.ActiveCallUnmuted -> {
                selfMutedPaused = false
                consecutiveUnmuteAttempts = 0
                return UnmuteDecision.DoNothing
            }

            is MuteDetectionResult.ActiveCallMuted -> {
                return evaluateMutedState(
                    muteButtonIndex = detection.muteButtonIndex,
                    reason = detection.reason,
                    remoteMuteBannerDetected = detection.remoteMuteBannerDetected,
                    mode = mode,
                    unmuteDelayMs = unmuteDelayMs,
                    cooldownMs = cooldownMs,
                    nowMs = nowMs
                )
            }

            is MuteDetectionResult.ActiveCallMutedControlsHidden -> {
                return evaluateMutedState(
                    muteButtonIndex = null,
                    reason = detection.reason,
                    remoteMuteBannerDetected = detection.remoteMuteBannerDetected,
                    mode = mode,
                    unmuteDelayMs = unmuteDelayMs,
                    cooldownMs = cooldownMs,
                    nowMs = nowMs
                )
            }
        }
    }

    private fun evaluateMutedState(
        muteButtonIndex: Int?,
        reason: String,
        remoteMuteBannerDetected: Boolean,
        mode: GuardMode,
        unmuteDelayMs: Long,
        cooldownMs: Long,
        nowMs: Long
    ): UnmuteDecision {
        if (remoteMuteBannerDetected) {
            onRemoteMuteBannerSeen(nowMs)
        }

        if (nowMs - lastSyntheticUnmuteMs < cooldownMs) {
            return UnmuteDecision.DoNothing
        }

        val hasRecentRemoteBanner = (nowMs - lastRemoteBannerMs) <= REMOTE_BANNER_FRESHNESS_MS

        if (mode == GuardMode.SMART_REMOTE_ONLY && !hasRecentRemoteBanner) {
            val userJustClickedMute = (nowMs - lastUserMuteClickMs) <= USER_MUTE_CLICK_GRACE_MS
            if (selfMutedPaused || userJustClickedMute) {
                selfMutedPaused = true
                return UnmuteDecision.RespectSelfMute("User tapped Mute manually")
            }
        }

        if (consecutiveUnmuteAttempts >= MAX_CONSECUTIVE_ATTEMPTS &&
            (nowMs - firstAttemptWindowMs) <= CIRCUIT_BREAKER_WINDOW_MS
        ) {
            return UnmuteDecision.CircuitBreakerTripped(
                "Paused after $MAX_CONSECUTIVE_ATTEMPTS rapid attempts without unmute confirmation"
            )
        }

        if (muteButtonIndex == null) {
            // Controls are auto-hidden in video call — tap screen gently to reveal mute_button
            if (nowMs - lastControlsWakeMs < CONTROLS_WAKE_COOLDOWN_MS) {
                return UnmuteDecision.DoNothing
            }
            return UnmuteDecision.WakeControlsToUnmute(
                delayMs = unmuteDelayMs.coerceAtMost(250L),
                reason = reason
            )
        }

        return UnmuteDecision.TriggerUnmute(
            muteButtonIndex = muteButtonIndex,
            delayMs = unmuteDelayMs,
            reason = reason
        )
    }

    companion object {
        private const val SYNTHETIC_CLICK_ECHO_WINDOW_MS = 700L
        private const val USER_MUTE_CLICK_GRACE_MS = 1800L
        private const val REMOTE_BANNER_FRESHNESS_MS = 4000L
        private const val CONTROLS_WAKE_COOLDOWN_MS = 1400L
        private const val CIRCUIT_BREAKER_WINDOW_MS = 8000L
        private const val MAX_CONSECUTIVE_ATTEMPTS = 4
    }
}
