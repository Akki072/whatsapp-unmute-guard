package com.unmuteguard.app.engine

import com.unmuteguard.app.data.GuardMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MuteDecisionEngineTest {

    private val evaluator = MuteStateEvaluator()

    @Test
    fun detectsMutedCallByResourceIdAndSelectedState() {
        val nodes = listOf(
            UiNodeSnapshot(
                index = 0,
                viewIdResourceName = "com.whatsapp:id/end_call_btn",
                contentDescription = "End call",
                isClickable = true
            ),
            UiNodeSnapshot(
                index = 1,
                viewIdResourceName = "com.whatsapp:id/mute_btn",
                contentDescription = "Mute",
                isSelected = true,
                isClickable = true
            )
        )

        val result = evaluator.evaluate(nodes)
        assertTrue(result is MuteDetectionResult.ActiveCallMuted)
        assertEquals(1, (result as MuteDetectionResult.ActiveCallMuted).muteButtonIndex)
    }

    @Test
    fun detectsMutedCallByUnmuteContentDescription() {
        val nodes = listOf(
            UiNodeSnapshot(index = 0, contentDescription = "Speaker", isClickable = true),
            UiNodeSnapshot(index = 1, contentDescription = "Unmute", isClickable = true)
        )

        val result = evaluator.evaluate(nodes)
        assertTrue(result is MuteDetectionResult.ActiveCallMuted)
        assertEquals(1, (result as MuteDetectionResult.ActiveCallMuted).muteButtonIndex)
    }

    @Test
    fun detectsMutedWhatsAppVideoCallWhenControlsHiddenUsingYouTileMuteIcon() {
        val nodes = listOf(
            UiNodeSnapshot(index = 0, parentIndex = -1, viewIdResourceName = "com.whatsapp:id/call_screen_root"),
            // Another participant tile (unmuted)
            UiNodeSnapshot(index = 1, parentIndex = 0),
            UiNodeSnapshot(index = 2, parentIndex = 1, viewIdResourceName = "com.whatsapp:id/surface_view", contentDescription = "Kuwar Lt"),
            // User's own tile ("You") with visible mute_icon
            UiNodeSnapshot(index = 3, parentIndex = 0),
            UiNodeSnapshot(index = 4, parentIndex = 3, viewIdResourceName = "com.whatsapp:id/surface_view", contentDescription = "You"),
            UiNodeSnapshot(index = 5, parentIndex = 3, viewIdResourceName = "com.whatsapp:id/video_container"),
            UiNodeSnapshot(index = 6, parentIndex = 5, viewIdResourceName = "com.whatsapp:id/mute_icon", contentDescription = "Muted")
        )

        val result = evaluator.evaluate(nodes)
        assertTrue(result is MuteDetectionResult.ActiveCallMutedControlsHidden)

        val engine = MuteDecisionEngine()
        val decision = engine.decide(result, true, GuardMode.SMART_REMOTE_ONLY, 350L, 1200L, 20_000L)
        assertTrue(decision is UnmuteDecision.WakeControlsToUnmute)
    }

    @Test
    fun detectsMutedWhatsAppCallWithMicrophoneButtonAndYouTileMuteIcon() {
        val nodes = listOf(
            UiNodeSnapshot(index = 0, parentIndex = -1, viewIdResourceName = "com.whatsapp:id/call_screen_root"),
            UiNodeSnapshot(index = 1, parentIndex = 0),
            UiNodeSnapshot(index = 2, parentIndex = 1, viewIdResourceName = "com.whatsapp:id/surface_view", contentDescription = "You"),
            UiNodeSnapshot(index = 3, parentIndex = 1, viewIdResourceName = "com.whatsapp:id/video_container"),
            UiNodeSnapshot(index = 4, parentIndex = 3, viewIdResourceName = "com.whatsapp:id/mute_icon", contentDescription = "Muted"),
            UiNodeSnapshot(
                index = 5,
                parentIndex = 0,
                viewIdResourceName = "com.whatsapp:id/mute_button",
                contentDescription = "Microphone",
                isClickable = true
            )
        )

        val result = evaluator.evaluate(nodes)
        assertTrue(result is MuteDetectionResult.ActiveCallMuted)
        assertEquals(5, (result as MuteDetectionResult.ActiveCallMuted).muteButtonIndex)
    }

    @Test
    fun ignoresOtherParticipantMuteIconWhenYouAreUnmuted() {
        val nodes = listOf(
            UiNodeSnapshot(index = 0, parentIndex = -1, viewIdResourceName = "com.whatsapp:id/call_screen_root"),
            // Other participant is muted
            UiNodeSnapshot(index = 1, parentIndex = 0),
            UiNodeSnapshot(index = 2, parentIndex = 1, viewIdResourceName = "com.whatsapp:id/surface_view", contentDescription = "Friend"),
            UiNodeSnapshot(index = 3, parentIndex = 1, viewIdResourceName = "com.whatsapp:id/mute_icon", contentDescription = "Muted"),
            // You are NOT muted
            UiNodeSnapshot(index = 4, parentIndex = 0),
            UiNodeSnapshot(index = 5, parentIndex = 4, viewIdResourceName = "com.whatsapp:id/surface_view", contentDescription = "You"),
            UiNodeSnapshot(
                index = 6,
                parentIndex = 0,
                viewIdResourceName = "com.whatsapp:id/mute_button",
                contentDescription = "Microphone",
                stateDescription = "On",
                isClickable = true
            )
        )

        val result = evaluator.evaluate(nodes)
        assertTrue(result is MuteDetectionResult.ActiveCallUnmuted)
    }

    @Test
    fun microphoneButtonWithStateDescriptionOffIsDetectedAsMuted() {
        val nodes = listOf(
            UiNodeSnapshot(index = 0, parentIndex = -1, viewIdResourceName = "com.whatsapp:id/call_controls_card"),
            UiNodeSnapshot(
                index = 1,
                parentIndex = 0,
                viewIdResourceName = "com.whatsapp:id/mute_button",
                contentDescription = "Microphone",
                stateDescription = "Off",
                isClickable = true
            )
        )

        val result = evaluator.evaluate(nodes)
        assertTrue(result is MuteDetectionResult.ActiveCallMuted)
        assertEquals(1, (result as MuteDetectionResult.ActiveCallMuted).muteButtonIndex)
    }

    @Test
    fun ignoresChatMuteNotificationsOutsideCall() {
        val nodes = listOf(
            UiNodeSnapshot(index = 0, text = "Mute notifications", isClickable = true)
        )

        val result = evaluator.evaluate(nodes)
        assertEquals(MuteDetectionResult.NotInCall, result)
    }

    @Test
    fun smartModeRespectsManualSelfMute() {
        val engine = MuteDecisionEngine()
        val muted = MuteDetectionResult.ActiveCallMuted(
            muteButtonIndex = 1,
            reason = "selected=true",
            remoteMuteBannerDetected = false
        )

        engine.onUserClickedMuteButton(nowMs = 10_000L)
        val decision = engine.decide(
            detection = muted,
            guardEnabled = true,
            mode = GuardMode.SMART_REMOTE_ONLY,
            unmuteDelayMs = 350L,
            cooldownMs = 1200L,
            nowMs = 10_300L
        )

        assertTrue(decision is UnmuteDecision.RespectSelfMute)
        assertTrue(engine.isSelfMutedPaused)
    }

    @Test
    fun smartModeCountersRemoteMuteWithoutUserClick() {
        val engine = MuteDecisionEngine()
        val muted = MuteDetectionResult.ActiveCallMuted(
            muteButtonIndex = 2,
            reason = "button label indicates muted ('unmute') + remote banner",
            remoteMuteBannerDetected = true
        )

        val decision = engine.decide(
            detection = muted,
            guardEnabled = true,
            mode = GuardMode.SMART_REMOTE_ONLY,
            unmuteDelayMs = 350L,
            cooldownMs = 1200L,
            nowMs = 20_000L
        )

        assertTrue(decision is UnmuteDecision.TriggerUnmute)
        assertEquals(2, (decision as UnmuteDecision.TriggerUnmute).muteButtonIndex)
        assertFalse(engine.isSelfMutedPaused)
    }

    @Test
    fun strictModeOverridesSelfMute() {
        val engine = MuteDecisionEngine()
        val muted = MuteDetectionResult.ActiveCallMuted(
            muteButtonIndex = 1,
            reason = "selected=true",
            remoteMuteBannerDetected = false
        )

        engine.onUserClickedMuteButton(nowMs = 10_000L)
        val decision = engine.decide(
            detection = muted,
            guardEnabled = true,
            mode = GuardMode.STRICT_ALWAYS_UNMUTE,
            unmuteDelayMs = 300L,
            cooldownMs = 1200L,
            nowMs = 10_200L
        )

        assertTrue(decision is UnmuteDecision.TriggerUnmute)
    }

    @Test
    fun circuitBreakerStopsInfiniteClickLoop() {
        val engine = MuteDecisionEngine()
        val muted = MuteDetectionResult.ActiveCallMuted(
            muteButtonIndex = 1,
            reason = "selected=true",
            remoteMuteBannerDetected = false
        )

        var now = 10_000L
        repeat(4) {
            val decision = engine.decide(muted, true, GuardMode.STRICT_ALWAYS_UNMUTE, 200L, 1000L, now)
            assertTrue(decision is UnmuteDecision.TriggerUnmute)
            engine.onSyntheticUnmuteExecuted(now)
            now += 1100L
        }

        val fifth = engine.decide(muted, true, GuardMode.STRICT_ALWAYS_UNMUTE, 200L, 1000L, now)
        assertTrue(fifth is UnmuteDecision.CircuitBreakerTripped)
    }
}
