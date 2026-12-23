package com.unmuteguard.app.overlay

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.unmuteguard.app.MainActivity
import com.unmuteguard.app.R
import com.unmuteguard.app.data.GuardPreferences
import com.unmuteguard.app.data.GuardStateBus
import com.unmuteguard.app.data.GuardUiState
import com.unmuteguard.app.service.GuardTileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

class FloatingGuardOverlayService : Service() {

    private val prefs by lazy { GuardPreferences(this) }
    private lateinit var windowManager: WindowManager
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var stateObserverJob: Job? = null
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var statusDot: View? = null
    private var titleText: TextView? = null
    private var subText: TextView? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_GUARD -> {
                toggleGuardFromOverlay()
                updateNotification()
                return START_STICKY
            }
        }

        if (!Settings.canDrawOverlays(this)) {
            GuardStateBus.log("Overlay permission missing — cannot show floating pill")
            stopSelf()
            return START_NOT_STICKY
        }

        startInForeground()
        attachOverlayIfNeeded()
        observeState()
        GuardStateBus.setOverlayRunning(true)
        return START_STICKY
    }

    /**
     * Android 17 enforces full resizability & orientation adaptability across phones, foldables,
     * and large screens (sw >= 600dp). Re-clamp the floating pill whenever configuration changes.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        clampOverlayIntoSafeBounds()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            GuardStateBus.trimLogsForLowMemory()
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        detachOverlay()
        GuardStateBus.setOverlayRunning(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startInForeground() {
        val notification = buildNotification(GuardStateBus.state.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_overlay_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_overlay_desc)
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(uiState: GuardUiState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingGuardOverlayService::class.java).setAction(ACTION_TOGGLE_GUARD),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, FloatingGuardOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleLabel = if (uiState.isGuardEnabled) "Pause Guard" else "Resume Guard"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield_guard)
            .setContentTitle("UnmuteGuard Overlay")
            .setContentText(uiState.statusLine)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openAppIntent)
            .addAction(0, toggleLabel, toggleIntent)
            .addAction(0, "Hide Overlay", stopIntent)
            .build()
    }

    private fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(GuardStateBus.state.value))
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun attachOverlayIfNeeded() {
        if (overlayView != null) return

        val view = LayoutInflater.from(this).inflate(R.layout.overlay_guard_pill, null)
        statusDot = view.findViewById(R.id.overlayStatusDot)
        titleText = view.findViewById(R.id.overlayTitleText)
        subText = view.findViewById(R.id.overlaySubText)
        val closeBtn = view.findViewById<TextView>(R.id.overlayCloseBtn)

        closeBtn.setOnClickListener {
            GuardStateBus.log("Overlay closed from floating pill")
            stopSelf()
        }

        val safeBounds = currentSafeWindowBounds()
        val marginPx = dpToPx(12)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = safeBounds.left + marginPx
            y = safeBounds.top + dpToPx(56)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var dragging = false

        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    dragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val clamped = OverlayBoundsClamper.clamp(
                            x = initialX + dx,
                            y = initialY + dy,
                            viewWidth = v.width,
                            viewHeight = v.height,
                            safeBounds = currentSafeWindowBounds(),
                            marginPx = dpToPx(8)
                        )
                        params.x = clamped.x
                        params.y = clamped.y
                        windowManager.updateViewLayout(v, params)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        toggleGuardFromOverlay()
                    }
                    true
                }

                else -> false
            }
        }

        overlayView = view
        layoutParams = params
        windowManager.addView(view, params)
        renderOverlay(GuardStateBus.state.value)
    }

    private fun clampOverlayIntoSafeBounds() {
        val view = overlayView ?: return
        val params = layoutParams ?: return
        val clamped = OverlayBoundsClamper.clamp(
            x = params.x,
            y = params.y,
            viewWidth = view.width,
            viewHeight = view.height,
            safeBounds = currentSafeWindowBounds(),
            marginPx = dpToPx(8)
        )
        if (clamped.x != params.x || clamped.y != params.y) {
            params.x = clamped.x
            params.y = clamped.y
            try {
                windowManager.updateViewLayout(view, params)
            } catch (_: Exception) {
                // View may be detaching
            }
        }
    }

    /**
     * Uses WindowManager.currentWindowMetrics (API 30+ / Android 17 recommended) so overlay
     * coordinates stay accurate across multi-resolution displays, foldables, and cutouts.
     */
    private fun currentSafeWindowBounds(): SafeWindowBounds {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val bounds = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            SafeWindowBounds(
                left = bounds.left + insets.left,
                top = bounds.top + insets.top,
                right = bounds.right - insets.right,
                bottom = bounds.bottom - insets.bottom
            )
        } else {
            val dm = resources.displayMetrics
            SafeWindowBounds(
                left = 0,
                top = dpToPx(24),
                right = dm.widthPixels,
                bottom = dm.heightPixels
            )
        }
    }

    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density).toInt()

    private fun detachOverlay() {
        overlayView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
                // View already removed
            }
        }
        overlayView = null
        layoutParams = null
    }

    private fun observeState() {
        if (stateObserverJob?.isActive == true) return
        stateObserverJob = serviceScope.launch {
            GuardStateBus.state.collectLatest { uiState ->
                renderOverlay(uiState)
                updateNotification()
            }
        }
    }

    private fun renderOverlay(uiState: GuardUiState) {
        val dotColorRes = when {
            !uiState.isGuardEnabled -> R.color.accent_muted
            uiState.isSelfMutedPaused -> R.color.accent_amber
            else -> R.color.accent_emerald
        }

        (statusDot?.background?.mutate() as? GradientDrawable)?.let { dotDrawable ->
            dotDrawable.setColor(ContextCompat.getColor(this, dotColorRes))
            statusDot?.background = dotDrawable
        }

        titleText?.text = when {
            !uiState.isGuardEnabled -> "GUARD OFF"
            uiState.isSelfMutedPaused -> "SELF-MUTED"
            uiState.isInWhatsAppCall -> "GUARD LIVE"
            else -> "GUARD ON"
        }

        subText?.text = when {
            uiState.isSelfMutedPaused -> "Tap to resume"
            uiState.autoUnmuteCount == 1 -> "1 auto-unmute"
            else -> "${uiState.autoUnmuteCount} auto-unmutes"
        }
    }

    private fun toggleGuardFromOverlay() {
        val current = GuardStateBus.state.value
        if (current.isGuardEnabled && current.isSelfMutedPaused) {
            GuardStateBus.pendingResumeFromSelfMute = true
            GuardStateBus.setSelfMutedPaused(false)
            GuardTileService.requestRefresh(this)
            return
        }

        val newEnabled = !prefs.isGuardEnabled
        prefs.isGuardEnabled = newEnabled
        GuardStateBus.setGuardEnabled(newEnabled)
        GuardTileService.requestRefresh(this)
        GuardStateBus.log(if (newEnabled) "Guard resumed from overlay" else "Guard paused from overlay")
    }

    companion object {
        const val ACTION_START = "com.unmuteguard.app.overlay.START"
        const val ACTION_STOP = "com.unmuteguard.app.overlay.STOP"
        const val ACTION_TOGGLE_GUARD = "com.unmuteguard.app.overlay.TOGGLE_GUARD"

        private const val CHANNEL_ID = "unmuteguard_overlay_channel"
        private const val NOTIFICATION_ID = 4102
    }
}
