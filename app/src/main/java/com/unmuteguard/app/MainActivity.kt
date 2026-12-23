package com.unmuteguard.app

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.StrictMode
import android.view.View
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.unmuteguard.app.data.GuardMode
import com.unmuteguard.app.data.GuardPreferences
import com.unmuteguard.app.data.GuardStateBus
import com.unmuteguard.app.data.GuardUiState
import com.unmuteguard.app.databinding.ActivityMainBinding
import com.unmuteguard.app.overlay.FloatingGuardOverlayService
import com.unmuteguard.app.service.GuardTileService
import com.unmuteguard.app.util.PermissionHelper
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: GuardPreferences
    private var isUpdatingSwitchProgrammatically = false

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            refreshPermissionButtons()
            if (granted) {
                GuardStateBus.log("Notification permission granted")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Android 16/17 enforces edge-to-edge with no opt-out; configure transparent dark system bars.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        configureDebugStrictMode()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets()

        prefs = GuardPreferences(this)
        GuardStateBus.setGuardEnabled(prefs.isGuardEnabled)

        reportAndroid17MemoryLimiterExitIfAny()
        bindInitialSettings()
        setupListeners()
        observeGuardState()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionButtons()
    }

    /**
     * Applies system bar, display cutout, and IME insets to the scroll container so content
     * flows behind translucent bars while staying unobstructed on phones, tablets, and foldables.
     */
    private fun applyEdgeToEdgeInsets() {
        val baseLeft = binding.rootScrollView.paddingLeft
        val baseTop = binding.rootScrollView.paddingTop
        val baseRight = binding.rootScrollView.paddingRight
        val baseBottom = binding.rootScrollView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScrollView) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.updatePadding(
                left = baseLeft + insets.left,
                top = baseTop + insets.top,
                right = baseRight + insets.right,
                bottom = baseBottom + insets.bottom
            )
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.rootScrollView)
    }

    /**
     * Android 17 migration best practice: catch any non-SDK API usage or leaked resources in debug builds.
     */
    private fun configureDebugStrictMode() {
        if (!BuildConfig.DEBUG) return
        val builder = StrictMode.VmPolicy.Builder()
            .detectLeakedClosableObjects()
            .penaltyLog()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.detectNonSdkApiUsage()
        }
        StrictMode.setVmPolicy(builder.build())
    }

    /**
     * Inspects historical exit reasons for Android 17's App Memory Limiter ("MemoryLimiter:AnonSwap")
     * so users/developers can see if a prior background session was trimmed by the OS.
     */
    private fun reportAndroid17MemoryLimiterExitIfAny() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (GuardStateBus.state.value.logs.isNotEmpty()) return
        try {
            val am = getSystemService(ActivityManager::class.java) ?: return
            val recent = am.getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull() ?: return
            val desc = recent.description.orEmpty()
            val hitMemoryLimiter =
                recent.reason == ApplicationExitInfo.REASON_LOW_MEMORY ||
                    recent.reason == 17 /* ApplicationExitInfo.REASON_MEMORY_LIMITER on Android 17 QPR2+ */ ||
                    desc.contains("MemoryLimiter:AnonSwap", ignoreCase = true)
            if (hitMemoryLimiter) {
                GuardStateBus.log("Notice: prior session ended by system memory limiter ($desc)")
            }
        } catch (_: Exception) {
            // Diagnostics are best-effort
        }
    }

    private fun bindInitialSettings() {
        isUpdatingSwitchProgrammatically = true
        binding.switchMasterGuard.isChecked = prefs.isGuardEnabled
        isUpdatingSwitchProgrammatically = false

        when (prefs.guardMode) {
            GuardMode.SMART_REMOTE_ONLY -> binding.radioSmartMode.isChecked = true
            GuardMode.STRICT_ALWAYS_UNMUTE -> binding.radioStrictMode.isChecked = true
        }

        binding.cbWhatsApp.isChecked = prefs.monitorWhatsApp
        binding.cbWhatsAppBusiness.isChecked = prefs.monitorWhatsAppBusiness
        binding.cbAutoOverlay.isChecked = prefs.autoShowOverlayOnCall

        binding.sliderDelayMs.value = prefs.unmuteDelayMs.toFloat().coerceIn(150f, 1500f)
        binding.tvDelayLabel.text = "Reaction delay: ${prefs.unmuteDelayMs} ms"

        binding.etCustomResourceId.setText(prefs.customMuteResourceId)
        binding.etCustomKeywords.setText(prefs.customUnmuteKeywords)

        binding.rowPostNotifications.visibility =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) View.VISIBLE else View.GONE
    }

    private fun setupListeners() {
        binding.switchMasterGuard.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingSwitchProgrammatically) return@setOnCheckedChangeListener
            prefs.isGuardEnabled = isChecked
            GuardStateBus.setGuardEnabled(isChecked)
            GuardTileService.requestRefresh(this)
            GuardStateBus.log(if (isChecked) "Master guard enabled" else "Master guard paused")
        }

        binding.btnToggleOverlay.setOnClickListener {
            if (GuardStateBus.state.value.isOverlayRunning) {
                stopOverlayService()
            } else {
                startOverlayService()
            }
        }

        binding.btnPermAccessibility.setOnClickListener {
            startActivity(PermissionHelper.accessibilitySettingsIntent())
        }

        binding.btnPermOverlay.setOnClickListener {
            startActivity(PermissionHelper.overlaySettingsIntent(this))
        }

        binding.btnPermNotificationListener.setOnClickListener {
            startActivity(PermissionHelper.notificationListenerSettingsIntent())
        }

        binding.btnPermPostNotifications.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.radioGroupMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = if (checkedId == R.id.radioStrictMode) {
                GuardMode.STRICT_ALWAYS_UNMUTE
            } else {
                GuardMode.SMART_REMOTE_ONLY
            }
            prefs.guardMode = mode
            GuardStateBus.log("Mode changed to ${mode.name}")
        }

        binding.cbWhatsApp.setOnCheckedChangeListener { _, isChecked ->
            prefs.monitorWhatsApp = isChecked
        }

        binding.cbWhatsAppBusiness.setOnCheckedChangeListener { _, isChecked ->
            prefs.monitorWhatsAppBusiness = isChecked
        }

        binding.cbAutoOverlay.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoShowOverlayOnCall = isChecked
        }

        binding.sliderDelayMs.addOnChangeListener { _, value, _ ->
            val delayMs = value.toLong()
            prefs.unmuteDelayMs = delayMs
            binding.tvDelayLabel.text = "Reaction delay: $delayMs ms"
        }

        binding.btnSaveOverrides.setOnClickListener {
            prefs.customMuteResourceId = binding.etCustomResourceId.text?.toString().orEmpty()
            prefs.customUnmuteKeywords = binding.etCustomKeywords.text?.toString().orEmpty()
            GuardStateBus.log("Saved custom UI overrides")
            Toast.makeText(this, "Overrides saved", Toast.LENGTH_SHORT).show()
        }

        binding.btnInspectCallUi.setOnClickListener {
            if (!PermissionHelper.isAccessibilityServiceEnabled(this)) {
                Toast.makeText(this, "Enable Accessibility Service first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            GuardStateBus.pendingUiInspectDump = true
            GuardStateBus.log("UI Inspect armed — switch to your WhatsApp call to capture controls")
            Toast.makeText(
                this,
                "Switch to your WhatsApp call — controls will appear in the log",
                Toast.LENGTH_LONG
            ).show()
        }

        binding.btnClearLogs.setOnClickListener {
            GuardStateBus.clearLogs()
        }
    }

    private fun observeGuardState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                GuardStateBus.state.collectLatest { uiState ->
                    renderUiState(uiState)
                }
            }
        }
    }

    private fun renderUiState(uiState: GuardUiState) {
        if (binding.switchMasterGuard.isChecked != uiState.isGuardEnabled) {
            isUpdatingSwitchProgrammatically = true
            binding.switchMasterGuard.isChecked = uiState.isGuardEnabled
            isUpdatingSwitchProgrammatically = false
        }

        val subtitleColorRes = when {
            !uiState.isGuardEnabled -> R.color.accent_muted
            uiState.isSelfMutedPaused -> R.color.accent_amber
            else -> R.color.accent_emerald
        }
        binding.tvGuardStatusSubtitle.text = uiState.statusLine
        binding.tvGuardStatusSubtitle.setTextColor(ContextCompat.getColor(this, subtitleColorRes))

        binding.tvAutoUnmuteCounter.text = "Auto-unmuted: ${uiState.autoUnmuteCount} times"
        binding.btnToggleOverlay.text =
            if (uiState.isOverlayRunning) "Hide Overlay" else "Show Overlay"

        if (uiState.logs.isEmpty()) {
            binding.tvEventLogs.text =
                "No events yet. Enable Accessibility Service and join a WhatsApp call."
        } else {
            binding.tvEventLogs.text = uiState.logs.joinToString("\n") { entry ->
                val marker = if (entry.isHighlight) "★" else "•"
                "[${entry.timestamp}] $marker ${entry.message}"
            }
        }
    }

    private fun refreshPermissionButtons() {
        stylePermissionButton(
            binding.btnPermAccessibility,
            PermissionHelper.isAccessibilityServiceEnabled(this),
            "Enabled",
            "Enable"
        )
        stylePermissionButton(
            binding.btnPermOverlay,
            PermissionHelper.isOverlayPermissionGranted(this),
            "Enabled",
            "Enable"
        )
        stylePermissionButton(
            binding.btnPermNotificationListener,
            PermissionHelper.isNotificationListenerEnabled(this),
            "Enabled",
            "Enable"
        )
        stylePermissionButton(
            binding.btnPermPostNotifications,
            PermissionHelper.isPostNotificationsGranted(this),
            "Allowed",
            "Allow"
        )
    }

    private fun stylePermissionButton(
        button: MaterialButton,
        granted: Boolean,
        grantedText: String,
        missingText: String
    ) {
        button.text = if (granted) grantedText else missingText
        val color = ContextCompat.getColor(
            this,
            if (granted) R.color.accent_emerald else R.color.text_primary
        )
        button.setTextColor(color)
    }

    private fun startOverlayService() {
        if (!PermissionHelper.isOverlayPermissionGranted(this)) {
            Toast.makeText(
                this,
                "Grant 'Display over other apps' permission first",
                Toast.LENGTH_SHORT
            ).show()
            startActivity(PermissionHelper.overlaySettingsIntent(this))
            return
        }

        val intent = Intent(this, FloatingGuardOverlayService::class.java).apply {
            action = FloatingGuardOverlayService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopOverlayService() {
        val intent = Intent(this, FloatingGuardOverlayService::class.java).apply {
            action = FloatingGuardOverlayService.ACTION_STOP
        }
        startService(intent)
    }
}
