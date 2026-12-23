package com.unmuteguard.app.engine

/**
 * Lightweight, framework-independent snapshot of a UI node from AccessibilityNodeInfo.
 * Decoupling this lets the mute detection heuristics be thoroughly unit-tested on the JVM.
 */
data class UiNodeSnapshot(
    val index: Int,
    val parentIndex: Int = -1,
    val viewIdResourceName: String? = null,
    val contentDescription: String? = null,
    val text: String? = null,
    val stateDescription: String? = null,
    val className: String? = null,
    val isSelected: Boolean = false,
    val isChecked: Boolean = false,
    val isClickable: Boolean = false,
    val isEnabled: Boolean = true,
    val isVisibleToUser: Boolean = true
)

sealed class MuteDetectionResult {
    data object NotInCall : MuteDetectionResult()

    data class ActiveCallUnmuted(
        val muteButtonIndex: Int? = null
    ) : MuteDetectionResult()

    data class ActiveCallMuted(
        val muteButtonIndex: Int,
        val reason: String,
        val remoteMuteBannerDetected: Boolean
    ) : MuteDetectionResult()

    /**
     * User is in an active WhatsApp call and is muted (e.g., "You" tile shows mute_icon or a
     * remote-mute banner appeared), but WhatsApp's bottom call_controls_card has auto-hidden.
     */
    data class ActiveCallMutedControlsHidden(
        val reason: String,
        val remoteMuteBannerDetected: Boolean
    ) : MuteDetectionResult()
}

data class EvaluatorConfig(
    val customMuteResourceId: String = "",
    val customUnmuteKeywords: List<String> = emptyList()
)

/**
 * Evaluates a flattened list of UI nodes from WhatsApp's active window to determine:
 * 1) Whether the user is currently in a WhatsApp voice/video call (even when controls auto-hide).
 * 2) Whether the user's microphone is muted via either:
 *    - The user's own participant tile ("You" -> sibling/descendant mute_icon),
 *    - The mute_button's label / stateDescription / selected / checked state, or
 *    - A remote-mute banner ("X muted you").
 * 3) Which node is the clickable Mute/Unmute button (if currently visible).
 */
class MuteStateEvaluator {

    fun evaluate(
        nodes: List<UiNodeSnapshot>,
        config: EvaluatorConfig = EvaluatorConfig()
    ): MuteDetectionResult {
        if (nodes.isEmpty()) return MuteDetectionResult.NotInCall

        val remoteBannerDetected = hasRemoteMuteBanner(nodes)
        val hasCallScreen = hasCallScreenMarkers(nodes)
        val hasOtherCallControls = hasSupportingCallControls(nodes)
        val candidate = findMuteButtonCandidate(nodes, config)

        // Verify we are actually on a WhatsApp call screen (avoid chat "Mute notifications" screens)
        val isKnownVoipId = candidate != null &&
            isKnownMuteResourceId(candidate.viewIdResourceName, config.customMuteResourceId)
        val inCall = hasCallScreen || isKnownVoipId || (candidate != null && hasOtherCallControls) || remoteBannerDetected
        if (!inCall) {
            return MuteDetectionResult.NotInCall
        }

        val selfTileMuted = isSelfParticipantTileMuted(nodes)
        val buttonMuteReason = candidate?.let { detectMutedStateReason(it, config.customUnmuteKeywords) }

        val combinedMuteReason = when {
            buttonMuteReason != null && selfTileMuted -> "$buttonMuteReason + 'You' tile muted"
            buttonMuteReason != null -> buttonMuteReason
            selfTileMuted -> "'You' participant tile shows mute_icon"
            remoteBannerDetected -> "remote mute banner detected"
            else -> null
        }

        if (combinedMuteReason == null) {
            return MuteDetectionResult.ActiveCallUnmuted(muteButtonIndex = candidate?.index)
        }

        val fullReason = if (remoteBannerDetected && !combinedMuteReason.contains("remote")) {
            "$combinedMuteReason + remote banner"
        } else {
            combinedMuteReason
        }

        return if (candidate != null && candidate.isVisibleToUser) {
            MuteDetectionResult.ActiveCallMuted(
                muteButtonIndex = candidate.index,
                reason = fullReason,
                remoteMuteBannerDetected = remoteBannerDetected
            )
        } else {
            MuteDetectionResult.ActiveCallMutedControlsHidden(
                reason = fullReason,
                remoteMuteBannerDetected = remoteBannerDetected
            )
        }
    }

    fun isNodeMuteButton(
        node: UiNodeSnapshot,
        config: EvaluatorConfig = EvaluatorConfig()
    ): Boolean {
        if (isKnownMuteResourceId(node.viewIdResourceName, config.customMuteResourceId)) {
            return true
        }
        val combined = combinedLabel(node)
        if (combined.isEmpty()) return false
        return matchesAnyPhrase(combined, UNMUTE_PHRASES + config.customUnmuteKeywords) ||
            matchesAnyPhrase(combined, MUTE_BUTTON_PHRASES) ||
            combined == "microphone" ||
            combined == "mic"
    }

    fun hasRemoteMuteBannerText(rawText: String?): Boolean {
        if (rawText.isNullOrBlank()) return false
        val normalized = rawText.lowercase()
        return REMOTE_MUTE_BANNER_PHRASES.any { phrase -> normalized.contains(phrase) }
    }

    /**
     * Modern WhatsApp group video/voice calls display the user's own tile with a node whose
     * contentDescription/text is "You" (e.g., com.whatsapp:id/surface_view) and a visible
     * com.whatsapp:id/mute_icon ("Muted") inside the SAME participant tile container.
     * Matching within the same tile container ensures another muted participant does not
     * trigger a false positive.
     */
    private fun isSelfParticipantTileMuted(nodes: List<UiNodeSnapshot>): Boolean {
        val youMarkers = nodes.filter { node ->
            if (!node.isVisibleToUser) return@filter false
            val desc = node.contentDescription?.trim()
            val txt = node.text?.trim()
            desc.equals("You", ignoreCase = true) || txt.equals("You", ignoreCase = true)
        }
        if (youMarkers.isEmpty()) return false

        val nodeByIndex = nodes.associateBy { it.index }

        for (youNode in youMarkers) {
            val tileRootIdx = if (youNode.parentIndex >= 0) youNode.parentIndex else youNode.index
            val hasMuteIconInOwnTile = nodes.any { candidate ->
                if (!candidate.isVisibleToUser) return@any false
                if (!isParticipantMuteIcon(candidate)) return@any false
                isDescendantOf(candidate.index, tileRootIdx, nodeByIndex)
            }
            if (hasMuteIconInOwnTile) return true
        }
        return false
    }

    private fun isParticipantMuteIcon(node: UiNodeSnapshot): Boolean {
        val idPart = node.viewIdResourceName?.lowercase()?.substringAfter(":id/", "").orEmpty()
        if (idPart == "mute_icon" || idPart == "muted_icon" || idPart == "voip_mute_icon") {
            return true
        }
        val label = combinedLabel(node)
        return label == "muted" || label == "microphone muted" || label == "mic muted"
    }

    private fun isDescendantOf(
        nodeIndex: Int,
        ancestorIndex: Int,
        nodeByIndex: Map<Int, UiNodeSnapshot>
    ): Boolean {
        var currentIdx = nodeIndex
        var hops = 0
        while (currentIdx >= 0 && hops < 10) {
            if (currentIdx == ancestorIndex) return true
            currentIdx = nodeByIndex[currentIdx]?.parentIndex ?: -1
            hops++
        }
        return false
    }

    private fun hasRemoteMuteBanner(nodes: List<UiNodeSnapshot>): Boolean {
        return nodes.any { node ->
            node.isVisibleToUser &&
                (hasRemoteMuteBannerText(node.text) || hasRemoteMuteBannerText(node.contentDescription))
        }
    }

    private fun hasCallScreenMarkers(nodes: List<UiNodeSnapshot>): Boolean {
        return nodes.any { node ->
            val idPart = node.viewIdResourceName?.lowercase()?.substringAfter(":id/", "").orEmpty()
            idPart in CALL_SCREEN_RESOURCE_IDS
        }
    }

    private fun hasSupportingCallControls(nodes: List<UiNodeSnapshot>): Boolean {
        return nodes.any { node ->
            val resId = node.viewIdResourceName?.lowercase().orEmpty()
            val label = combinedLabel(node)
            CALL_CONTROL_RESOURCE_HINTS.any { resId.contains(it) } ||
                CALL_CONTROL_LABEL_HINTS.any { label.contains(it) }
        }
    }

    private fun findMuteButtonCandidate(
        nodes: List<UiNodeSnapshot>,
        config: EvaluatorConfig
    ): UiNodeSnapshot? {
        val customId = config.customMuteResourceId.trim().lowercase()
        if (customId.isNotEmpty()) {
            nodes.firstOrNull { node ->
                node.isEnabled && node.isVisibleToUser &&
                    node.viewIdResourceName?.lowercase()?.endsWith(customId) == true
            }?.let { return it }
        }

        // Priority 1: Exact/known WhatsApp VoIP mute button resource IDs
        nodes.firstOrNull { node ->
            node.isEnabled && node.isVisibleToUser &&
                isKnownMuteResourceId(node.viewIdResourceName, "")
        }?.let { return it }

        // Priority 2: Clickable control with explicit Unmute / Mute / Microphone description
        return nodes.firstOrNull { node ->
            if (!node.isEnabled || !node.isClickable || !node.isVisibleToUser) return@firstOrNull false
            val label = combinedLabel(node)
            if (label.isEmpty()) return@firstOrNull false
            if (EXCLUDED_MUTE_CONTEXTS.any { label.contains(it) }) return@firstOrNull false
            matchesAnyPhrase(label, UNMUTE_PHRASES + config.customUnmuteKeywords) ||
                matchesAnyPhrase(label, MUTE_BUTTON_PHRASES) ||
                label == "microphone" ||
                label == "mic"
        }
    }

    private fun isKnownMuteResourceId(viewId: String?, customId: String): Boolean {
        if (viewId.isNullOrBlank()) return false
        val lower = viewId.lowercase()
        if (customId.isNotBlank() && lower.endsWith(customId.lowercase())) {
            return true
        }
        val idPart = lower.substringAfter(":id/", lower)
        return KNOWN_MUTE_RESOURCE_IDS.any { idPart == it || idPart.contains(it) }
    }

    private fun detectMutedStateReason(
        button: UiNodeSnapshot,
        customUnmuteKeywords: List<String>
    ): String? {
        val label = combinedLabel(button)
        val stateDesc = button.stateDescription?.trim()?.lowercase().orEmpty()

        // 1. Explicit "Unmute" / "Turn on microphone" / "Mic off" text is always muted
        if (matchesAnyPhrase(label, UNMUTE_PHRASES + customUnmuteKeywords)) {
            return "button label indicates muted ('$label')"
        }

        // 2. Modern WhatsApp labels the button "Microphone" (positive polarity):
        //    stateDescription = "Off" / "Muted" / "Disabled" means muted; "On" means unmuted!
        val isMicrophoneLabeled = label == "microphone" || label == "mic"
        if (isMicrophoneLabeled) {
            if (stateDesc == "off" || stateDesc.contains("muted") ||
                stateDesc.contains("off") || stateDesc == "not active" ||
                stateDesc == "disabled"
            ) {
                return "microphone stateDescription indicates muted ('$stateDesc')"
            }
            if (stateDesc == "on" || stateDesc == "active" || stateDesc == "unmuted") {
                return null
            }
            // If WhatsApp sets selected/checked on mute_button without stateDescription
            if (button.isSelected || button.isChecked) {
                return "microphone toggle selected=${button.isSelected}, checked=${button.isChecked}"
            }
            return null
        }

        // 3. Traditional "Mute" button (inverted polarity: "On" / "Selected" / "Checked" means muted)
        if (stateDesc.contains("muted") || stateDesc == "on" || stateDesc == "selected" || stateDesc == "checked") {
            if (!label.contains("unmuted")) {
                return "stateDescription indicates muted ('$stateDesc')"
            }
        }

        if (button.isSelected || button.isChecked) {
            return "mute toggle selected=${button.isSelected}, checked=${button.isChecked}"
        }

        return null
    }

    private fun combinedLabel(node: UiNodeSnapshot): String {
        return listOfNotNull(node.contentDescription, node.text)
            .joinToString(" ")
            .trim()
            .lowercase()
    }

    private fun matchesAnyPhrase(text: String, phrases: List<String>): Boolean {
        return phrases.any { phrase ->
            if (phrase.isBlank()) return@any false
            if (phrase == "mute") {
                WORD_MUTE_REGEX.containsMatchIn(text)
            } else {
                text.contains(phrase)
            }
        }
    }

    companion object {
        private val WORD_MUTE_REGEX = Regex("\\bmute\\b")

        private val CALL_SCREEN_RESOURCE_IDS = setOf(
            "call_screen_root",
            "call_screen",
            "call_controls_card",
            "call_grid",
            "call_grid_recycler_view",
            "in_call_banner_group",
            "call_screen_header_view"
        )

        private val KNOWN_MUTE_RESOURCE_IDS = listOf(
            "mute_button",
            "mute_btn",
            "voip_mute_btn",
            "footer_mute_btn",
            "call_mute_btn",
            "audio_mute_btn",
            "toggle_mute"
        )

        private val UNMUTE_PHRASES = listOf(
            "unmute",
            "turn on mic",
            "turn on microphone",
            "microphone off",
            "mic off",
            "mic muted",
            "microphone is off",
            "you are muted"
        )

        private val MUTE_BUTTON_PHRASES = listOf(
            "mute",
            "turn off mic",
            "turn off microphone",
            "microphone on",
            "mic on"
        )

        private val EXCLUDED_MUTE_CONTEXTS = listOf(
            "notification",
            "notifications",
            "chat",
            "video",
            "status",
            "group notifications"
        )

        private val REMOTE_MUTE_BANNER_PHRASES = listOf(
            "muted you",
            "you were muted",
            "you've been muted",
            "you have been muted",
            "muted your mic",
            "muted your microphone",
            "muted everyone"
        )

        private val CALL_CONTROL_RESOURCE_HINTS = listOf(
            "end_call",
            "hangup",
            "call_hangup",
            "speaker_btn",
            "audio_route",
            "camera_button",
            "toggle_video",
            "minimize_btn",
            "voip_",
            "call_controls",
            "call_timer"
        )

        private val CALL_CONTROL_LABEL_HINTS = listOf(
            "end call",
            "leave call",
            "speaker",
            "select audio device",
            "bluetooth",
            "switch camera",
            "turn on camera",
            "turn off camera",
            "minimize call",
            "add participant"
        )
    }
}
