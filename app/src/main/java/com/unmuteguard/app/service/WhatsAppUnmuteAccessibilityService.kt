package com.unmuteguard.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentCallbacks2
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.unmuteguard.app.data.GuardPreferences
import com.unmuteguard.app.data.GuardStateBus
import com.unmuteguard.app.engine.EvaluatorConfig
import com.unmuteguard.app.engine.MuteDecisionEngine
import com.unmuteguard.app.engine.MuteDetectionResult
import com.unmuteguard.app.engine.MuteStateEvaluator
import com.unmuteguard.app.engine.UiNodeSnapshot
import com.unmuteguard.app.engine.UnmuteDecision
import com.unmuteguard.app.overlay.FloatingGuardOverlayService

class WhatsAppUnmuteAccessibilityService : AccessibilityService() {

    private val prefs by lazy { GuardPreferences(this) }
    private val evaluator = MuteStateEvaluator()
    private val decisionEngine = MuteDecisionEngine()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var pendingUnmuteRunnable: Runnable? = null
    private var pendingWakeRunnable: Runnable? = null
    private var lastScanTimeMs: Long = 0L
    private var watchdogRunning: Boolean = false

    private val inCallWatchdog = object : Runnable {
        override fun run() {
            if (!watchdogRunning) return
            if (prefs.isGuardEnabled) {
                scanActiveWhatsAppWindow(currentEvaluatorConfig(), SystemClock.elapsedRealtime())
            }
            if (watchdogRunning) {
                mainHandler.postDelayed(this, IN_CALL_WATCHDOG_INTERVAL_MS)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        GuardStateBus.setAccessibilityConnected(true)
        GuardStateBus.setGuardEnabled(prefs.isGuardEnabled)
        GuardStateBus.log("Accessibility guard service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val pkg = event.packageName?.toString()
        if (!prefs.isPackageMonitored(pkg)) {
            return
        }

        val nowMs = SystemClock.elapsedRealtime()
        val config = currentEvaluatorConfig()

        // Handle user-triggered resume from the floating overlay pill
        if (GuardStateBus.pendingResumeFromSelfMute) {
            GuardStateBus.pendingResumeFromSelfMute = false
            decisionEngine.onManualResumeFromOverlay()
            GuardStateBus.setSelfMutedPaused(false)
            GuardStateBus.log("Resumed guard from floating overlay")
        }

        // 1. Detect if the user manually tapped WhatsApp's Mute button
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            val clickedSnapshot = event.source?.toSnapshot(index = 0, parentIndex = -1)
            if (clickedSnapshot != null && evaluator.isNodeMuteButton(clickedSnapshot, config)) {
                decisionEngine.onUserClickedMuteButton(nowMs)
                GuardStateBus.log("Detected manual tap on mute control")
            }
        }

        // 2. Detect remote-mute toast / live-region pane / legacy announcement immediately
        val isLegacyAnnouncement = Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA &&
            @Suppress("DEPRECATION") (event.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT)
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
            isLegacyAnnouncement ||
            (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && event.text.isNotEmpty())
        ) {
            val announcement = event.text.joinToString(" ")
            if (evaluator.hasRemoteMuteBannerText(announcement)) {
                decisionEngine.onRemoteMuteBannerSeen(nowMs)
                GuardStateBus.log("Remote mute alert detected: \"$announcement\"", isHighlight = true)
            }
        }

        // 3. Throttle rapid content-change bursts so scanning stays lightweight
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            (nowMs - lastScanTimeMs) < MIN_SCAN_INTERVAL_MS &&
            !GuardStateBus.pendingUiInspectDump
        ) {
            return
        }
        lastScanTimeMs = nowMs

        scanActiveWhatsAppWindow(config, nowMs)
    }

    override fun onInterrupt() {
        cancelPendingActions()
        stopInCallWatchdog()
        GuardStateBus.log("Accessibility service interrupted")
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            GuardStateBus.trimLogsForLowMemory()
        }
    }

    override fun onDestroy() {
        cancelPendingActions()
        stopInCallWatchdog()
        GuardStateBus.setAccessibilityConnected(false)
        GuardStateBus.setInWhatsAppCall(false)
        super.onDestroy()
    }

    private fun scanActiveWhatsAppWindow(config: EvaluatorConfig, nowMs: Long) {
        val root = findWhatsAppRootWindow()
        if (root == null) {
            if (GuardStateBus.state.value.isInWhatsAppCall) {
                GuardStateBus.setInWhatsAppCall(false)
                stopInCallWatchdog()
                cancelPendingActions()
                GuardTileService.requestRefresh(this)
            }
            return
        }

        val snapshots = ArrayList<UiNodeSnapshot>(96)
        collectSnapshots(root, parentIndex = -1, out = snapshots, depth = 0)

        if (GuardStateBus.pendingUiInspectDump) {
            GuardStateBus.pendingUiInspectDump = false
            logClickableCallControls(snapshots)
        }

        val detection = evaluator.evaluate(snapshots, config)
        val inCall = detection !is MuteDetectionResult.NotInCall
        val wasInCall = GuardStateBus.state.value.isInWhatsAppCall
        GuardStateBus.setInWhatsAppCall(inCall)

        if (inCall && !wasInCall) {
            GuardStateBus.log("Active WhatsApp call detected")
            startInCallWatchdog()
            GuardTileService.requestRefresh(this)
            maybeAutoStartOverlay()
        } else if (!inCall && wasInCall) {
            cancelPendingActions()
            stopInCallWatchdog()
            GuardTileService.requestRefresh(this)
            GuardStateBus.log("WhatsApp call ended or minimized")
        }

        val decision = decisionEngine.decide(
            detection = detection,
            guardEnabled = prefs.isGuardEnabled,
            mode = prefs.guardMode,
            unmuteDelayMs = prefs.unmuteDelayMs,
            cooldownMs = prefs.cooldownMs,
            nowMs = nowMs
        )

        when (decision) {
            is UnmuteDecision.DoNothing -> {
                if (detection is MuteDetectionResult.ActiveCallUnmuted) {
                    cancelPendingActions()
                    GuardStateBus.setSelfMutedPaused(false)
                }
            }

            is UnmuteDecision.RespectSelfMute -> {
                cancelPendingActions()
                GuardStateBus.setSelfMutedPaused(true)
            }

            is UnmuteDecision.CircuitBreakerTripped -> {
                cancelPendingActions()
                GuardStateBus.log(decision.reason)
            }

            is UnmuteDecision.WakeControlsToUnmute -> {
                scheduleControlsWake(decision.delayMs, decision.reason)
            }

            is UnmuteDecision.TriggerUnmute -> {
                cancelPendingWake()
                scheduleFreshUnmuteClick(decision.delayMs, decision.reason)
            }
        }
    }

    private fun startInCallWatchdog() {
        if (watchdogRunning) return
        watchdogRunning = true
        mainHandler.postDelayed(inCallWatchdog, IN_CALL_WATCHDOG_INTERVAL_MS)
    }

    private fun stopInCallWatchdog() {
        watchdogRunning = false
        mainHandler.removeCallbacks(inCallWatchdog)
    }

    private fun scheduleControlsWake(delayMs: Long, reason: String) {
        if (pendingWakeRunnable != null || pendingUnmuteRunnable != null) return

        val runnable = Runnable {
            pendingWakeRunnable = null
            executeControlsWake(reason)
        }
        pendingWakeRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun scheduleFreshUnmuteClick(delayMs: Long, reason: String) {
        if (pendingUnmuteRunnable != null) return

        val runnable = Runnable {
            pendingUnmuteRunnable = null
            executeFreshUnmute(reason)
        }
        pendingUnmuteRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingWake() {
        pendingWakeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingWakeRunnable = null
    }

    private fun cancelPendingActions() {
        cancelPendingWake()
        pendingUnmuteRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingUnmuteRunnable = null
    }

    /**
     * In WhatsApp video group calls, call_controls_card auto-hides after a few seconds.
     * Tap the safe center of the call screen to reveal mute_button, then immediately re-scan.
     */
    private fun executeControlsWake(reason: String) {
        if (!prefs.isGuardEnabled) return
        val root = findWhatsAppRootWindow() ?: return

        val screenRect = Rect()
        root.getBoundsInScreen(screenRect)
        if (screenRect.isEmpty) return

        val tapX = screenRect.centerX().toFloat()
        val tapY = (screenRect.top + screenRect.height() * 0.48f)

        decisionEngine.onControlsWakeExecuted(SystemClock.elapsedRealtime())
        GuardStateBus.log("Muted while controls hidden ($reason) — waking call controls")

        val tapped = dispatchTapGesture(tapX, tapY)
        if (tapped) {
            mainHandler.postDelayed({
                if (prefs.isGuardEnabled) {
                    scanActiveWhatsAppWindow(currentEvaluatorConfig(), SystemClock.elapsedRealtime())
                }
            }, POST_WAKE_RESCAN_DELAY_MS)
        } else {
            GuardStateBus.log("Could not dispatch tap gesture to wake call controls")
        }
    }

    /**
     * Re-scans the live WhatsApp window right before clicking so we never click a stale button
     * if the call ended or the user already unmuted during the reaction delay.
     */
    private fun executeFreshUnmute(reason: String) {
        if (!prefs.isGuardEnabled) return

        val config = currentEvaluatorConfig()
        val root = findWhatsAppRootWindow() ?: return
        val flatNodes = ArrayList<AccessibilityNodeInfo>(96)
        val snapshots = ArrayList<UiNodeSnapshot>(96)
        try {
            collectNodesAndSnapshots(root, parentIndex = -1, nodesOut = flatNodes, snapshotsOut = snapshots, depth = 0)
            val freshDetection = evaluator.evaluate(snapshots, config)
            if (freshDetection !is MuteDetectionResult.ActiveCallMuted) {
                return
            }

            val targetNode = flatNodes.getOrNull(freshDetection.muteButtonIndex) ?: return
            val clickableNode = findClickableAncestor(targetNode) ?: targetNode

            var clicked = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!clicked) {
                val rect = Rect()
                clickableNode.getBoundsInScreen(rect)
                if (!rect.isEmpty) {
                    clicked = dispatchTapGesture(rect.centerX().toFloat(), rect.centerY().toFloat())
                }
            }

            if (clicked) {
                decisionEngine.onSyntheticUnmuteExecuted(SystemClock.elapsedRealtime())
                GuardStateBus.recordAutoUnmute(reason)
                GuardTileService.requestRefresh(this)
            } else {
                GuardStateBus.log("Found muted mic, but click failed on target node")
            }
        } finally {
            flatNodes.clear()
        }
    }

    private fun dispatchTapGesture(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun findWhatsAppRootWindow(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        if (active != null && prefs.isPackageMonitored(active.packageName?.toString())) {
            return active
        }
        return windows.orEmpty().firstOrNull { window ->
            prefs.isPackageMonitored(window.root?.packageName?.toString())
        }?.root
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isClickable && current.isEnabled) {
                return current
            }
            current = current.parent
            depth++
        }
        return null
    }

    /**
     * Memory-friendly single-pass snapshot traversal (does not retain AccessibilityNodeInfo refs).
     */
    private fun collectSnapshots(
        node: AccessibilityNodeInfo?,
        parentIndex: Int,
        out: MutableList<UiNodeSnapshot>,
        depth: Int
    ) {
        if (node == null || depth > MAX_TREE_DEPTH || out.size >= MAX_SCAN_NODES) return
        val myIndex = out.size
        out.add(node.toSnapshot(index = myIndex, parentIndex = parentIndex))
        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= MAX_SCAN_NODES) break
            collectSnapshots(node.getChild(i), myIndex, out, depth + 1)
        }
    }

    private fun collectNodesAndSnapshots(
        node: AccessibilityNodeInfo?,
        parentIndex: Int,
        nodesOut: MutableList<AccessibilityNodeInfo>,
        snapshotsOut: MutableList<UiNodeSnapshot>,
        depth: Int
    ) {
        if (node == null || depth > MAX_TREE_DEPTH || nodesOut.size >= MAX_SCAN_NODES) return
        val myIndex = nodesOut.size
        nodesOut.add(node)
        snapshotsOut.add(node.toSnapshot(index = myIndex, parentIndex = parentIndex))
        val count = node.childCount
        for (i in 0 until count) {
            if (nodesOut.size >= MAX_SCAN_NODES) break
            collectNodesAndSnapshots(node.getChild(i), myIndex, nodesOut, snapshotsOut, depth + 1)
        }
    }

    private fun AccessibilityNodeInfo.toSnapshot(index: Int, parentIndex: Int): UiNodeSnapshot {
        val stateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            stateDescription?.toString()
        } else {
            null
        }
        val checkedValue = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
        } else {
            @Suppress("DEPRECATION")
            isChecked
        }
        return UiNodeSnapshot(
            index = index,
            parentIndex = parentIndex,
            viewIdResourceName = viewIdResourceName,
            contentDescription = contentDescription?.toString(),
            text = text?.toString(),
            stateDescription = stateDesc,
            className = className?.toString(),
            isSelected = isSelected,
            isChecked = checkedValue,
            isClickable = isClickable,
            isEnabled = isEnabled,
            isVisibleToUser = isVisibleToUser
        )
    }

    private fun currentEvaluatorConfig(): EvaluatorConfig {
        return EvaluatorConfig(
            customMuteResourceId = prefs.customMuteResourceId,
            customUnmuteKeywords = prefs.parsedCustomKeywords()
        )
    }

    private fun maybeAutoStartOverlay() {
        if (!prefs.autoShowOverlayOnCall) return
        if (!Settings.canDrawOverlays(this)) return
        if (GuardStateBus.state.value.isOverlayRunning) return

        val intent = Intent(this, FloatingGuardOverlayService::class.java).apply {
            action = FloatingGuardOverlayService.ACTION_START
        }
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (e: Exception) {
            GuardStateBus.log("Could not auto-start overlay: ${e.localizedMessage}")
        }
    }

    private fun logClickableCallControls(snapshots: List<UiNodeSnapshot>) {
        val interesting = snapshots.filter {
            it.isVisibleToUser && (it.isClickable || !it.contentDescription.isNullOrBlank())
        }.take(16)

        if (interesting.isEmpty()) {
            GuardStateBus.log("UI Inspect: No labeled controls found in active WhatsApp window")
            return
        }

        GuardStateBus.log("UI Inspect captured ${interesting.size} controls:", isHighlight = true)
        interesting.forEach { node ->
            val shortId = node.viewIdResourceName?.substringAfter(":id/", node.viewIdResourceName) ?: "-"
            val desc = node.contentDescription ?: node.text ?: "-"
            val st = node.stateDescription ?: "-"
            GuardStateBus.log("  id=$shortId | desc='$desc' | st='$st' | sel=${node.isSelected} chk=${node.isChecked}")
        }
    }

    companion object {
        private const val MIN_SCAN_INTERVAL_MS = 180L
        private const val POST_WAKE_RESCAN_DELAY_MS = 320L
        private const val IN_CALL_WATCHDOG_INTERVAL_MS = 1500L
        private const val MAX_SCAN_NODES = 220
        private const val MAX_TREE_DEPTH = 24
    }
}
