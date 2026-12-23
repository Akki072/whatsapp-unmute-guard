# UnmuteGuard — WhatsApp Group Call Anti-Mute Overlay (Android 17)

An Android companion app and floating overlay that automatically unmutes your microphone when another participant mutes you in a WhatsApp or WhatsApp Business group call — without root or modifying the WhatsApp APK.

> Built and refined with **Gemini & Claude**.

## How It Works

Because WhatsApp is closed-source and does not expose a plugin API, **UnmuteGuard** uses official Android system APIs:

1. **Accessibility Service (`WhatsAppUnmuteAccessibilityService`)**
   - Monitors active WhatsApp (`com.whatsapp`) and WhatsApp Business (`com.whatsapp.w4b`) voice and video calls (`call_screen_root`, `call_controls_card`, `call_grid`).
   - Detects when you are muted using multi-signal matching verified on live WhatsApp group calls:
     - Your own `"You"` participant tile showing `com.whatsapp:id/mute_icon` (`Muted`), ignoring other muted participants.
     - WhatsApp's `com.whatsapp:id/mute_button` (`"Microphone"` with `stateDescription = "Off"`, plus traditional `"Mute"` / `"Unmute"` toggle states).
     - Remote-mute banners and live-region alerts (`"muted you"`, `"You were muted"`, `"muted everyone"`).
   - **Auto-Wake Hidden Controls**: When WhatsApp's bottom `call_controls_card` auto-hides during a video call, UnmuteGuard detects your `"You"` tile's `mute_icon`, gently taps the screen to reveal `mute_button`, and unmutes you automatically.
   - **Smart Mode (Default)** vs. **Strict Mode**: Smart Mode respects when *you* manually tap Microphone/Mute while countering remote mutes; Strict Mode keeps your mic live whenever Guard is ON, with reaction delay, cooldown, and a circuit breaker.

2. **Floating Overlay Pill (`FloatingGuardOverlayService`)**
   - Draggable pill floating over WhatsApp calls (`GUARD LIVE`, `SELF-MUTED`, `GUARD OFF` + auto-unmute count).
   - Uses `WindowManager.currentWindowMetrics` + display cutout insets and `onConfigurationChanged` re-clamping for phones, tablets, foldables, and split-screen.

3. **Background Call Notification Listener (`CallNotificationUnmuteService` — Optional)**
   - Automatically triggers `"Unmute"` actions exposed on ongoing WhatsApp call notifications when minimized.

4. **Quick Settings Tile (`GuardTileService`)**
   - Toggle UnmuteGuard ON/OFF directly from Android's Quick Settings shade during a call.

## Android 17 (API 37.0) Optimizations

- Targets **Android 17 (`compileSdk = 37.0`, `targetSdk = 37`, Build-Tools `37.0.0`, AGP `9.1.1`, Gradle `9.3.1`)** with `minSdk = 26`.
- **Mandatory Edge-to-Edge & Predictive Back**: Uses `enableEdgeToEdge()`, `WindowInsetsCompat` (`systemBars | displayCutout | ime`), removes deprecated system bar theme items, and sets `android:enableOnBackInvokedCallback="true"`.
- **Android 16/17 Accessibility & Memory Limiter Resilience**: Uses tri-state `AccessibilityNodeInfo.checked` (`CHECKED_STATE_TRUE`), depth-capped single-pass scanning, `onTrimMemory()` log trimming, debug `StrictMode.detectNonSdkApiUsage()`, and `ApplicationExitInfo` diagnostics.
- **100% Offline Privacy**: Requests zero `INTERNET` permission.

## Building & Installing

### Download Prebuilt APK
Grab the latest APK from [GitHub Releases](https://github.com/Akki072/whatsapp-unmute-guard/releases).

### Build From Source
```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
```

## First-Time Setup on Android

1. Open **UnmuteGuard**.
2. Tap **Enable** next to **1. Accessibility Service (Required)** → **UnmuteGuard for WhatsApp** → Turn ON.
   - *Sideloaded APK note (Android 13+)*: If Android shows *"Restricted setting"*, open **Settings → Apps → UnmuteGuard → ⋮ → Allow restricted settings**, then enable Accessibility.
3. Tap **Enable** next to **2. Floating Overlay** to allow *"Display over other apps"*.
4. *(Optional)* Enable **3. Notification Access** and add the **UnmuteGuard** Quick Settings tile.
