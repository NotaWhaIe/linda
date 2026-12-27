package com.skycatslab.angelika

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.app.NotificationManager
import android.widget.Button
import android.graphics.Typeface
import android.os.SystemClock
import android.content.Intent
import android.graphics.Rect
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.MotionEvent
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.util.TypedValue
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Navigates the official ChatGPT UI and observes its voice session. */
class ChatGptUiMonitor : AccessibilityService() {
    private val browsecRecovery by lazy {
        BrowsecRecovery(this) {
            !ExitControl.isStopped(this) && !voiceObserved &&
                !ChatGptBridge.voiceLaunchRequested(this)
        }
    }
    private var voiceEndCapture: ChatGptVoiceEndCapture? = null
    private var spokenEndPending = false
    private var lastSnapshot = ""
    private var lastCapture = 0L
    @Volatile private var chatGptForeground = false
    @Volatile private var voiceObserved = false
    private var lastEndClick = 0L
    private var explicitEndClicked = false
    private var autoEndPending = false
    private var probeScheduled = false
    private var coverView: View? = null
    private val coverTimeout = Runnable { returnFromProbe() }

    // Keep the microphone reserved on an inconclusive probe. Only change the screen.
    private fun returnFromProbe() {
        if (coverView == null || waitingForClockResume) return
        val pkg = rootInActiveWindow?.packageName?.toString()
        if (otherApp(pkg)) return removeProbeCover("probe_background")
        mainHandler.removeCallbacks(coverTimeout)
        mainHandler.postDelayed(coverTimeout, 1000)
        if (ChatGptBridge.probeRequested(this) || ChatGptBridge.endRequested(this)) return
        if (MainActivity.canShowUsbPreview()) return removeProbeCover("clock_focused")
        if (pkg == TARGET && screenAvailable()) retryClockReturn()
    }

    private fun otherApp(pkg: String?) = !pkg.isNullOrBlank() && pkg != TARGET && pkg != packageName &&
        pkg != "com.android.systemui" && pkg != "android" && !pkg.contains("inputmethod") &&
        !pkg.contains("keyboard") && pkg != "com.samsung.android.honeyboard" &&
        !pkg.contains("permissioncontroller") && !pkg.contains("packageinstaller")

    private fun showProbeCover(reason: String = "probe") {
        // A native ChatGPT handoff must never resurrect the old Please wait screen.
        if (ExitControl.isStopped(this) || coverView != null) return
        try {
            val view = FrameLayout(this).apply {
                setBackgroundColor(Color.rgb(6, 12, 20))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(TextView(this@ChatGptUiMonitor).apply {
                    text = "Проверяю разговор…"
                    setTextColor(Color.WHITE)
                    textSize = 22f
                    gravity = Gravity.CENTER
                    includeFontPadding = true
                }, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                ))
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START }
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(view, params)
            coverView = view
            mainHandler.removeCallbacks(coverTimeout)
            mainHandler.postDelayed(coverTimeout, 20_000L)
            MonitorLog.add(this, "VOICE_PROBE_COVER_SHOW opaque=true reason=$reason")
        } catch (e: Exception) {
            MonitorLog.add(this, "VOICE_PROBE_COVER_FAILED reason=${e.javaClass.simpleName}")
        }
    }

    private fun removeProbeCover(reason: String) {
        mainHandler.removeCallbacks(coverTimeout)
        val view = coverView ?: return
        coverView = null
        runCatching {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeViewImmediate(view)
        }
        MonitorLog.add(this, "VOICE_PROBE_COVER_HIDE reason=$reason")
    }
    // The header and OUT meter remain visible throughout startup.
    // Only the five right-side tiles change to the waiting tile until Voice is confirmed.
    private var voiceEndOverlay: View? = null
    // The two alternative children share ONLY the content region to the right of OUT.
    private var waitingTile: View? = null
    private var activeTilePanel: View? = null
    private var voiceEndButton: android.widget.Button? = null
    private var endButtonPending = false
    private var manualInactiveVerificationPending = false
    private var waitingForClockResume = false
    private var endTapAt = 0L
    private var overlayTouchDownAt = 0L
    private var overlayDrawLogged = false

    // The very same Visualizer(0) / dBFS / smoothing calculations as the
    // working clock meter. Only the *renderer* is a regular Android View,
    // because this panel belongs to AccessibilityService, not MainActivity.
    private var overlayOutputLevel: PlaybackOutputLevel? = null
    private var overlayOutputMeter: OverlayOutputMeter? = null

    // Autonomous no-ADB experiment: scan bounded sessions neighboring the
    // publicly visible active VOICE_COMMUNICATION recording session.
    private var autonomousOutputFinder: AutonomousVoiceOutputFinder? = null
    private val globalOutputCheck = Runnable {
        val source = overlayOutputLevel ?: return@Runnable
        if (!voiceObserved || voiceEndOverlay == null ||
            !ChatGptBridge.backgroundSessionActive(this)) return@Runnable
        if (source.isGlobalOutputVerified()) {
            MonitorLog.add(this, "OUTPUT_ZERO_PRIORITY result=usable scanner=skipped")
        } else {
            MonitorLog.add(this, "OUTPUT_ZERO_PRIORITY result=no_signal scanner=starting")
            startAutonomousOutputFinder()
        }
    }

    private fun startGlobalOutputCheck() {
        mainHandler.removeCallbacks(globalOutputCheck)
        // Give Visualizer(0) time to see actual playback, not merely a valid
        // (but permanently silent) effect. Do not start the 60s timer here.
        mainHandler.postDelayed(globalOutputCheck, 2500L)
        MonitorLog.add(this, "OUTPUT_ZERO_PRIORITY checking_session=0 waitMs=2500")
    }

    private fun startAutonomousOutputFinder() {
        if (autonomousOutputFinder != null || overlayOutputLevel == null) return
        if (overlayOutputLevel?.isGlobalOutputVerified() == true) {
            MonitorLog.add(this, "OUTPUT_SCAN_SKIPPED reason=global_session0_has_signal")
            return
        }
        // On-device lookup is part of the runtime flow; it does not require
        // Android Studio, adb, a Debug build, or fixed session IDs.
        val finder = AutonomousVoiceOutputFinder(applicationContext) { sessionId ->
            if (voiceObserved && voiceEndOverlay != null &&
                overlayOutputLevel?.isGlobalOutputVerified() != true &&
                ChatGptBridge.backgroundSessionActive(this@ChatGptUiMonitor)) {
                MonitorLog.add(this@ChatGptUiMonitor,
                    "OUTPUT_SCAN_ATTACH session=$sessionId target=overlay_out")
                overlayOutputLevel?.setDiagnosticAudioSession(sessionId)
            } else {
                MonitorLog.add(this@ChatGptUiMonitor,
                    "OUTPUT_SCAN_ATTACH_IGNORED session=$sessionId reason=voice_inactive")
            }
        }
        autonomousOutputFinder = finder
        finder.start()
    }

    private fun stopAutonomousOutputFinder() {
        autonomousOutputFinder?.stop()
        autonomousOutputFinder = null
    }

    // Keep the legacy debug broadcast action for observability only.
    // It must NEVER override the autonomous source selection, even before
    // the scanner has started its first sweep.
    private val diagAction = "com.skycatslab.lindaai.DIAG_AUDIO_SESSION"
    private var diagReceiverRegistered = false
    private var playbackCallbackRegistered = false
    private var lastRoutingLog: String? = null
    private val diagSessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != diagAction) return
            MonitorLog.add(this@ChatGptUiMonitor,
                "OUTPUT_AUTO_ADB_IGNORED reason=autonomous_only")
        }
    }
    private val playbackDiagnosticCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            if (voiceObserved) logPlaybackRouting("callback")
        }
    }

    private fun registerAudioSessionDiagnostics() {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            MonitorLog.add(this, "OUTPUT_AUTO_DISABLED reason=release_build")
            return
        }
        if (!diagReceiverRegistered) {
            try {
                val filter = IntentFilter(diagAction)
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(diagSessionReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    registerReceiver(diagSessionReceiver, filter)
                }
                diagReceiverRegistered = true
                MonitorLog.add(this, "OUTPUT_AUTO_RECEIVER_READY action=$diagAction")
            } catch (error: Exception) {
                MonitorLog.add(this,
                    "OUTPUT_AUTO_RECEIVER_FAILED type=${error.javaClass.simpleName}")
            }
        }
        if (!playbackCallbackRegistered) {
            try {
                (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                    .registerAudioPlaybackCallback(playbackDiagnosticCallback, mainHandler)
                playbackCallbackRegistered = true
            } catch (error: Exception) {
                MonitorLog.add(this,
                    "OUTPUT_AUTO_PLAYBACK_CALLBACK_FAILED type=${error.javaClass.simpleName}")
            }
        }
    }

    private fun logPlaybackRouting(reason: String) {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
        runCatching {
            val manager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val usages = manager.activePlaybackConfigurations.map {
                "usage=${it.audioAttributes.usage}:content=${it.audioAttributes.contentType}"
            }
            val communication = if (Build.VERSION.SDK_INT >= 31) {
                manager.communicationDevice?.type?.toString() ?: "none"
            } else "api_below_31"
            val outputDevices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .joinToString(",") { it.type.toString() }
            val summary = "mode=${manager.mode} commType=$communication " +
                "availableOutputTypes=$outputDevices playbackCount=${usages.size} " +
                "usages=${usages.joinToString("|")}"
            if (summary != lastRoutingLog) {
                lastRoutingLog = summary
                MonitorLog.add(this, "OUTPUT_AUTO_ROUTING reason=$reason $summary " +
                    "note=public_api_does_not_expose_foreign_session_id")
            }
        }.onFailure { error ->
            MonitorLog.add(this,
                "OUTPUT_AUTO_ROUTING_FAILED reason=$reason " +
                "type=${error.javaClass.simpleName}")
        }
    }

    private fun unregisterAudioSessionDiagnostics() {
        if (diagReceiverRegistered) {
            runCatching { unregisterReceiver(diagSessionReceiver) }
            diagReceiverRegistered = false
        }
        if (playbackCallbackRegistered) {
            runCatching {
                (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                    .unregisterAudioPlaybackCallback(playbackDiagnosticCallback)
            }
            playbackCallbackRegistered = false
        }
    }

    // Flat Metro-style tiles. The clock and timer are UI-only: Voice/session
    // control still belongs to the existing Accessibility state machine.
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + .5f).toInt()
    private fun flatTile(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = 0f
    }
    private val colorHeader = Color.rgb(21, 39, 55)
    private val colorClock = Color.rgb(15, 76, 109)
    private val colorSession = Color.rgb(45, 35, 76)
    private val colorMeter = Color.rgb(17, 42, 59)
    private val colorEnd = Color.rgb(215, 39, 57)
    private val colorNative = Color.rgb(27, 82, 110)
    private val colorStatusWaiting = Color.rgb(255, 205, 64) // Yellow: connecting / finishing
    private val colorStatusMicOff = Color.rgb(255, 90, 90)   // Red: microphone disabled
    private val colorStatusActive = Color.rgb(67, 231, 160) // Green: ChatGPT conversation active
    private var overlayClock: TextView? = null
    private var overlaySession: TextView? = null
    private var overlayStatus: TextView? = null
    private var photos: JarvisPhotos? = null
    private var endCaption: TextView? = null

    private fun endBackground(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        setStroke(dp(2), Color.argb(82, 255, 255, 255))
    }

    private fun updateEndTileCountdown() {
        val caption = endCaption ?: return
        val remaining = overlayOutputLevel?.remainingNoRedTimeoutMs()
        caption.text = when {
            nativeEnd -> "Открыть\nуведомления"
            endButtonPending -> "Завершаю…"
            remaining != null && remaining < 30_000L ->
                "Завершить\nАвто через " + ((remaining + 999L) / 1000L) + " с"
            else -> "Завершить"
        }
    }

    private var knownMicMuted: Boolean? = null
    private var voiceVolume: JarvisVolume? = null

    private fun volumePanelActive() =
        voiceObserved && confirmedInCurrentLaunch && activeVoiceSince > 0L && !nativeEnd &&
            !endButtonPending && !leavingVoice && !waitingForClockResume && !pcRecovery &&
            !panelEnd && !autoEndPending && transfer == null && voiceEndOverlay?.isShown == true &&
            (chatGptForeground || MainActivity.clockInForeground()) && managedCall() && screenAvailable()

    private fun updateVoiceVolume(direction: Int? = null, announce: Boolean = false,
                                  physical: Boolean = false): Boolean {
        val volume = voiceVolume
        if (volume == null || !volumePanelActive()) {
            pauseVolume()
            return false
        }
        // Linda handles its own window. Filter only when the managed ChatGPT window has focus.
        filterVolumeKeys(volumeWindowFocused && chatGptForeground && !MainActivity.clockInForeground() &&
            runCatching { volume.onSpeaker() }.getOrDefault(false))
        return volume.update(SystemClock.elapsedRealtime() - activeVoiceSince, direction, announce, physical)
    }

    // Only while the managed panel is active. In USB mode ChatGPT may have key focus.
    private var volumeObserver: BroadcastReceiver? = null
    private var filteringVolume = false
    private var volumeWindowId = -1
    private var volumeWindowFocused = false
    private val heldVolume = VolumeHold()
    private val repeatVolume = object : Runnable {
        override fun run() {
            val direction = heldVolume.repeatStep() ?: return
            if (filteringVolume && volumeWindowFocused && updateVoiceVolume(direction, physical = true)) {
                mainHandler.postDelayed(this, 100L)
            }
        }
    }

    // Read window metadata on focus changes, never request the ChatGPT view tree on a key press.
    private fun refreshVolumeFocus() {
        volumeWindowFocused = volumeWindowId >= 0 && chatGptForeground && !MainActivity.clockInForeground() &&
            runCatching { windows.any { it.id == volumeWindowId && it.isFocused } }.getOrDefault(false)
        if (!volumeWindowFocused) filterVolumeKeys(false)
    }

    private val outputChange = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesAdded(devices: Array<out android.media.AudioDeviceInfo>) {
            if (devices.any { it.isSink && LinkedVolume.externalType(it.type) }) {
                voiceVolume?.externalOutput()
                filterVolumeKeys(false)
            }
        }

        override fun onAudioDevicesRemoved(devices: Array<out android.media.AudioDeviceInfo>) {
            if (devices.any { it.isSink }) updateVoiceVolume()
        }
    }

    private fun pauseVolume() {
        filterVolumeKeys(false)
        voiceVolume?.stopBoost()
    }

    private fun filterVolumeKeys(enable: Boolean) {
        if (!enable) {
            heldVolume.cancel()
            mainHandler.removeCallbacks(repeatVolume)
        }
        if (filteringVolume == enable) return
        val flag = android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        runCatching {
            val info = checkNotNull(serviceInfo)
            info.flags = if (enable) info.flags or flag else info.flags and flag.inv()
            serviceInfo = info
            check((checkNotNull(serviceInfo).flags and flag != 0) == enable)
            filteringVolume = enable
            MonitorLog.add(this, "VOICE_KEYS_FILTER enabled=$enable")
        }.onFailure {
            MonitorLog.add(this, "VOICE_KEYS_FAILED enable=$enable ${it.javaClass.simpleName}")
        }
    }

    override fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        val direction = when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_VOLUME_UP -> AudioManager.ADJUST_RAISE
            android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> AudioManager.ADJUST_LOWER
            else -> return false
        }
        if (event.action == android.view.KeyEvent.ACTION_UP) {
            if (!heldVolume.release(direction)) return false
            mainHandler.removeCallbacks(repeatVolume)
            return true
        }
        if (!filteringVolume || !volumeWindowFocused || event.action != android.view.KeyEvent.ACTION_DOWN ||
            SystemClock.uptimeMillis() - event.eventTime > 350L) return false
        if (event.repeatCount > 0) return heldVolume.direction == direction
        if (!updateVoiceVolume(direction, physical = true)) return false
        mainHandler.removeCallbacks(repeatVolume)
        heldVolume.start(direction, voiceVolume?.repeatLimit ?: 0)
        mainHandler.postDelayed(repeatVolume, android.view.ViewConfiguration.getKeyRepeatTimeout().toLong())
        return true
    }
    private val overlayClockUpdater = object : Runnable {
        override fun run() {
            val clock = overlayClock ?: return
            val now = System.currentTimeMillis()
            clock.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(now))
            // Voice overlay remains stationary. OLED drift is only for the idle clock.
            clock.translationX = 0f
            clock.translationY = 0f
            mainHandler.postDelayed(this, 60_000L - now % 60_000L)
        }
    }
    private val overlaySessionUpdater = object : Runnable {
        override fun run() {
            val textView = overlaySession ?: return
            val durationSec = if (voiceObserved && activeVoiceSince > 0L)
                ((SystemClock.elapsedRealtime() - activeVoiceSince) / 1000L).coerceAtLeast(0L)
                else 0L
            val hours = durationSec / 3600L
            val minutes = (durationSec / 60L) % 60L
            val seconds = durationSec % 60L
            textView.text = String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
            updateEndTileCountdown()
            refreshVolumeFocus()
            updateVoiceVolume()
            maintainVoiceScreen()
            mainHandler.postDelayed(this, 1000L)
        }
    }
    private fun startOverlayClock() {
        mainHandler.removeCallbacks(overlayClockUpdater)
        mainHandler.removeCallbacks(overlaySessionUpdater)
        overlayClockUpdater.run()
        overlaySessionUpdater.run()
    }
    private fun stopOverlayClock() {
        mainHandler.removeCallbacks(overlayClockUpdater)
        mainHandler.removeCallbacks(overlaySessionUpdater)
        overlayClock = null
        overlaySession = null
        overlayStatus = null
    }

    private fun revealVoiceTiles() {
        // The existing Accessibility detector, not a timer or arbitrary text,
        // is authoritative for the transition to the configured assistant dialogue status.
        if (!voiceObserved || !confirmedInCurrentLaunch || voiceEndOverlay == null) return
        val waiting = waitingTile ?: return
        val tiles = activeTilePanel ?: return
        if (waiting.visibility != View.GONE) {
            waiting.visibility = View.GONE
            tiles.visibility = View.VISIBLE
            MonitorLog.add(this, "VOICE_OVERLAY_WAIT_FINISHED active_ui_confirmed=true")
        }
    }

    private fun refreshVoicePanel() {
        photos?.refresh()
        overlayStatus?.apply {
            isEnabled = voiceObserved && !endButtonPending && !nativeEnd
            text = when {
                nativeEnd -> "Завершите вызов в уведомлении"
                !voiceObserved -> "● Идёт подключение"
                endButtonPending -> "● Завершение"
                reviewingPhoto -> "Снимок не отправлен"
                knownMicMuted == true -> "● Микрофон выключен"
                else -> "● ${AssistantClockSettingsStore.load(this@ChatGptUiMonitor).displayName} ведёт диалог"
            }
            setTextColor(when {
                !voiceObserved || endButtonPending || reviewingPhoto || nativeEnd -> colorStatusWaiting
                knownMicMuted == true -> colorStatusMicOff
                else -> colorStatusActive
            })
        }
    }

    /** For our own overlay buttons; preserves the immediate UP->performClick fix. */
    private fun directTouchClick(): View.OnTouchListener {
        var pressed = false
        return View.OnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { pressed = view.isEnabled; view.isPressed = pressed; true }
                MotionEvent.ACTION_MOVE -> {
                    view.isPressed = pressed && event.x >= 0f && event.x < view.width &&
                        event.y >= 0f && event.y < view.height
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val click = pressed && view.isPressed && view.isEnabled
                    view.isPressed = false; pressed = false
                    if (click) view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> { pressed = false; view.isPressed = false; true }
                else -> true
            }
        }
    }

    /**
     * Explicit handoff to the normal ChatGPT app (e.g. to edit its settings).
     * This is NOT an End Voice request and must never navigate to our clock.
     * Cassandra stops its own background work; ChatGPT remains untouched.
     * A later manual app launch enables Cassandra again via MainActivity.onCreate().
     */
    private fun openNativeChatGpt() {
        if (!voiceObserved || endButtonPending || ExitControl.isStopped(this)) return
        MonitorLog.add(this, "VOICE_NATIVE_HANDOFF_START keep_chatgpt_foreground=true")

        // Set the exit gate FIRST. Delayed Accessibility callbacks (including
        // automatic voice-end detection) must not reopen MainActivity.
        ExitControl.setStopped(this, true)
        waitingForClockResume = false
        leavingVoice = false
        autoEndPending = false
        explicitEndClicked = false
        probeScheduled = false
        ChatGptBridge.clearProbe(this)
        ChatGptBridge.clearEndRequest(this)
        ChatGptBridge.clearVoiceRequest(this)
        // Clear OUR bookkeeping, not the actual ChatGPT Voice session.
        ChatGptBridge.setBackgroundSession(this, false)
        removeProbeCover("native_chatgpt_handoff")
        removeVoiceEndOverlay("native_chatgpt_handoff")
        voiceObserved = false
        confirmedInCurrentLaunch = false
        activeVoiceSince = 0L
        knownMicMuted = null

        // The Vosk service is already paused while ChatGPT owns the mic.
        // Stop it completely; do not restart recognition while the user is
        // editing ChatGPT settings or continuing to talk directly to ChatGPT.
        if (CassandraState.serviceActive.value) {
            try {
                startService(Intent(this, CassandraListeningService::class.java).setAction(
                    CassandraListeningService.ACTION_STOP_ALL))
                MonitorLog.add(this, "VOICE_NATIVE_HANDOFF_VOSK_STOP_REQUESTED")
            } catch (e: Exception) {
                MonitorLog.add(this, "VOICE_NATIVE_HANDOFF_VOSK_STOP_ERROR ${e.javaClass.simpleName}")
                // Safety fallback when the command cannot be delivered.
                stopService(Intent(this, CassandraListeningService::class.java))
            }
        }

        // Finish ONLY our MainActivity. Finishing an entire Android task could
        // close ChatGPT as well on devices where both Activities share a task.
        // MainActivity.finish() cannot affect the separate ChatGPT Activity.
        MainActivity.finishClockForNativeChatGpt()
        MonitorLog.add(this, "VOICE_NATIVE_HANDOFF_COMPLETE auto_return=false")
    }

    // Clean up notifications left by an older version of the native-view feature.
    private fun hideRestoreNotification() {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(22111)
    }

    /** Reuse the existing 60s speech-inactivity check without bringing ChatGPT forward. */
    private fun requestOverlayNoRedTimeout() = requestOverlayProbe("NO_RED_TIMEOUT")

    private fun requestOverlayProbe(reason: String) {
        if (!managedCall() || !voiceObserved || endButtonPending || nativeEnd || pcRecovery ||
            photos?.sending == true || controlPending ||
            !confirmedInCurrentLaunch || ChatGptBridge.endRequested(this) ||
            waitingForClockResume) {
            MonitorLog.add(this, "VOICE_TIMEOUT_OVERLAY_SKIPPED state_not_active")
            return
        }
        if (!ChatGptBridge.requestProbe(this, reason)) {
            MonitorLog.add(this, "VOICE_TIMEOUT_OVERLAY_SKIPPED probe_pending_or_unverified")
            return
        }
        MonitorLog.add(this, "VOICE_OVERLAY_PROBE_REQUESTED reason=$reason")
        if (!openVoiceControls()) {
            ChatGptBridge.clearProbe(this)
            return
        }
        mainHandler.postDelayed({
            if (managedCall() && ChatGptBridge.probeRequested(this)) detectVoiceState()
        }, 650L)
    }

    private val overlayMeterUpdater = object : Runnable {
        override fun run() {
            val source = overlayOutputLevel ?: return
            val panel = overlayOutputMeter ?: return
            panel.update(source.displayLevel.floatValue, source.state.value)
            mainHandler.postDelayed(this, 50L)
        }
    }

    private fun startOverlayOutputMeter() {
        if (voiceEndOverlay == null || overlayOutputMeter == null) return
        // Reuse the same audio sampling instance if the user temporarily hid
        // the panel to see the native ChatGPT UI. Its 60s clock must continue.
        val existing = overlayOutputLevel
        if (existing != null) {
            mainHandler.removeCallbacks(overlayMeterUpdater)
            mainHandler.post(overlayMeterUpdater)
            MonitorLog.add(this, "OVERLAY_OUTPUT_METER_REBOUND state=${existing.state.value}")
            if (existing.isGlobalOutputVerified()) {
                mainHandler.removeCallbacks(globalOutputCheck)
            } else if (autonomousOutputFinder == null) {
                startGlobalOutputCheck()
            }
            return
        }
        // Measurement and levels remain from the original PlaybackOutputLevel.
        val source = PlaybackOutputLevel(
            applicationContext,
            allowUiProbes = false,
            onNoRedTimeout = { requestOverlayNoRedTimeout() },
            onGlobalOutputVerified = {
                mainHandler.removeCallbacks(globalOutputCheck)
                stopAutonomousOutputFinder()
                MonitorLog.add(this, "OUTPUT_ZERO_PRIORITY result=verified source=0")
            }
        )
        overlayOutputLevel = source
        source.start()
        mainHandler.removeCallbacks(overlayMeterUpdater)
        mainHandler.post(overlayMeterUpdater)
        MonitorLog.add(this, "OVERLAY_OUTPUT_METER_STARTED source=PlaybackOutputLevel state=${source.state.value}")
        startGlobalOutputCheck()
    }

    private fun stopOverlayOutputMeter() {
        mainHandler.removeCallbacks(globalOutputCheck)
        stopAutonomousOutputFinder()
        mainHandler.removeCallbacks(overlayMeterUpdater)
        val source = overlayOutputLevel
        overlayOutputLevel = null
        source?.stop()
        overlayOutputMeter?.update(0f, PlaybackOutputLevel.State.IDLE)
    }

    // The same 12-segment palette and dp/sp sizes as
    // MainActivity.PlaybackOutputMeter. No duplicate audio analysis.
    private class OverlayOutputMeter(context: Context) : LinearLayout(context) {
        private val density = resources.displayMetrics.density
        private fun dp(value: Int) = (value * density + 0.5f).toInt()
        private val segmentBackgrounds = Array(12) {
            GradientDrawable().apply {
                setColor(Color.rgb(38, 53, 66)) // inactive #263542
                cornerRadius = dp(2).toFloat()
            }
        }
        private val segmentColors = IntArray(12) { Color.rgb(38, 53, 66) }
        private val stateLabel = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setTextColor(Color.rgb(135, 154, 173)) // #879AAD
            gravity = Gravity.CENTER
            text = "dB"
        }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO

            addView(TextView(context).apply {
                text = "OUT"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                setTextColor(Color.rgb(135, 154, 173))
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(24), LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(View(context), LinearLayout.LayoutParams(1, dp(5)))
            // High/RED segments at top, low/GREEN segments at bottom.
            for (segment in 11 downTo 0) {
                addView(View(context).apply {
                    background = segmentBackgrounds[segment]
                }, LinearLayout.LayoutParams(dp(15), dp(6)))
                addView(View(context), LinearLayout.LayoutParams(1, dp(3)))
            }
            addView(stateLabel, LinearLayout.LayoutParams(dp(24), LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        fun update(level: Float, state: PlaybackOutputLevel.State) {
            for (segment in 11 downTo 0) {
                val active = state == PlaybackOutputLevel.State.ACTIVE &&
                    level >= (segment + 0.5f) / 12f
                val tint = when {
                    !active -> Color.rgb(38, 53, 66)  // #263542
                    segment >= 10 -> Color.rgb(242, 103, 104) // #F26768
                    segment >= 8 -> Color.rgb(244, 199, 109)  // #F4C76D
                    else -> Color.rgb(100, 216, 160)          // #64D8A0
                }
                if (segmentColors[segment] != tint) {
                    segmentColors[segment] = tint
                    segmentBackgrounds[segment].setColor(tint)
                }
            }
            val label = if (state == PlaybackOutputLevel.State.UNAVAILABLE) "—" else "dB"
            if (stateLabel.text.toString() != label) stateLabel.text = label
        }
    }

    // When Voice is already confirmed, ChatGPT can emit a continuous stream of
    // TYPE_WINDOW_CONTENT_CHANGED events. The previous implementation scanned up
    // to 350 Accessibility nodes on EACH event on the main/UI thread.
    // Continue to recognize ChatGPT ending on its own, but no more than once
    // every 5 seconds during an otherwise stable active conversation.
    private var lastTransitionVoiceScanAt = 0L
    private var transitionScanScheduled = false
    private val transitionScanDelayMs = 320L
    private val delayedTransitionScan = Runnable {
        transitionScanScheduled = false
        if (!ExitControl.isStopped(this) && chatGptForeground) {
            lastTransitionVoiceScanAt = SystemClock.elapsedRealtime()
            detectVoiceState()
        }
    }
    private var lastStableVoiceScanAt = 0L
    private var stableVoiceEventsSkipped = 0
    private val stableVoiceScanIntervalMs = 5_000L

    private fun isStableVoiceWithoutPendingCommand(): Boolean =
        voiceObserved && confirmedInCurrentLaunch &&
            !ChatGptBridge.voiceLaunchRequested(this) &&
            !ChatGptBridge.endRequested(this) &&
            !ChatGptBridge.probeRequested(this)

    private fun shouldDetectVoiceState(eventType: Int): Boolean {
        if (!isStableVoiceWithoutPendingCommand()) {
            // Startup/exit events can flood the Galaxy S8 main thread while
            // ChatGPT is rebuilding its Compose tree. Inspect immediately, but
            // coalesce subsequent events and guarantee one deferred inspection.
            lastStableVoiceScanAt = 0L
            stableVoiceEventsSkipped = 0
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - lastTransitionVoiceScanAt
            if (elapsed >= transitionScanDelayMs) {
                mainHandler.removeCallbacks(delayedTransitionScan)
                transitionScanScheduled = false
                lastTransitionVoiceScanAt = now
                return true
            }
            if (!transitionScanScheduled) {
                transitionScanScheduled = true
                mainHandler.postDelayed(delayedTransitionScan, transitionScanDelayMs - elapsed)
            }
            return false
        }
        val now = SystemClock.elapsedRealtime()
        // A window-state transition is important even if the last check was recent.
        val check = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            ((eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) &&
                now - lastStableVoiceScanAt >= stableVoiceScanIntervalMs)
        if (check) {
            if (stableVoiceEventsSkipped > 0) {
                MonitorLog.add(this, "A11Y_SCAN_THROTTLED skipped=$stableVoiceEventsSkipped " +
                    "intervalMs=$stableVoiceScanIntervalMs")
            }
            stableVoiceEventsSkipped = 0
            lastStableVoiceScanAt = now
        } else {
            stableVoiceEventsSkipped++
        }
        return check
    }


    // Duration probes do not alter state. Log only slow synchronous work on the UI thread.
    // The 80 ms threshold catches expensive Accessibility IPC/tree scans without flooding logcat.
    private inline fun <T> timedAccessibility(phase: String, action: () -> T): T {
        val started = SystemClock.uptimeMillis()
        try {
            return action()
        } finally {
            val duration = SystemClock.uptimeMillis() - started
            if (duration >= 80L) {
                MonitorLog.add(this, "A11Y_SLOW phase=$phase durationMs=$duration " +
                    "thread=${Thread.currentThread().name}")
            }
        }
    }

    // Diagnostic: MotionEvent.eventTime uses uptimeMillis, elapsedRealtime uses another clock.
    // Keep both clocks separate; the event dispatch age is uptime - eventTime.
    private fun traceOverlayTouch(message: String) {
        MonitorLog.add(this, "OVERLAY_TOUCH_DIAG $message " +
            "uptimeMs=${SystemClock.uptimeMillis()} elapsedMs=${SystemClock.elapsedRealtime()} " +
            "thread=${Thread.currentThread().name}")
    }

    private val pcEnd = UsbVoiceEnd()
    private var notificationEnd: android.app.PendingIntent? = null
    private var awaitingCallSince = 0L
    private var notificationWatch = false
    private var stopRetries = 0
    private var interruptedPhoto = false
    private val stopWatchingCall = Runnable { watchCallNotification(false) }

    // Subscribe only around our Start click. Do not retain notification text or extras.
    private fun watchCallNotification(enable: Boolean) {
        mainHandler.removeCallbacks(stopWatchingCall)
        if (!enable && !notificationWatch) return
        awaitingCallSince = if (enable) SystemClock.uptimeMillis() else 0L
        if (enable) {
            notificationWatch = true
            stopRetries = 0
        }
        val mask = AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
        val applied = runCatching {
            val info = checkNotNull(serviceInfo)
            info.eventTypes = if (enable) info.eventTypes or mask else info.eventTypes and mask.inv()
            serviceInfo = info
            (checkNotNull(serviceInfo).eventTypes and mask != 0) == enable
        }.getOrDefault(false)
        if (enable) mainHandler.postDelayed(stopWatchingCall, 8000)
        else if (applied) notificationWatch = false
        else if (stopRetries++ < 2) mainHandler.postDelayed(stopWatchingCall, 250)
        else MonitorLog.add(this, "VOICE_CALL_ACTION unsubscribe_failed")
    }

    private fun rememberCallAction(event: AccessibilityEvent) {
        if (awaitingCallSince == 0L || event.eventTime < awaitingCallSince ||
            SystemClock.uptimeMillis() - awaitingCallSince !in 0L..8000L ||
            event.packageName?.toString() != TARGET ||
            (projectLaunch?.acceptedButton == null && !confirmedInCurrentLaunch)) return
        val call = event.parcelableData as? android.app.Notification ?: return
        val actions = call.actions?.toList().orEmpty()
        val owned = actions.all { it.actionIntent?.creatorPackage == TARGET }
        val valid = currentVoiceNotification(call.category, call.channelId,
            call.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0,
            owned, actions.map { it.title.toString().trim() })
        MonitorLog.add(this, "VOICE_CALL_ACTION verified=$valid actions=${actions.size} owned=$owned")
        if (!valid) return
        notificationEnd = actions.single { it.title.toString().trim() == "Завершить" }.actionIntent
        watchCallNotification(false)
    }

    private fun photoYieldsToPc(): Boolean {
        if (!pcEnd.isNew(KernelWebcam.liveMicKey()) || ExitControl.micPaused(this)) return false
        mainHandler.removeCallbacks(checkPc)
        mainHandler.postAtFrontOfQueue(checkPc)
        return true
    }
    private var showTilesForPc = false
    private var transfer: UsbVoiceTransfer? = null
    // After an uncertain click only a manual action may end the conversation.
    private var recoveryRequest: UsbVoiceTransfer? = null
    private val pcRecovery get() = recoveryRequest != null
    private var releaseBarrier: ChatGptVoiceEndCapture? = null
    private var attenuation: VoiceAttenuation? = null
    private var panelEnd = false
    private var nativeEnd = false
    private var reviewingPhoto = false
    private var inactiveWindow: Int? = null

    // Cancel only our picker and draft workflow. Never send, clear or navigate a ChatGPT draft.
    private fun preemptPhoto() {
        controlPending = false
        leavingVoice = false
        interruptedPhoto = interruptedPhoto || reviewingPhoto || photos?.sending == true
        if (photos?.sending == true) photos?.cancelForEnd()
    }

    private fun reportUnsentPhoto() {
        if (!managedCall() || endButtonPending || !screenAvailable() || nativeEnd) return
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != TARGET || root.windowId != voiceWindowId) return
        reviewingPhoto = true
        refreshVoicePanel()
        MonitorLog.add(this, "PHOTO_UNSENT overlay_kept=true")
    }

    private fun requireNotificationEnd(reason: String) {
        if (waitingForClockResume || !managedCall()) return
        nativeEnd = true
        filterVolumeKeys(false)
        reviewingPhoto = false
        panelEnd = false
        inactiveWindow = null
        mainHandler.removeCallbacks(pollPanelEnd)
        cancelPcEnd()
        recoveryRequest = null
        endButtonPending = false
        explicitEndClicked = false
        spokenEndPending = false
        autoEndPending = false
        ChatGptBridge.clearEndRequest(this)
        ChatGptBridge.clearProbe(this)
        removeProbeCover("end_requires_user")
        releaseBarrier = voiceEndCapture ?: releaseBarrier
        stopVoiceEndCapture()
        stopOverlayOutputMeter()
        voiceVolume?.stopBoost()
        photos?.cancelForEnd()
        waitingTile?.visibility = View.GONE
        activeTilePanel?.visibility = View.VISIBLE
        voiceEndButton?.apply {
            text = "↓"
            contentDescription = "Открыть уведомления"
            background = endBackground(colorEnd)
            isEnabled = true
        }
        updateEndTileCountdown()
        refreshVoicePanel()
        val pkg = rootInActiveWindow?.packageName?.toString()
        if (screenAvailable() && pkg == packageName) openVoiceControls()
        MonitorLog.add(this, "VOICE_END_NATIVE reason=$reason")
    }

    // Keep Linda visible and wait for confirmation. Never retry an uncertain click.
    private fun observeNativeEnd() {
        if (!managedCall() || !screenAvailable() || recordingPresent() != false ||
            releaseBarrier?.released == false) {
            inactiveWindow = null
            return
        }
        val root = rootInActiveWindow
        if (root?.packageName?.toString() != TARGET) {
            inactiveWindow = null
            return
        }
        val controls = controlsIn(root, forceDiscovery = true)
        if (!inactive(controls) || !root.refresh()) {
            inactiveWindow = null
            return
        }
        if (inactiveWindow == root.windowId) finishVerifiedVoiceSession("NATIVE_END_CONFIRMED")
        else inactiveWindow = root.windowId
    }

    private fun inactive(c: VoiceControls) = voiceInactive(c.complete,
        c.start?.isVisibleToUser == true && c.start.isEnabled, c.end != null, c.mic != null,
        recordingPresent(), releaseBarrier?.released != false)

    private val pollPanelEnd = object : Runnable {
        override fun run() {
            if (!panelEnd || waitingForClockResume || !managedCall()) return
            val root = rootInActiveWindow
            val same = root?.packageName?.toString() == TARGET && root.windowId == voiceWindowId
            val controls = if (same && screenAvailable() &&
                (!explicitEndClicked || recordingPresent() == false))
                controlsIn(checkNotNull(root), forceDiscovery = true) else null
            if (controls != null && inactive(controls) && root?.refresh() == true) {
                if (inactiveWindow == root.windowId) {
                    if (explicitEndClicked && screenAvailable()) {
                        controls.projectUp?.let { runCatching { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) } }
                    }
                    finishVerifiedVoiceSession(if (spokenEndPending) "VOICE_COMMAND" else "USER_BUTTON")
                    return
                }
                inactiveWindow = root.windowId
            } else inactiveWindow = null
            val target = if (!explicitEndClicked && controls?.start == null && controls != null)
                verifiedEndTarget(controls) else null
            val step = exitStep(SystemClock.elapsedRealtime() - endTapAt, explicitEndClicked,
                true, screenAvailable() && managedCall(), target != null)
            when (step) {
                ExitStep.CLICK -> {
                    if (rootInActiveWindow?.windowId != voiceWindowId) return requireNotificationEnd("window_changed")
                    val clicked = runCatching { target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
                        .getOrDefault(false)
                    MonitorLog.add(this@ChatGptUiMonitor, "VOICE_END_CLICK success=$clicked manual=true")
                    if (!clicked) return requireNotificationEnd("manual_click_failed")
                    explicitEndClicked = true
                }
                ExitStep.SHOW_CHAT, ExitStep.CANCEL -> return requireNotificationEnd("manual_unverified")
                ExitStep.WAIT -> if (!explicitEndClicked && controls != null && controls.start == null &&
                    controls.end == null && interruptedPhoto) endPhotoCall(null)
            }
            mainHandler.postDelayed(this, if (explicitEndClicked) 250L else 180L)
        }
    }

    private fun cancelPcEnd() {
        mainHandler.removeCallbacks(verifyPcEnd)
        attenuation?.close()
        attenuation = null
        transfer = null
    }

    private fun screenAvailable() =
        getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
            getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false

    private fun pcEndTarget(root: AccessibilityNodeInfo): VoiceControls? {
        if (root.packageName?.toString() != TARGET || root.windowId != voiceWindowId) return null
        val controls = controlsIn(root)
        val end = controls.end ?: return null
        val mic = controls.mic ?: return null
        if (controls.start != null || !end.isVisibleToUser || !mic.isVisibleToUser ||
            end.windowId != voiceWindowId || mic.windowId != voiceWindowId) return null
        return controls
    }

    private fun verifiedEndTarget(c: VoiceControls): AccessibilityNodeInfo? = runCatching {
        val end = c.end ?: return null
        val mic = c.mic ?: return null
        fun matches(node: AccessibilityNodeInfo, kind: String) =
            node.refresh() && node.packageName?.toString() == TARGET && node.windowId == voiceWindowId &&
                node.isVisibleToUser && node.isEnabled && controlKind(node.contentDescription?.toString()) == kind
        if (!matches(mic, "mic") || !matches(end, "end")) return null
        val target = clickableProjectControl(end) ?: return null
        if (target == clickableProjectControl(mic) || target.packageName?.toString() != TARGET ||
            target.windowId != voiceWindowId) return null
        target
    }.getOrNull()

    // The automatic path never sets the persisted manual End flag. The click is
    // issued on this same UI turn, before camera teardown or redraw of the panel.
    private fun clickForPc(t: UsbVoiceTransfer, controls: VoiceControls) {
        val target = verifiedEndTarget(controls)
        if (target == null || !managedCall() || !screenAvailable() || ExitControl.micPaused(this) ||
            SystemClock.elapsedRealtime() - endTapAt !in 0..2000 ||
            !t.claimClick(KernelWebcam.liveMicKey(), activeVoiceSince, target.windowId,
                target.isEnabled && target.isVisibleToUser && target.isClickable)) {
            if (KernelWebcam.liveMicKey() != t.key) restoreEndButtonForRetry("pc_cancelled")
            else requireNotificationEnd("pc_target_changed")
            return
        }
        attenuation = VoiceAttenuation(this).also { it.start() }
        val clicked = runCatching { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        MonitorLog.add(this, "VOICE_END_CLICK success=$clicked pc=true")
        if (!clicked) {
            requireNotificationEnd("pc_click_failed")
            return
        }
        explicitEndClicked = true
        voiceEndCapture?.stop()
        refreshVoicePanel()
        updateEndTileCountdown()
    }

    // An attachment can replace both Voice buttons. Use ChatGPT's own End action once.
    // A draft can hide both voice controls. Only use this launch's verified End action.
    private fun endPhotoCall(t: UsbVoiceTransfer?) {
        val action = notificationEnd ?: return
        if (t == null && (!panelEnd || !endButtonPending || nativeEnd)) return
        if (!interruptedPhoto || explicitEndClicked || t !== transfer || t?.verifying == true || !managedCall() ||
            !confirmedInCurrentLaunch || !screenAvailable() || ExitControl.micPaused(this) ||
            recordingPresent() != true || action.creatorPackage != TARGET) return
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != TARGET || root.windowId != voiceWindowId ||
            SystemClock.elapsedRealtime() - endTapAt !in 0..2000 ||
            (t != null && !t.claimClick(KernelWebcam.liveMicKey(), activeVoiceSince, root.windowId, true))) return
        notificationEnd = null
        val sent = runCatching { action.send() }.isSuccess
        MonitorLog.add(this, "VOICE_END_NOTIFICATION success=$sent pc=${t != null}")
        if (!sent) return requireNotificationEnd("notification_failed")
        explicitEndClicked = true
        voiceEndCapture?.stop()
        refreshVoicePanel()
    }

    // Only the user's End button may retry after an interrupted or ambiguous click.
    // Do not store a delayed click or bypass either recording check on this path.
    private fun retryPcManually(t: UsbVoiceTransfer) {
        val root = rootInActiveWindow ?: return
        if (!managedCall() || !screenAvailable() || root.packageName?.toString() != TARGET ||
            !t.beginManualCheck(activeVoiceSince, root.windowId)) return
        transfer = t
        showTilesForPc = true
        endButtonPending = true
        pauseVolume()
        endTapAt = SystemClock.elapsedRealtime()
        voiceEndButton?.isEnabled = false
        explicitEndClicked = true
        val controls = pcEndTarget(root)
        if (controls != null) {
            val target = verifiedEndTarget(controls)
            if (target != null && screenAvailable()) {
                runCatching { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            }
        }
        refreshVoicePanel()
        mainHandler.postDelayed(verifyPcEnd, 65L)
    }

    private fun recordingPresent(): Boolean? = runCatching {
        getSystemService(AudioManager::class.java).activeRecordingConfigurations.any {
            it.clientAudioSource == android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION
        }
    }.getOrNull()

    // Poll recording metadata before reading a changing tree. Avoid re-entering
    // Accessibility from every animation event. Never use silence as proof of End.
    private val verifyPcEnd = object : Runnable {
        override fun run() {
            val t = transfer ?: return
            if (!endButtonPending || waitingForClockResume) return
            val target = if (!t.verifying && screenAvailable()) rootInActiveWindow?.let(::pcEndTarget) else null
            when (exitStep(SystemClock.elapsedRealtime() - endTapAt, t.verifying,
                KernelWebcam.liveMicKey() == t.key && !ExitControl.micPaused(this@ChatGptUiMonitor),
                managedCall() && screenAvailable() && activeVoiceSince == t.call, target != null)) {
                ExitStep.CANCEL -> return restoreEndButtonForRetry("pc_cancelled")
                ExitStep.SHOW_CHAT -> return requireNotificationEnd("pc_unverified")
                ExitStep.CLICK -> clickForPc(t, checkNotNull(target))
                ExitStep.WAIT -> if (!t.verifying && interruptedPhoto) endPhotoCall(t)
            }
            if (transfer !== t) return
            if (t.verifying && releaseBarrier?.released != false && recordingPresent() == false) {
                val root = rootInActiveWindow
                if (root?.packageName?.toString() == TARGET && root.windowId == t.window) {
                    val c = controlsIn(root, forceDiscovery = true)
                    if (t.finished(c.start?.isVisibleToUser == true && c.start.isEnabled,
                            c.mic != null, c.complete, c.end != null, c.projectUp != null,
                            recordingPresent(), releaseBarrier?.released != false) &&
                        screenAvailable() && managedCall() && root.refresh()) {
                        MonitorLog.add(this@ChatGptUiMonitor,
                            "VOICE_END_UI_CONFIRMED clicked=true sinceTapMs=${SystemClock.elapsedRealtime() - endTapAt}")
                        c.projectUp?.let { runCatching { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) } }
                        finishVerifiedVoiceSession("USB")
                        return
                    }
                }
            }
            if (transfer === t) mainHandler.postDelayed(this, if (t.verifying) 65L else 100L)
        }
    }
    private val checkPc = object : Runnable {
        override fun run() {
            if (voiceEndOverlay == null || waitingForClockResume || endButtonPending || pcRecovery || nativeEnd) return
            val key = KernelWebcam.liveMicKey()
            val button = voiceEndButton
            if (pcEnd.isNew(key) && button != null && (reviewingPhoto || button.isShown) && button.isEnabled &&
                managedCall() && isStableVoiceWithoutPendingCommand() && !leavingVoice &&
                !ExitControl.micPaused(this@ChatGptUiMonitor) &&
                key != null && screenAvailable()) {
                val root = rootInActiveWindow
                val linda = MainActivity.canShowUsbPreview() && root?.packageName?.toString() == packageName
                val picker = photos?.activePicker(root) == true
                val chat = root?.packageName?.toString() == TARGET
                if ((linda || chat || picker) && pcEnd.take(key, KernelWebcam.liveMicKey())) {
                    MonitorLog.add(this@ChatGptUiMonitor, "USB_REQUEST_END_VOICE")
                    val t = UsbVoiceTransfer(key, activeVoiceSince, voiceWindowId)
                    releaseBarrier = voiceEndCapture
                    transfer = t
                    showTilesForPc = true
                    endButtonPending = true
                    pauseVolume()
                    endTapAt = SystemClock.elapsedRealtime()
                    button.isEnabled = false
                    preemptPhoto()
                    val target = if (chat) rootInActiveWindow?.let(::pcEndTarget) else null
                    if (target != null) clickForPc(t, target)
                    else if (linda && !openVoiceControls()) requireNotificationEnd("pc_open_failed")
                    if (transfer === t) mainHandler.postDelayed(verifyPcEnd, 65L)
                    return
                }
            }
            mainHandler.postDelayed(this, 100L)
        }
    }

    private fun showVoiceEndOverlay(volumeSession: VoiceVolumeSession = VoiceVolumeSession()) {
        if (voiceEndOverlay != null || ExitControl.isStopped(this)) return
        showTilesForPc = false
        try {
            val button = android.widget.Button(this).apply {
                text = "✕"
                contentDescription = "Завершить разговор"
                textSize = 40f
                setAllCaps(false)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(3), dp(3), dp(3), dp(3))
                setTextColor(Color.WHITE)
                background = endBackground(colorEnd)
                setOnTouchListener { view, event ->
                    // Consume the touch sequence and call performClick synchronously on UP.
                    // With the default Button dispatch we observed a 17.2 s gap from UP to
                    // onClick despite prompt delivery of both MotionEvents. Keep the same
                    // OnClickListener (also used for accessibility/programmatic clicks).
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            overlayTouchDownAt = SystemClock.uptimeMillis()
                            traceOverlayTouch("DOWN eventAgeMs=${SystemClock.uptimeMillis() - event.eventTime} " +
                                "pending=$endButtonPending enabled=$isEnabled")
                            isPressed = !endButtonPending && isEnabled
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            isPressed = !endButtonPending && isEnabled &&
                                event.x >= 0f && event.x < width &&
                                event.y >= 0f && event.y < height
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            val shouldClick = isPressed && !endButtonPending && isEnabled
                            isPressed = false
                            traceOverlayTouch("UP sinceDownMs=${SystemClock.uptimeMillis() - overlayTouchDownAt} " +
                                "eventAgeMs=${SystemClock.uptimeMillis() - event.eventTime} " +
                                "directClick=$shouldClick")
                            if (shouldClick) {
                                traceOverlayTouch("UP_DIRECT_PERFORM_CLICK")
                                view.performClick()
                            }
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            isPressed = false
                            traceOverlayTouch("CANCEL")
                            true
                        }
                        else -> true
                    }
                }
                setOnClickListener {
                    traceOverlayTouch("CLICK_ENTER sinceDownMs=${SystemClock.uptimeMillis() - overlayTouchDownAt} " +
                        "pending=$endButtonPending")
                    if (endButtonPending) return@setOnClickListener
                    if (nativeEnd) {
                        performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                        return@setOnClickListener
                    }
                    recoveryRequest?.let {
                        retryPcManually(it)
                        return@setOnClickListener
                    }
                    endButtonPending = true
                    pauseVolume()
                    endTapAt = SystemClock.elapsedRealtime()
                    preemptPhoto()
                    overlayDrawLogged = false
                    isEnabled = false
                    refreshVoicePanel()
                    background = endBackground(Color.DKGRAY)
                    text = "…"
                    updateEndTileCountdown()
                    traceOverlayTouch("STATE_CHANGED sinceClickMs=${SystemClock.elapsedRealtime() - endTapAt} " +
                        "enabled=$isEnabled bg=DKGRAY text=$text")
                    // The next pre-draw proves the button had a chance to render.
                    val observer = viewTreeObserver
                    val listener = object : ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            if (!overlayDrawLogged) {
                                overlayDrawLogged = true
                                traceOverlayTouch("BUTTON_PREDRAW sinceClickMs=${SystemClock.elapsedRealtime() - endTapAt}")
                                if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(this)
                            }
                            return true
                        }
                    }
                    if (observer.isAlive) observer.addOnPreDrawListener(listener)
                    postOnAnimation {
                        traceOverlayTouch("NEXT_FRAME_CALLBACK sinceClickMs=${SystemClock.elapsedRealtime() - endTapAt}")
                    }
                    post {
                        traceOverlayTouch("MAIN_QUEUE_CALLBACK sinceClickMs=${SystemClock.elapsedRealtime() - endTapAt}")
                    }
                    MonitorLog.add(this@ChatGptUiMonitor, "VOICE_OVERLAY_END_PRESSED elapsedMs=$endTapAt overlay_kept=true")
                    // Keep the SAME overlay visible while the existing ChatGPT
                    // Accessibility click and confirmation are in progress.
                    ChatGptBridge.clearProbe(this@ChatGptUiMonitor)
                    probeScheduled = false
                    manualInactiveVerificationPending = false
                if (managedCall() && confirmedInCurrentLaunch) {
                    panelEnd = true
                    inactiveWindow = null
                    explicitEndClicked = false
                    releaseBarrier = voiceEndCapture
                    voiceEndCapture?.stop()
                    if (rootInActiveWindow?.packageName?.toString() == packageName && screenAvailable())
                        openVoiceControls()
                    mainHandler.post(pollPanelEnd)
                    return@setOnClickListener
                }
                    ChatGptBridge.requestEnd(this@ChatGptUiMonitor)
                    MonitorLog.add(this@ChatGptUiMonitor, "END_REQUEST_POSTED sinceTapMs=${SystemClock.elapsedRealtime() - endTapAt}")
                    val currentTap = endTapAt
                    // Never leave the red End button grey forever if ChatGPT's
                    // Accessibility tree is temporarily absent or ambiguous.
                    mainHandler.postDelayed({
                        if (endButtonPending && endTapAt == currentTap &&
                            !waitingForClockResume && voiceEndOverlay != null) {
                            restoreEndButtonForRetry("unverified_after_8s")
                        }
                    }, 8_000L)
                    mainHandler.post {
                        if (endTapAt == currentTap && endButtonPending && !waitingForClockResume &&
                            !ExitControl.isStopped(this@ChatGptUiMonitor)) {
                            detectVoiceState(bringChatGptForEnd = true)
                        }
                    }
                }
            }
            val landscape = resources.displayMetrics.widthPixels >= resources.displayMetrics.heightPixels
            val gap = dp(JarvisLayout.gap)
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.rgb(6, 12, 20))
                setPadding(gap, gap, gap, gap)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            val header = LinearLayout(this).apply {
                background = flatTile(colorHeader)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(13), 0, dp(13), 0)
            }
            fun headerField(value: String, size: Int, weight: Float, color: Int) =
                TextView(this).apply {
                    text = value
                    setTextColor(color)
                    maxLines = 1
                    gravity = Gravity.CENTER_VERTICAL
                    setAutoSizeTextTypeUniformWithConfiguration(9, size, 1, TypedValue.COMPLEX_UNIT_SP)
                    header.addView(this, LinearLayout.LayoutParams(0, -1, weight))
                }
            val name = AssistantClockSettingsStore.load(this).displayName
            headerField(name, 27, 1.2f, Color.WHITE).setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            val clock = headerField("00:00", 23, 1f, Color.WHITE)
            clock.typeface = Typeface.MONOSPACE
            val volumeHeader = if (landscape) headerField("Разговор", 15, 0.9f, Color.rgb(167, 202, 223)) else null
            volumeHeader?.setOnClickListener { updateVoiceVolume(announce = true) }
            val session = headerField("00:00:00", 20, 1.3f, Color.rgb(177, 229, 255))
            session.typeface = Typeface.MONOSPACE
            val status = TextView(this).apply {
                textSize = if (landscape) 15f else 11f
                setTextColor(colorStatusWaiting)
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                text = "● Идёт подключение"
                maxLines = 1
            }
            status.setAutoSizeTextTypeUniformWithConfiguration(9, 15, 1, TypedValue.COMPLEX_UNIT_SP)
            header.addView(status, LinearLayout.LayoutParams(0, -1, 2.2f))
            overlayStatus = status
            panel.addView(header, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(JarvisLayout.headerHeight)
            ).apply { bottomMargin = gap })

            val meter = OverlayOutputMeter(this)
            val meterTile = FrameLayout(this).apply { background = flatTile(colorMeter) }
            meterTile.addView(meter, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ))
            val tasks = TodoistPanel(this).apply { background = flatTile(colorClock) }
            val cameraButton = android.widget.ImageButton(this).apply {
                setImageResource(R.drawable.ic_jarvis_camera)
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(13), dp(13), dp(13), dp(13))
                setOnTouchListener(directTouchClick())
                setOnClickListener { withVoiceControls { photos?.capture() } }
            }
            val cameraLabel = TextView(this).apply {
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, TypedValue.COMPLEX_UNIT_SP)
                maxLines = 2
            }
            val preview = FrontPreview(this)
            // Hide all actions until Voice is confirmed.
            val contentRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            contentRow.addView(meterTile, LinearLayout.LayoutParams(
                dp(JarvisLayout.meterWidth),
                LinearLayout.LayoutParams.MATCH_PARENT
            ).apply { rightMargin = gap })

            val slot = View(this)
            val diameter = dp(JarvisLayout.diameter)
            val caption = TextView(this).apply {
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                maxLines = 2
                setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, TypedValue.COMPLEX_UNIT_SP)
            }
            // The overlay has its own insets. Keep each action centred over its label.
            val center = object : FrameLayout(this) {
                override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                    val buttonSize = minOf(diameter, width, height / 2)
                    fun place(view: View, x: Int, y: Int, w: Int, h: Int) {
                        view.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
                        view.layout(x, y, x + w, y + h)
                    }
                    fun action(control: View, label: View, top: Int, bottom: Int) {
                        val space = (bottom - top).coerceAtLeast(0)
                        val text = minOf(dp(30), space / 3)
                        val size = minOf(buttonSize, space - text)
                        val y = top + (space - size - text) / 2
                        place(control, (width - size) / 2, y, size, size)
                        place(label, 0, y + size, width, text)
                    }
                    val split = height / 2
                    action(cameraButton, cameraLabel, 0, (split - gap / 2).coerceAtLeast(0))
                    action(button, caption, split + gap / 2, height)
                }
            }
            listOf(cameraButton, cameraLabel, button, caption).forEach { center.addView(it) }
            val right = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(tasks, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
                addView(center, LinearLayout.LayoutParams(diameter + 4 * gap + dp(24),
                    LinearLayout.LayoutParams.MATCH_PARENT))
                addView(slot, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            }
            val wait = FrameLayout(this).apply {
                background = flatTile(colorHeader)
                addView(TextView(this@ChatGptUiMonitor).apply {
                    text = "Подключение…"
                    textSize = if (landscape) 34f else 29f
                    setTextColor(Color.WHITE)
                    setTypeface(Typeface.DEFAULT, Typeface.NORMAL)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                ))
            }
            val rightRegion = FrameLayout(this)
            rightRegion.addView(right, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            rightRegion.addView(wait, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            right.visibility = if (voiceObserved && confirmedInCurrentLaunch) View.VISIBLE else View.GONE
            wait.visibility = if (voiceObserved && confirmedInCurrentLaunch) View.GONE else View.VISIBLE
            contentRow.addView(rightRegion, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f
            ))
            panel.addView(contentRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START }
            val host = FrameLayout(this)
            host.addView(panel)
            host.addView(preview)
            val volume = JarvisVolume(host, volumeHeader, volumeSession, ::volumePanelActive)
            var expanded = false
            fun positionPreview() {
                val rect = Rect(0, 0, slot.width, slot.height)
                host.offsetDescendantRectToMyCoords(slot, rect)
                preview.layoutParams = FrameLayout.LayoutParams(
                    if (expanded) host.width else rect.width(),
                    if (expanded) host.height else rect.height()
                ).apply {
                    if (!expanded) { leftMargin = rect.left; topMargin = rect.top }
                }
            }
            slot.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> positionPreview() }
            preview.setOnClickListener { expanded = !expanded; positionPreview() }
            preview.visibility = View.GONE
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(host, params)
            voiceEndOverlay = host
            voiceVolume = volume
            host.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit
                override fun onViewDetachedFromWindow(view: View) {
                    if (voiceEndOverlay === view) stopVolumePanel()
                }
            })
            runCatching { getSystemService(AudioManager::class.java).registerAudioDeviceCallback(outputChange, mainHandler) }
            volumeObserver = runCatching {
                LinkedVolume.observe(this) { updateVoiceVolume() }
            }.getOrNull()
            waitingTile = wait
            activeTilePanel = right
            voiceEndButton = button
            if (KernelWebcam.paired) {
                mainHandler.removeCallbacks(checkPc)
                mainHandler.post(checkPc)
            }
            endCaption = caption
            photos = JarvisPhotos(this, preview, {
                voiceObserved && !endButtonPending && !nativeEnd && !waitingForClockResume &&
                    !ExitControl.isStopped(this) && screenAvailable() &&
                    (!confirmedInCurrentLaunch || ChatGptBridge.verifiedBackgroundSession(this))
            }, ::photoYieldsToPc, ::reportUnsentPhoto) { enabled, action ->
                cameraButton.isEnabled = enabled && !reviewingPhoto && !nativeEnd
                cameraButton.contentDescription = action
                cameraButton.background = endBackground(if (cameraButton.isEnabled) Color.rgb(11, 126, 87) else Color.DKGRAY)
                cameraLabel.text = action
            }
            overlayOutputMeter = meter
            overlayClock = clock
            overlaySession = session
            startOverlayClock()
            endButtonPending = false
            updateEndTileCountdown()
            waitingForClockResume = false
            refreshVoicePanel()
            if (voiceObserved) startOverlayOutputMeter()
            startUiWatchdog()
            MonitorLog.add(this, "VOICE_END_OVERLAY_SHOWN phase=pre_chatgpt_launch_or_active tiles=tasks_camera_end_preview")
        } catch (e: Exception) {
            MonitorLog.add(this, "VOICE_END_OVERLAY_FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun stopVolumePanel() {
        volumeWindowId = -1
        volumeWindowFocused = false
        filterVolumeKeys(false)
        runCatching { getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(outputChange) }
        volumeObserver?.let { unregisterReceiver(it) }
        volumeObserver = null
        voiceVolume?.stopBoost()
    }

    private fun removeVoiceEndOverlay(reason: String) {
        stopVolumePanel()
        watchCallNotification(false)
        notificationEnd = null
        interruptedPhoto = false
        reviewingPhoto = false
        panelEnd = false
        mainHandler.removeCallbacks(pollPanelEnd)
        cancelPcEnd()
        voiceVolume = null
        controlPending = false
        endRecognizerFactory = null
        stopVoiceEndCapture()
        hideRestoreNotification()
        val overlay = voiceEndOverlay
        if (overlay == null) {
            stopOverlayOutputMeter()
            return
        }
        stopUiWatchdog()
        stopOverlayClock()
        stopOverlayOutputMeter()
        overlayOutputMeter = null
        photos?.dispose()
        photos = null
        waitingTile = null
        activeTilePanel = null
        mainHandler.removeCallbacks(checkPc)
        voiceEndOverlay = null
        voiceEndButton = null
        endCaption = null
        endButtonPending = false
        showTilesForPc = false
        manualInactiveVerificationPending = false
        runCatching { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeViewImmediate(overlay) }
        MonitorLog.add(this, "VOICE_END_OVERLAY_HIDDEN reason=$reason")
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // A watchdog on a SEPARATE thread can sample the main thread even when
    // Accessibility callbacks or view traversal have stopped its message queue.
    private val uiWatchdogThread = android.os.HandlerThread("AngelikaUiWatchdog").apply { start() }
    private val uiWatchdogHandler = android.os.Handler(uiWatchdogThread.looper)
    private val uiWatchdogGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    private fun startUiWatchdog() {
        val generation = uiWatchdogGeneration.incrementAndGet()
        val awaitingMainSince = java.util.concurrent.atomic.AtomicLong(0L)
        val tick = object : Runnable {
            var lastStackSampleAt = 0L
            override fun run() {
                if (uiWatchdogGeneration.get() != generation) return
                val now = SystemClock.uptimeMillis()
                val pendingSince = awaitingMainSince.get()
                if (pendingSince == 0L) {
                    awaitingMainSince.set(now)
                    mainHandler.post {
                        val sentAt = awaitingMainSince.getAndSet(0L)
                        if (sentAt != 0L && uiWatchdogGeneration.get() == generation) {
                            val delay = SystemClock.uptimeMillis() - sentAt
                            if (delay >= 250L) {
                                MonitorLog.add(this@ChatGptUiMonitor,
                                    "UI_WATCHDOG_MAIN_ACK delayMs=$delay")
                            }
                        }
                    }
                } else if (now - pendingSince >= 800L && now - lastStackSampleAt >= 2000L) {
                    lastStackSampleAt = now
                    val stack = runCatching {
                        android.os.Looper.getMainLooper().thread.stackTrace
                            .take(16).joinToString(" | ") { it.toString() }
                    }.getOrElse { "stack_unavailable_${it.javaClass.simpleName}" }
                    MonitorLog.add(this@ChatGptUiMonitor,
                        "UI_WATCHDOG_BLOCKED delayMs=${now - pendingSince} mainStack=$stack")
                }
                uiWatchdogHandler.postDelayed(this, 500L)
            }
        }
        uiWatchdogHandler.post(tick)
    }

    private fun stopUiWatchdog() {
        uiWatchdogGeneration.incrementAndGet()
    }
    // The return timer must not depend on Accessibility callbacks or verbose logging
    // running on the main/UI thread.
    private val returnThread = android.os.HandlerThread("AngelikaClockReturn").apply { start() }
    private val returnHandler = android.os.Handler(returnThread.looper)
    private var leavingVoice = false
    // A voice UI must be observed in THIS launch before its disappearance counts as an ending.
    @Volatile private var confirmedInCurrentLaunch = false
    // Bounded microphone handoff: if Voice never confirms, return to our dashboard.
    private val voiceLaunchTimeoutGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val voiceLaunchTimeoutMs = ChatGptBridge.VOICE_LAUNCH_TIMEOUT_MS
    private data class ProjectVoiceButton(val windowId: Int, val bounds: Rect)

    private class ProjectVoiceLaunch(
        val deadlineMs: Long,
        val standby: UsbStandby.Window?,
        val createEndRecognizer: () -> org.vosk.Recognizer?
    ) {
        var rowOpened = false
        var dispatched = false
        var returningFromProjectChat = false
        var buttonLogged = false
        val pacing = VoiceLaunchPacing()
        var lastScanAt = 0L
        var acceptedButton: ProjectVoiceButton? = null
        var acceptedAt = 0L
        var waitingForAudio = false
        var retryBlocked = false
        var retried = false
        var sameButtonScans = 0
    }

    private var projectLaunch: ProjectVoiceLaunch? = null
    private var ignoreVoiceAfterProjectTimeout = false
    private var projectScanDueAt = Long.MAX_VALUE
    private val projectLaunchScan = Runnable {
        projectScanDueAt = Long.MAX_VALUE
        val launch = projectLaunch ?: return@Runnable
        if (!launch.dispatched) return@Runnable
        if (ExitControl.isStopped(this)) return@Runnable
        if (cancelForPc(launch)) return@Runnable
        if (ChatGptBridge.endRequested(this) || ChatGptBridge.probeRequested(this)) {
            detectVoiceState()
        } else if (SystemClock.elapsedRealtime() < launch.deadlineMs &&
            ChatGptBridge.voiceLaunchRequested(this)) {
            // Querying a disappearing window can block the main thread for seconds.
            // Poll the local audio service first, then verify ChatGPT's actual controls.
            if (launch.waitingForAudio) {
                val elapsed = SystemClock.elapsedRealtime() - launch.acceptedAt
                val recording = communicationRecording()
                if (!recording && elapsed < 400L) {
                    scheduleProjectLaunchScan(75L)
                    return@Runnable
                }
                launch.waitingForAudio = false
                MonitorLog.add(this, "VOICE_RECORDING_CHECK active=$recording sinceClickMs=$elapsed")
            }
            timedAccessibility("projectLaunchScan") {
                launch.lastScanAt = SystemClock.elapsedRealtime()
                val root = timedAccessibility("projectLaunch.rootInActiveWindow") { rootInActiveWindow }
                if (root?.packageName?.toString() == TARGET) {
                    advanceProjectVoiceLaunch(root, launch)
                } else if (launch.acceptedButton != null) {
                    launch.retryBlocked = true
                }
            }
        }
        if (projectLaunch === launch && SystemClock.elapsedRealtime() < launch.deadlineMs) {
            scheduleProjectLaunchScan(if (launch.waitingForAudio) 75L else launch.pacing.pollMs)
        }
    }

    private fun scheduleProjectLaunchScan(delayMs: Long = 0L) {
        val launch = projectLaunch ?: return
        val now = SystemClock.elapsedRealtime()
        val interval = if (launch.waitingForAudio) 75L else launch.pacing.minScanIntervalMs
        val dueAt = maxOf(now + delayMs, launch.lastScanAt + interval)
        if (dueAt >= projectScanDueAt || dueAt >= launch.deadlineMs) return
        mainHandler.removeCallbacks(projectLaunchScan)
        projectScanDueAt = dueAt
        mainHandler.postDelayed(projectLaunchScan, dueAt - now)
    }

    private fun clearProjectLaunch() {
        projectLaunch = null
        projectScanDueAt = Long.MAX_VALUE
        mainHandler.removeCallbacks(projectLaunchScan)
    }

    // Voice can be recording behind an old draft even though End and Mic are missing.
    private fun retainUnconfirmedLaunch(reason: String): Boolean {
        val launch = projectLaunch ?: return false
        if (!watchUnconfirmedLaunch(launch.acceptedButton != null, recordingPresent())) return false
        ChatGptBridge.setBackgroundSession(this, true)
        ChatGptBridge.clearVoiceRequest(this)
        clearProjectLaunch()
        endRecognizerFactory = launch.createEndRecognizer
        requireNotificationEnd(reason)
        return true
    }

    // Once Start was accepted only verified Voice shutdown may release the microphone.
    private fun cancelForPc(launch: ProjectVoiceLaunch): Boolean {
        if (KernelWebcam.mayLaunch(launch.standby)) return false
        launch.retryBlocked = true
        if (launch.acceptedButton != null) return false
        MonitorLog.add(this, "USB_NAME_CANCELLED_BEFORE_START")
        returnFromLaunch(launch, timeout = false)
        return true
    }

    private fun startVoiceLaunchTimeout(standby: UsbStandby.Window?, createEndRecognizer: () -> org.vosk.Recognizer?) {
        watchCallNotification(false)
        notificationEnd = null
        interruptedPhoto = false
        nativeEnd = false
        panelEnd = false
        inactiveWindow = null
        recoveryRequest = null
        releaseBarrier = null
        pcEnd.begin(standby?.let { it.epoch to 0 } ?: KernelWebcam.micBaseline())
        stopVoiceEndCapture()
        spokenEndPending = false
        clearProjectLaunch()
        mainHandler.removeCallbacks(delayedTransitionScan)
        transitionScanScheduled = false
        confirmedInCurrentLaunch = false
        voiceObserved = false
        activeVoiceSince = 0L
        leavingVoice = false
        knownMicMuted = null
        ignoreVoiceAfterProjectTimeout = false
        val generation = voiceLaunchTimeoutGeneration.incrementAndGet()
        val startedAt = SystemClock.elapsedRealtime()
        val launch = ProjectVoiceLaunch(startedAt + voiceLaunchTimeoutMs, standby, createEndRecognizer)
        projectLaunch = launch
        MonitorLog.add(this, "VOICE_LAUNCH_TIMEOUT_ARMED timeoutMs=$voiceLaunchTimeoutMs generation=$generation")
        returnHandler.postDelayed({
            mainHandler.post {
                if (generation != voiceLaunchTimeoutGeneration.get() ||
                    projectLaunch !== launch || ExitControl.isStopped(this) ||
                    confirmedInCurrentLaunch || ChatGptBridge.backgroundSessionActive(this)) return@post
                MonitorLog.add(this, "VOICE_LAUNCH_TIMEOUT elapsedMs=${SystemClock.elapsedRealtime() - startedAt} " +
                    "chatGptForeground=$chatGptForeground voiceObserved=$voiceObserved")
                if (retainUnconfirmedLaunch("launch_timeout")) return@post
                returnFromLaunch(launch, timeout = true)
            }
        }, voiceLaunchTimeoutMs)
    }

    private fun returnFromLaunch(launch: ProjectVoiceLaunch, timeout: Boolean) {
        val generation = voiceLaunchTimeoutGeneration.get()
        ChatGptBridge.clearVoiceRequest(this)
        ChatGptBridge.setBackgroundSession(this, false)
        clearProjectLaunch()
        ignoreVoiceAfterProjectTimeout = true
        waitingForClockResume = true
        endTapAt = SystemClock.elapsedRealtime()
        voiceObserved = false
        knownMicMuted = null
        MainActivity.showActiveAfterFailedVoiceLaunch()
        if (timeout) Toast.makeText(this, if (launch.buttonLogged) {
            "Не удалось запустить голос в проекте"
        } else {
            "Не удалось открыть «$VOICE_PROJECT»"
        }, Toast.LENGTH_LONG).show()
        try {
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
            MonitorLog.add(this, "VOICE_LAUNCH_RETURN_DISPATCHED")
            mainHandler.postDelayed({
                if (generation == voiceLaunchTimeoutGeneration.get() && waitingForClockResume)
                    retryClockReturn()
            }, 2200L)
        } catch (e: Exception) {
            retryClockReturn()
            MonitorLog.add(this, "VOICE_LAUNCH_RETURN_FAILED ${e.javaClass.simpleName}")
        }
    }
    private var activeVoiceSince = 0L
    private var nextReturnAt = 0L
    private var missingAudioSince = 0L
    private var nextCheckAt = 0L
    private var controlPending = false

    private fun managedCall() = voiceEndOverlay != null && !waitingForClockResume &&
        !ExitControl.isStopped(this) && ChatGptBridge.verifiedBackgroundSession(this)

    // The overlay stays attached while Android switches between the two activities.
    // Only Linda-initiated calls may move the user's task to the front.
    private fun maintainVoiceScreen() {
        if (nativeEnd) return observeNativeEnd()
        if (reviewingPhoto) {
            if (!endButtonPending && managedCall() && screenAvailable()) {
                val root = rootInActiveWindow
                if (root?.packageName?.toString() == TARGET) {
                    if (root.windowId != voiceWindowId) {
                        requireNotificationEnd("review_window_changed")
                        return
                    }
                    if (pcEndTarget(root)?.let(::verifiedEndTarget) != null) {
                        reviewingPhoto = false
                        refreshVoicePanel()
                    } else if (recordingPresent() == false) observeNativeEnd()
                }
            }
            return
        }
        if (!managedCall() || !isStableVoiceWithoutPendingCommand() || endButtonPending || pcRecovery ||
            controlPending || photos?.sending == true || leavingVoice) return
        val now = SystemClock.elapsedRealtime()
        if (!MainActivity.clockInForeground() && !KernelWebcam.signedLinkLive()) {
            if (now < nextReturnAt || now - activeVoiceSince < 1500L ||
                rootInActiveWindow?.packageName?.toString() != TARGET) return
            nextReturnAt = now + 2500L
            runCatching {
                startActivity(Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP)
                })
                MonitorLog.add(this, "VOICE_LINDA_FOREGROUND_REQUESTED")
            }.onFailure { MonitorLog.add(this, "VOICE_LINDA_RETURN_FAILED ${it.javaClass.simpleName}") }
            return
        }
        // A missing recording is only a reason to check the UI, never proof of End.
        if (communicationRecording()) {
            missingAudioSince = 0L
        } else if (missingAudioSince == 0L) {
            missingAudioSince = now
        } else if (now - missingAudioSince >= 3500L && now >= nextCheckAt) {
            nextCheckAt = now + 15000L
            requestOverlayProbe("BACKGROUND_AUDIO_LOST")
        }
    }

    private fun openVoiceControls(): Boolean {
        if (voiceEndOverlay?.isShown != true) return false
        if (rootInActiveWindow?.packageName?.toString() == TARGET) return true
        val intent = packageManager.getLaunchIntentForPackage(TARGET) ?: return false
        return runCatching {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    private fun withVoiceControls(action: () -> Unit) {
        if (!managedCall() || controlPending || !isStableVoiceWithoutPendingCommand() ||
            photos?.sending == true || !openVoiceControls()) return
        val session = activeVoiceSince
        val deadline = SystemClock.elapsedRealtime() + 4000L
        controlPending = true
        mainHandler.post(object : Runnable {
            override fun run() {
                if (activeVoiceSince != session || !controlPending) return
                if (!managedCall() || !isStableVoiceWithoutPendingCommand() ||
                    SystemClock.elapsedRealtime() >= deadline) {
                    controlPending = false
                    return
                }
                val root = rootInActiveWindow
                if (root?.packageName?.toString() == TARGET && isVoiceUiVisible(root)) {
                    controlPending = false
                    action()
                } else mainHandler.postDelayed(this, 200L)
            }
        })
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        MonitorLog.add(this, "ACCESSIBILITY_CONNECTED")
        registerAudioSessionDiagnostics()
        hideRestoreNotification() // Clear a stale panel notification after service restart.
        browsecRecovery.start()
        if (ExitControl.isStopped(this)) {
            interruptedCall = null
            return
        }
        // Android may rebind Accessibility while the same process and call live on.
        // Never reconstruct a call from saved preferences alone.
        val interrupted = interruptedCall
        interruptedCall = null
        if (interrupted != null && ChatGptBridge.verifiedBackgroundSession(this) &&
            (interrupted.nativeEnd || MainActivity.clockInForeground() ||
                rootInActiveWindow?.packageName?.toString() == TARGET)) {
            pcEnd.begin(KernelWebcam.micBaseline())
            activeVoiceSince = interrupted.startedAt
            voiceWindowId = interrupted.windowId
            volumeWindowId = interrupted.windowId
            recoveryRequest = interrupted.uncertain
            releaseBarrier = interrupted.barrier
            endRecognizerFactory = interrupted.createRecognizer
            knownMicMuted = interrupted.muted
            voiceObserved = interrupted.confirmed
            confirmedInCurrentLaunch = interrupted.confirmed
            chatGptForeground = !MainActivity.clockInForeground()
            nativeEnd = interrupted.nativeEnd
            interrupted.volumeSession.rebind()
            showVoiceEndOverlay(interrupted.volumeSession)
            if (voiceEndOverlay == null) return
            MonitorLog.add(this, "VOICE_PANEL_REBOUND")
            if (interrupted.nativeEnd) {
                requireNotificationEnd("rebound")
                if (otherApp(rootInActiveWindow?.packageName?.toString())) voiceEndOverlay?.visibility = View.GONE
                return
            }
            if (pcRecovery) {
                overlayStatus?.text = "Проверьте завершение"
                return
            }
            if (ChatGptBridge.endRequested(this)) {
                detectVoiceState(bringChatGptForEnd = true)
            } else if (communicationRecording()) {
                startVoiceEndCapture(interrupted.windowId, interrupted.createRecognizer)
            } else {
                requestOverlayProbe("REBIND_AUDIO_LOST")
            }
            return
        }
        // A persisted background flag is NOT evidence that this process has
        // observed an active ChatGPT voice UI. Treat it as an unverified handoff.
        voiceObserved = false
        confirmedInCurrentLaunch = false
        if (ChatGptBridge.recoveryRequired(this)) {
            MonitorLog.add(this, "VOICE_STATE_UNVERIFIED_AFTER_RESTART")
        }
        if (rootInActiveWindow?.packageName?.toString() == TARGET) {
            chatGptForeground = true
            MonitorLog.add(this, "CHATGPT_ALREADY_FOREGROUND")
            sendMicCommand(CassandraListeningService.ACTION_CHATGPT_FOREGROUND)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            if (!ExitControl.isStopped(this)) rememberCallAction(event)
            return
        }
        timedAccessibility("onAccessibilityEvent type=${event?.eventType ?: -1}") {
        event ?: return
        if (ExitControl.isStopped(this)) return
        if (voiceVolume != null && confirmedInCurrentLaunch &&
            (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)) {
            val focused = volumeWindowFocused
            refreshVolumeFocus()
            if (!focused && volumeWindowFocused) updateVoiceVolume()
        }
        val packageName = event.packageName?.toString() ?: return
        // Window-state events for other packages are needed to know when
        // ChatGPT has genuinely left the foreground. Ignore keyboard/SystemUI.
            if (photos?.sending == true && !ChatGptBridge.endRequested(this) &&
                (packageName == TARGET || photos?.ownsPicker(packageName) == true)) {
            photos?.onUiChanged()
            return
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (nativeEnd && (packageName == TARGET || packageName == applicationContext.packageName))
                voiceEndOverlay?.visibility = View.VISIBLE
            if (packageName == TARGET && !chatGptForeground) {
                chatGptForeground = true
                if (ChatGptBridge.voiceLaunchRequested(this)) {
                    // Fallback for launches not initiated by our microphone service.
                    showVoiceEndOverlay()
                    voiceObserved = false
                    confirmedInCurrentLaunch = false
                    leavingVoice = false
                    activeVoiceSince = 0L
                    knownMicMuted = null
                    MonitorLog.add(this, "VOICE_NEW_LAUNCH_RESET")
                }
                MonitorLog.add(this, "CHATGPT_FOREGROUND")
                sendMicCommand(CassandraListeningService.ACTION_CHATGPT_FOREGROUND)
            } else if ((chatGptForeground || nativeEnd) && otherApp(packageName) &&
                rootInActiveWindow?.packageName?.toString() == packageName) {
                chatGptForeground = false
                if (retainUnconfirmedLaunch("background_during_launch") ||
                    retainExit(managedCall(), nativeEnd || reviewingPhoto, panelEnd, transfer != null)) {
                    if (!nativeEnd) requireNotificationEnd("background_during_exit")
                    // Home or another application must remain accessible.
                    voiceEndOverlay?.visibility = View.GONE
                    return
                }
                removeVoiceEndOverlay("chatgpt_background")
                removeProbeCover("chatgpt_background")
                leavingVoice = false
                ChatGptBridge.clearVoiceRequest(this)
                clearProjectLaunch()
                ignoreVoiceAfterProjectTimeout = false
                MonitorLog.add(this, "CHATGPT_BACKGROUND newPackage=$packageName")
                if (ChatGptBridge.backgroundSessionActive(this)) {
                    // The ChatGPT voice connection stays alive in the background.
                    // Never restart our AudioRecord while it owns the microphone.
                    MonitorLog.add(this, "BACKGROUND_VOICE_MIC_STILL_RELEASED")
                } else {
                    voiceObserved = false
                    sendMicCommand(CassandraListeningService.ACTION_CHATGPT_LEFT)
                }
            }
        }
        if (packageName != TARGET) return
            if (transfer != null || waitingForClockResume || pcRecovery || panelEnd ||
                (nativeEnd && voiceEndOverlay != null)) return
        if (projectLaunch != null) {
            scheduleProjectLaunchScan()
            return
        }
        // Detect launch/end/probe states immediately. During a confirmed,
        // command-free Voice session avoid re-reading the ChatGPT node tree on
        // every animated content-change event.
        if (shouldDetectVoiceState(event.eventType)) detectVoiceState()
        // Structural debug snapshots are independent of the removed text probes.
        // Avoid expensive extra scans during a confirmed, stable Voice session.
        if (isStableVoiceWithoutPendingCommand() ||
            ChatGptBridge.voiceLaunchRequested(this) ||
            ChatGptBridge.endRequested(this) ||
            ChatGptBridge.probeRequested(this)) return
        if (!MonitorLog.enabled(this)) return
        val type = AccessibilityEvent.eventTypeToString(event.eventType)
        val now = SystemClock.elapsedRealtime()
        val significant = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
        if (!significant && now - lastCapture < 1500L) return
        lastCapture = now
        val header = "EVENT $type class=${event.className ?: "?"} change=${event.contentChangeTypes}"
        val root = timedAccessibility("event.verbose.rootInActiveWindow") { rootInActiveWindow }
        // Do not collect message text or transcription. This is a structural UI trace.
        val snapshot = if (root == null) "ROOT_UNAVAILABLE" else timedAccessibility("event.verbose.snapshot") { buildString {
            val pending = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            pending.add(root to 0)
            var count = 0
            var actionable = 0
            while (pending.isNotEmpty() && count < 180) {
                val (node, depth) = pending.removeFirst()
                count++
                val id = node.viewIdResourceName?.take(100) ?: ""
                val description = node.contentDescription?.toString()?.take(100) ?: ""
                if (node.isClickable || node.isCheckable || description.isNotBlank() || id.isNotBlank()) {
                    actionable++
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    append("\n").append(" ".repeat(depth.coerceAtMost(12)))
                    append(node.className?.toString()?.substringAfterLast('.') ?: "?")
                    if (id.isNotBlank()) append(" id=").append(id)
                    if (description.isNotBlank()) append(" desc=").append(description.replace('\n', ' '))
                    append(" bounds=").append(rect.toShortString())
                    if (node.isClickable) append(" clickable")
                    if (node.isEnabled) append(" enabled")
                    if (node.isSelected) append(" selected")
                    if (node.isChecked) append(" checked")
                }
                for (i in 0 until node.childCount.coerceAtMost(60)) {
                    node.getChild(i)?.let { pending.add(it to depth + 1) }
                }
            }
            append("\nNODES_SCAN=").append(count).append(" ACTIONABLE=").append(actionable)
            if (pending.isNotEmpty()) append(" TREE_TRUNCATED")
        } }
        if (significant || snapshot != lastSnapshot) {
            MonitorLog.add(this, "$header\n$snapshot")
            lastSnapshot = snapshot
        }
        } // timedAccessibility: onAccessibilityEvent
    }

    // Runtime-only control addresses: no files or SharedPreferences. The static
    // map is empty after Android kills/restarts the application process.
    // We never retain AccessibilityNodeInfo objects: they go stale when the
    // separate ChatGPT process rebuilds its UI.
    private data class ControlAddress(val viewId: String?, val childIndices: IntArray)
    private data class VoiceControls(
        val start: AccessibilityNodeInfo? = null,
        val end: AccessibilityNodeInfo? = null,
        val mic: AccessibilityNodeInfo? = null,
        val muted: Boolean? = null,
        val projectUp: AccessibilityNodeInfo? = null,
        val complete: Boolean = false
    )
    private var lastControlDiscoveryAt = 0L
    private var missingControlObservations = 0
    private var loggedRuntimeCacheHit = false

    private fun controlKind(description: String?): String? = when (description?.trim()) {
        "Начать голосовой разговор" -> "start"
        "Завершить" -> "end"
        "Выключить микрофон", "Включить микрофон" -> "mic"
        else -> null
    }

    private fun clickableProjectControl(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? =
        generateSequence(node) { it.parent }.take(6).firstOrNull {
            it.isClickable && it.isEnabled && it.isVisibleToUser
        }

    private fun advanceProjectVoiceLaunch(root: AccessibilityNodeInfo, launch: ProjectVoiceLaunch) {
        val scanStarted = SystemClock.elapsedRealtime()
        val nodes = ArrayDeque<AccessibilityNodeInfo>()
        nodes.add(root)
        val projectNames = mutableListOf<AccessibilityNodeInfo>()
        val voiceButtons = mutableListOf<AccessibilityNodeInfo>()
        var projects: AccessibilityNodeInfo? = null
        var explore: AccessibilityNodeInfo? = null
        var up: AccessibilityNodeInfo? = null
        var projectList = false
        var projectTabs = false
        var newChat = false
        var projectScroll: AccessibilityNodeInfo? = null
        var voiceEnd = false
        var voiceMic = false
        var micMuted = false
        var connectionIndicator = false
        var scanned = 0
        var childrenTruncated = false
        while (nodes.isNotEmpty() && scanned < 400) {
            scanned++
            val node = nodes.removeFirst()
            if (node.isVisibleToUser) {
                when (node.text?.toString()?.trim()) {
                    VOICE_PROJECT -> projectNames.add(node)
                    "Проекты" -> clickableProjectControl(node)?.let { projects = it }
                    "Чаты", "Источники" -> projectTabs = true
                }
                when (val description = node.contentDescription?.toString()?.trim()) {
                    "Обзор возможностей" -> explore = clickableProjectControl(node)
                    "Перейти на уровень выше" -> up = clickableProjectControl(node)
                    "Новый проект" -> projectList = true
                    "Новый чат" -> newChat = true
                    else -> when (controlKind(description)) {
                        "start" -> voiceButtons.add(node)
                        "end" -> voiceEnd = true
                        "mic" -> {
                            voiceMic = true
                            micMuted = description == "Включить микрофон"
                        }
                    }
                }
                if (projectScroll == null && node.isScrollable &&
                    node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)) {
                    projectScroll = node
                }
                if (isConnecting(node)) connectionIndicator = true
            }
            val childCount = node.childCount
            if (childCount > 60) childrenTruncated = true
            for (index in 0 until childCount.coerceAtMost(60)) {
                val child = node.getChild(index)
                if (child == null) childrenTruncated = true
                else nodes.add(child)
            }
        }

        val projectName = projectNames.singleOrNull()
        val projectVoice = if (!projectList && projectTabs && newChat && projectName != null &&
            clickableProjectControl(projectName) == null) {
            val titleBounds = Rect().also(projectName::getBoundsInScreen)
            voiceButtons.singleOrNull { button ->
                val voiceBounds = Rect().also(button::getBoundsInScreen)
                titleBounds.top < voiceBounds.bottom && voiceBounds.top < titleBounds.bottom
            }
        } else {
            null
        }
        val projectVoiceAction = clickableProjectControl(projectVoice)
        val button = projectVoiceAction?.let {
            ProjectVoiceButton(it.windowId, Rect().also(it::getBoundsInScreen))
        }
        val finishedScan = nodes.isEmpty() && !childrenTruncated
        val now = SystemClock.elapsedRealtime()
        MonitorLog.add(this, "VOICE_START_SCAN nodes=$scanned durationMs=${now - scanStarted} " +
            "complete=$finishedScan connecting=$connectionIndicator muted=$micMuted button=${button != null} end=$voiceEnd mic=$voiceMic")
        if (now >= launch.deadlineMs || !ChatGptBridge.voiceLaunchRequested(this)) return

        val acceptedButton = launch.acceptedButton
        if (acceptedButton != null) {
            if (finishedScan && voiceEnd && voiceMic && voiceButtons.isEmpty()) {
                launch.retryBlocked = true
                val elapsed = now - launch.acceptedAt
                val recording = communicationRecording()
                clearProjectLaunch()
                knownMicMuted = micMuted
                MonitorLog.add(this, "VOICE_READY_CHECK recording=$recording muted=$micMuted " +
                    "connecting=$connectionIndicator sinceClickMs=$elapsed")
                confirmVoiceActive(root.windowId)
                startVoiceEndCapture(root.windowId, launch.createEndRecognizer)
                return
            }
            if (button != acceptedButton || voiceEnd || voiceMic || connectionIndicator || !finishedScan) {
                launch.retryBlocked = true
            }
            if (launch.retryBlocked || launch.retried || now - launch.acceptedAt < 1_500L) return
            launch.sameButtonScans++
            if (launch.sameButtonScans < 2 || projectVoiceAction == null) return
            if (recordingPresent() != false) {
                launch.retryBlocked = true
                return
            }
            if (!KernelWebcam.mayLaunch(launch.standby)) return
            launch.retried = true
            val clicked = projectVoiceAction.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            MonitorLog.add(this, "VOICE_PROJECT_ROUTE step=start_voice_retry success=$clicked " +
                "atMs=${SystemClock.elapsedRealtime()}")
            return
        }
        // A voice surface from an earlier session is not this attempt's result.
        if (voiceEnd || voiceMic) return
        if (button != null) {
            if (!launch.buttonLogged) {
                launch.buttonLogged = true
                MonitorLog.add(this, "VOICE_LAUNCH_METRIC phase=button_verified atMs=$now")
            }
            if (!finishedScan || connectionIndicator ||
                !launch.pacing.allow("start_voice", now)) return
            watchCallNotification(true)
            if (cancelForPc(launch)) return
            val clicked = projectVoiceAction.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val clickedAt = SystemClock.elapsedRealtime()
            if (clicked) {
                launch.acceptedButton = button
                launch.acceptedAt = clickedAt
                launch.waitingForAudio = true
            }
            MonitorLog.add(this, "VOICE_PROJECT_ROUTE step=start_voice success=$clicked atMs=$clickedAt")
            return
        }
        val (step, action) = when {
            projectVoice != null || (!projectList && launch.rowOpened) -> return
            projectList && projectName != null -> "open_project" to clickableProjectControl(projectName)
            projectList && projectNames.isEmpty() -> "scroll_projects" to projectScroll
            projectList || (projectName != null && projectTabs) -> return
            // Returning from the verified project chat can briefly expose tabs
            // before its heading. Wait for that overview while Up is present.
            launch.returningFromProjectChat && up != null -> return
            projectName != null && up != null -> "back_from_project_chat" to up
            projectTabs && up != null -> "leave_project" to up
            up != null && projects == null && explore == null && finishedScan &&
                voiceButtons.isEmpty() && !connectionIndicator -> "leave_subpage" to up
            projects != null -> "open_projects" to projects
            else -> "open_explore" to explore
        }
        if (action == null || !ChatGptBridge.voiceLaunchRequested(this)) return
        if (!launch.pacing.allow(step, now, finishedScan)) return
        val succeeded = action.performAction(if (step == "scroll_projects") {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        } else {
            AccessibilityNodeInfo.ACTION_CLICK
        })
        if (succeeded) {
            if (step == "open_project") launch.rowOpened = true
            if (step == "back_from_project_chat") launch.returningFromProjectChat = true
        }
        MonitorLog.add(this, "VOICE_PROJECT_ROUTE step=$step success=$succeeded atMs=${SystemClock.elapsedRealtime()}")
    }

    private fun followChildPath(root: AccessibilityNodeInfo, indices: IntArray): AccessibilityNodeInfo? {
        var node: AccessibilityNodeInfo? = root
        for (index in indices) {
            val parent = node ?: return null
            if (index < 0 || index >= parent.childCount) return null
            node = parent.getChild(index) ?: return null
        }
        return node
    }

    private fun cachedControl(root: AccessibilityNodeInfo, kind: String): AccessibilityNodeInfo? {
        val address = runtimeControlAddresses[kind] ?: return null
        val direct = followChildPath(root, address.childIndices)
        if (direct != null && controlKind(direct.contentDescription?.toString()) == kind) {
            return direct
        }
        // A resource view ID, when exposed, survives UI tree rearrangements.
        // This is a narrow platform query, not a recursive walk in our app.
        if (!address.viewId.isNullOrEmpty()) {
            val matches = runCatching { root.findAccessibilityNodeInfosByViewId(address.viewId) }
                .getOrNull()
            val result = matches?.firstOrNull {
                controlKind(it.contentDescription?.toString()) == kind
            }
            if (result != null) return result
        }
        return null
    }

    /**
     * Prefer the one-time discovered addresses. A cold run discovers available
     * controls once for each ChatGPT UI state (normal screen / Voice screen).
     * If a later ChatGPT update invalidates the addresses, do a bounded and
     * throttled recovery scan rather than clicking a different element.
     */
    private fun controlsIn(root: AccessibilityNodeInfo, forceDiscovery: Boolean = false): VoiceControls {
        if (root.packageName?.toString() != TARGET) return VoiceControls()
        // A forced exit check needs the entire tree. Do not follow stale paths first.
        if (!forceDiscovery) {
            val start = cachedControl(root, "start")
            val end = cachedControl(root, "end")
            val mic = cachedControl(root, "mic")
            if (start != null || (end != null && mic != null)) {
                missingControlObservations = 0
                if (!loggedRuntimeCacheHit) {
                    loggedRuntimeCacheHit = true
                    MonitorLog.add(this, "A11Y_CONTROL_CACHE_HIT process_only=true " +
                        "start=${start != null} end=${end != null} mic=${mic != null}")
                }
                return VoiceControls(start, end, mic, when (mic?.contentDescription?.toString()?.trim()) {
                    "Включить микрофон" -> true
                    "Выключить микрофон" -> false
                    else -> null
                })
            }
        }
        // Do not run full scans on every animated Accessibility event.
        // On stable known UI mappings, wait for repeated evidence before a
        // recovery scan; during a cold launch learn the new state promptly.
        missingControlObservations++
        val allKnown = runtimeControlAddresses.keys.containsAll(listOf("start", "end", "mic"))
        if (!forceDiscovery && allKnown && missingControlObservations < 5) return VoiceControls()
        val now = SystemClock.elapsedRealtime()
        if (!forceDiscovery && now - lastControlDiscoveryAt < 700L) return VoiceControls()
        lastControlDiscoveryAt = now
        loggedRuntimeCacheHit = false
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, IntArray>>()
        queue.add(root to intArrayOf())
        var scanned = 0
        var foundStart: AccessibilityNodeInfo? = null
        var foundEnd: AccessibilityNodeInfo? = null
        var foundMic: AccessibilityNodeInfo? = null
        var foundMuted: Boolean? = null
        var projectHeading: AccessibilityNodeInfo? = null
        var projectUp: AccessibilityNodeInfo? = null
        var overview = false
        var ambiguous = false
        val scanStart = SystemClock.uptimeMillis()
        while (queue.isNotEmpty() && scanned++ < 350) {
            val (node, path) = queue.removeFirst()
            val desc = node.contentDescription?.toString()?.trim()
            if (explicitEndClicked && node.isVisibleToUser) {
                when (node.text?.toString()?.trim()) {
                    VOICE_PROJECT -> {
                        if (projectHeading != null) ambiguous = true
                        projectHeading = node
                    }
                    "Чаты", "Источники" -> overview = true
                }
                if (desc == "Перейти на уровень выше") {
                    if (projectUp != null) ambiguous = true
                    projectUp = clickableProjectControl(node)
                }
            }
            val kind = controlKind(desc)
            if (kind != null) {
                val newAddress = ControlAddress(node.viewIdResourceName, path)
                val oldAddress = runtimeControlAddresses[kind]
                runtimeControlAddresses[kind] = newAddress
                if (oldAddress == null || !oldAddress.childIndices.contentEquals(path) ||
                    oldAddress.viewId != newAddress.viewId) {
                    MonitorLog.add(this, "A11Y_CONTROL_DISCOVERED kind=$kind " +
                        "viewId=${newAddress.viewId ?: "none"} depth=${path.size} " +
                        "process_only=true")
                }
                when (kind) {
                    "start" -> foundStart = node
                    "end" -> foundEnd = node
                    "mic" -> {
                        foundMic = node
                        foundMuted = desc == "Включить микрофон"
                    }
                }
            }
            // No need to traverse further if all three labels are present.
            if (foundStart != null && foundEnd != null && foundMic != null) break
            val count = node.childCount
            if (count > 60) ambiguous = true
            for (i in 0 until count.coerceAtMost(60)) {
                val child = node.getChild(i)
                if (child == null) ambiguous = true
                else queue.add(child to (path + i))
            }
        }
        MonitorLog.add(this, "A11Y_CONTROL_DISCOVERY nodes=$scanned " +
            "durationMs=${SystemClock.uptimeMillis() - scanStart} " +
            "foundStart=${foundStart != null} foundEnd=${foundEnd != null} " +
            "foundMic=${foundMic != null}")
        if (foundStart != null || (foundEnd != null && foundMic != null)) {
            missingControlObservations = 0
        }
        // Reuse the End confirmation scan. Only leave a completed project
        // conversation with an unambiguous title and Up in the same header.
        val up = projectUp?.takeIf { control ->
            val heading = projectHeading ?: return@takeIf false
            if (overview || ambiguous || queue.isNotEmpty() || foundMic != null ||
                foundStart == null || !foundStart.isVisibleToUser || !control.isEnabled) return@takeIf false
            val titleRect = Rect().also(heading::getBoundsInScreen)
            val upRect = Rect().also(control::getBoundsInScreen)
            upRect.right <= titleRect.left && titleRect.centerY() in upRect.top..upRect.bottom
        }
        return VoiceControls(foundStart, foundEnd, foundMic, foundMuted, up, queue.isEmpty() && !ambiguous)
    }

    private data class ProbeUi(val rootIsChatGpt: Boolean, val end: Boolean,
                               val mic: Boolean, val start: Boolean) {
        val result: String get() = when {
            rootIsChatGpt && end && mic -> "ACTIVE"
            rootIsChatGpt && start && !end && !mic -> "INACTIVE_UI"
            else -> "UNKNOWN"
        }
    }

    private fun scanProbeUi(): ProbeUi {
        val root = rootInActiveWindow
        if (root?.packageName?.toString() != TARGET) return ProbeUi(false, false, false, false)
        val controls = controlsIn(root)
        return ProbeUi(true, controls.end != null, controls.mic != null, controls.start != null)
    }

    /**
     * Enter the existing clock-resume flow ONLY after positive UI evidence that
     * Voice is no longer present. Never use recording count or silence alone.
     */
    private fun finishVerifiedVoiceSession(source: String) {
        if (waitingForClockResume || ExitControl.isStopped(this)) return
        if (transfer != null || pcRecovery) {
            if (source != "USB" || transfer?.verifying != true || releaseBarrier?.released == false) return
            recoveryRequest = null
            releaseBarrier = null
        }
        nativeEnd = false
        panelEnd = false
        inactiveWindow = null
        ChatGptBridge.clearProbe(this)
        ChatGptBridge.clearEndRequest(this)
        manualInactiveVerificationPending = false
        probeScheduled = false
        explicitEndClicked = false
        autoEndPending = false
        spokenEndPending = false
        stopVoiceEndCapture()
        filterVolumeKeys(false)
        voiceVolume?.stopBoost()
        voiceObserved = false
        confirmedInCurrentLaunch = false
        activeVoiceSince = 0L
        leavingVoice = false
        knownMicMuted = null
        ChatGptBridge.confirmEnded(this, source)
        waitingForClockResume = true
        if (!endButtonPending) endTapAt = SystemClock.elapsedRealtime()
        MonitorLog.add(this, "VOICE_EXIT_VERIFIED source=$source returnToClock=true")
        try {
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
            MonitorLog.add(this, "CLOCK_RETURN_START_DISPATCHED source=$source")
        } catch (e: Exception) {
            MonitorLog.add(this, "CLOCK_RETURN_START_FAILED source=$source " +
                "error=${e.javaClass.simpleName}")
            retryClockReturn()
        }
    }

    private fun retryClockReturn() {
        if (MainActivity.canShowUsbPreview()) return clockResumedAfterVoice(this)
        if (rootInActiveWindow?.packageName?.toString() != TARGET) return
        runCatching {
            startActivity(Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }.onFailure { performGlobalAction(GLOBAL_ACTION_HOME) }
    }

    private fun restoreEndButtonForRetry(reason: String) {
        if (!endButtonPending || waitingForClockResume) return
        if (transfer?.verifying == true) {
            recoveryRequest = transfer?.also { it.requireManualCheck() }
            voiceEndCapture?.stop()
        }
        cancelPcEnd()
        endButtonPending = false
        showTilesForPc = false
        if (KernelWebcam.paired) {
            if (reason != "pc_cancelled") pcEnd.begin(KernelWebcam.micBaseline())
            mainHandler.removeCallbacks(checkPc)
            mainHandler.post(checkPc)
        }
        manualInactiveVerificationPending = false
        explicitEndClicked = false
        autoEndPending = false
        ChatGptBridge.clearEndRequest(this)
        voiceEndButton?.apply {
            isEnabled = true
            background = endBackground(colorEnd)
            text = "✕"
            updateEndTileCountdown()
        }
        refreshVoicePanel()
        if (pcRecovery) overlayStatus?.text = "Проверьте завершение"
        if (voiceObserved && overlayOutputLevel == null) startOverlayOutputMeter()
        MonitorLog.add(this, "VOICE_END_RETRY_READY reason=$reason")
    }

    /** Inactive UI must be observed twice, independently, before resuming Vosk. */
    private fun verifyAlreadyEndedAfterManualClick() {
        if (manualInactiveVerificationPending || waitingForClockResume) return
        manualInactiveVerificationPending = true
        MonitorLog.add(this, "VOICE_END_NO_END_BUTTON verifying_inactive_ui_twice=true")
        mainHandler.postDelayed({
            if (!ChatGptBridge.endRequested(this) || !endButtonPending ||
                waitingForClockResume || ExitControl.isStopped(this)) {
                manualInactiveVerificationPending = false
                return@postDelayed
            }
            val first = scanProbeUi()
            mainHandler.postDelayed({
                manualInactiveVerificationPending = false
                if (!ChatGptBridge.endRequested(this) || !endButtonPending ||
                    waitingForClockResume || ExitControl.isStopped(this)) return@postDelayed
                val second = scanProbeUi()
                MonitorLog.add(this, "VOICE_END_INACTIVE_CHECK first=${first.result} " +
                    "second=${second.result} end=${second.end} mic=${second.mic} start=${second.start}")
                if (first.result == "INACTIVE_UI" && second.result == "INACTIVE_UI") {
                    finishVerifiedVoiceSession("USER_BUTTON_ALREADY_ENDED")
                }
                // Otherwise leave the request running. A bounded watchdog in the
                // button handler will re-enable it if nothing can be verified.
            }, 650L)
        }, 300L)
    }

    /** UI-only state transitions, with no access to message contents or audio. */
    private fun openChatGptForEnd() {
        val intent = packageManager.getLaunchIntentForPackage(TARGET)
        if (intent == null) {
            MonitorLog.add(this, "VOICE_END_FAILED_CHATGPT_NOT_INSTALLED")
            restoreEndButtonForRetry("chatgpt_not_installed")
            return
        }
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            MonitorLog.add(this, "VOICE_END_OPENING_CHATGPT")
            val currentTap = endTapAt
            mainHandler.postDelayed({
                if (endTapAt == currentTap && endButtonPending && !waitingForClockResume &&
                    !ExitControl.isStopped(this) && ChatGptBridge.endRequested(this)) detectVoiceState(forceEndScan = true)
            }, 650L)
        } catch (e: Exception) {
            MonitorLog.add(this, "VOICE_END_OPEN_CHATGPT_FAILED type=${e.javaClass.simpleName}")
            restoreEndButtonForRetry("chatgpt_open_failed")
        }
    }

    private fun detectVoiceState(bringChatGptForEnd: Boolean = false, forceEndScan: Boolean = false) {
        if (transfer != null || waitingForClockResume || pcRecovery || panelEnd ||
            (nativeEnd && voiceEndOverlay != null)) return
        timedAccessibility("detectVoiceState") {
        if (projectLaunch != null && !ChatGptBridge.endRequested(this) &&
            !ChatGptBridge.probeRequested(this)) {
            scheduleProjectLaunchScan()
            return
        }
        val root = timedAccessibility("detect.rootInActiveWindow") { rootInActiveWindow }
        if (root?.packageName?.toString() != TARGET) {
            if (bringChatGptForEnd && ChatGptBridge.endRequested(this)) openChatGptForEnd()
            return
        }
        // The second session can expose different paths. An explicit End must
        // not wait for five cache misses on a screen that may emit no events.
        if (photos?.sending == true && !ChatGptBridge.endRequested(this)) return
        val controls = controlsIn(root, forceDiscovery = bringChatGptForEnd || forceEndScan)
        val launchNode = controls.start
        val endNode = controls.end
        val hasEnd = endNode != null
        val hasMute = controls.mic != null
        val detectedMicMuted = controls.muted
        val voiceNow = hasEnd && hasMute
        if (voiceNow && detectedMicMuted != null && knownMicMuted != detectedMicMuted) {
            knownMicMuted = detectedMicMuted
            refreshVoicePanel()
            MonitorLog.add(this, "VOICE_MIC_STATE muted=$knownMicMuted")
        }
        // UI probe after sustained lack of observable recording. It never clicks
        // End; Vosk resumes only after TWO INACTIVE_UI observations.
        if (ChatGptBridge.probeRequested(this)) {
            if (!probeScheduled) {
                probeScheduled = true
                MonitorLog.add(this, "VOICE_PROBE_FOREGROUND_OBSERVED")
                mainHandler.postDelayed({
                    probeScheduled = false
                    if (!ChatGptBridge.probeRequested(this) || ExitControl.isStopped(this)) return@postDelayed
                    val first = scanProbeUi()
                    MonitorLog.add(this, "VOICE_PROBE_FIRST result=${first.result} " +
                        "end=${first.end} mic=${first.mic} start=${first.start}")
                    // A single momentary ordinary-chat tree during a voice UI
                    // transition must not restart our microphone. Recheck it.
                    mainHandler.postDelayed({
                        if (!ChatGptBridge.probeRequested(this) || ExitControl.isStopped(this))
                            return@postDelayed
                        val second = scanProbeUi()
                        val recovery = ChatGptBridge.recoveryProbeRequested(this)
                        val probeReason = ChatGptBridge.probeReason(this)
                        val autoTimeout = probeReason == "NO_RED_TIMEOUT"
                        val result = if (first.result == "INACTIVE_UI" &&
                            second.result == "INACTIVE_UI") "INACTIVE_UI"
                            else if (second.result == "ACTIVE") "ACTIVE" else "UNKNOWN"
                        val rootIsChatGpt = second.rootIsChatGpt
                        MonitorLog.add(this, "VOICE_PROBE_RESULT result=$result " +
                            "first=${first.result} second=${second.result} " +
                            "rootChatGpt=$rootIsChatGpt end=${second.end} " +
                            "mic=${second.mic} start=${second.start} recovery=$recovery")
                        ChatGptBridge.clearProbe(this)
                        // IMPORTANT: an AUDIO_ZERO probe must NOT navigate to
                        // our clock while ChatGPT Voice is still ACTIVE or UNKNOWN.
                        if (autoTimeout && result == "ACTIVE" &&
                            ChatGptBridge.verifiedBackgroundSession(this)) {
                            MonitorLog.add(this, "VOICE_TIMEOUT_ACTIVE_UI_REQUEST_END")
                            autoEndPending = true
                            pauseVolume()
                            ChatGptBridge.requestEnd(this)
                            mainHandler.postDelayed({
                                if (!ExitControl.isStopped(this) && ChatGptBridge.endRequested(this))
                                    detectVoiceState()
                            }, 150L)
                            return@postDelayed
                        }
                        if (result == "INACTIVE_UI" &&
                            !ChatGptBridge.voiceLaunchRequested(this) &&
                            ChatGptBridge.backgroundSessionActive(this)) {
                            MonitorLog.add(this, if (recovery)
                                "STALE_VOICE_RECOVERY_INACTIVE_UI_CLEAR"
                                else "VOICE_PROBE_INACTIVE_UI_CLEAR")
                            finishVerifiedVoiceSession(if (recovery)
                                "STALE_VOICE_RECOVERY_INACTIVE_UI" else "VOICE_PROBE_INACTIVE_UI")
                            return@postDelayed
                        }
                        if (recovery) {
                            MonitorLog.add(this, "STALE_VOICE_RECOVERY_BLOCKED result=$result")
                        } else {
                            MonitorLog.add(this, "VOICE_PROBE_NO_RESUME result=$result")
                        }
                        returnFromProbe()
                    }, 450L)
                }, 700L)
            }
            return
        }
        // Explicit user request only: bring ChatGPT to foreground and click its
        // own End button. Never infer session end from lack of microphone activity.
        if (ChatGptBridge.endRequested(this)) {
            if (voiceNow) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastEndClick > 2000L) {
                    lastEndClick = now
                    var target = endNode
                    repeat(4) { if (target?.isClickable == false) target = target?.parent }
                    val clicked = target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                    explicitEndClicked = explicitEndClicked || clicked
                    MonitorLog.add(this, "VOICE_END_CLICK success=$clicked")
                    if (clicked) {
                        // ChatGPT may replace its Voice screen without emitting
                        // another Accessibility event. Check explicitly after click.
                        mainHandler.postDelayed({
                            if (ChatGptBridge.endRequested(this) && !waitingForClockResume &&
                                !ExitControl.isStopped(this)) detectVoiceState(forceEndScan = true)
                        }, 650L)
                    }
                }
            } else if (launchNode != null && explicitEndClicked) {
                MonitorLog.add(this, "VOICE_END_UI_CONFIRMED clicked=true " +
                    "sinceTapMs=${SystemClock.elapsedRealtime() - endTapAt}")
                val source = when {
                    autoEndPending -> "AUTO_TIMEOUT"
                    spokenEndPending -> "VOICE_COMMAND"
                    else -> "USER_BUTTON"
                }
                // Return to the project's overview now, so the next call
                // does not need to load the previous conversation first.
                if (confirmedInCurrentLaunch && controls.projectUp != null && !ExitControl.isStopped(this)) {
                    val opened = runCatching {
                        controls.projectUp.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }.getOrDefault(false)
                    MonitorLog.add(this, "VOICE_PROJECT_PREPARE_NEXT upClicked=$opened")
                }
                finishVerifiedVoiceSession(source)
            } else if (launchNode != null) {
                // ChatGPT may have ended on its own BEFORE our End request.
                // Require two independently observed normal-ChatGPT UI scans;
                // no phantom End click or mic handoff on a transient tree.
                verifyAlreadyEndedAfterManualClick()
            }
            // An explicit end request takes precedence over all autostart and
            // automatic voice-state transitions.
            return
        }
        if (voiceNow) {
            if (voiceEndOverlay == null && !ChatGptBridge.backgroundSessionActive(this)) return
            if (waitingForClockResume || ignoreVoiceAfterProjectTimeout ||
                ChatGptBridge.voiceLaunchRequested(this)) return
            confirmVoiceActive(root.windowId)
            return
        }
        // Do not interpret a transient start button during initial Voice startup
        // as the end of a completed voice session.
        if (confirmedInCurrentLaunch && voiceObserved && launchNode != null && !leavingVoice &&
            !ChatGptBridge.voiceLaunchRequested(this) &&
            SystemClock.elapsedRealtime() - activeVoiceSince >= 1500L) {
            // Wait for a second stable scan; a single transient tree is not enough.
            leavingVoice = true
            pauseVolume()
            mainHandler.postDelayed({
                if (!leavingVoice) return@postDelayed
                leavingVoice = false
                if (ExitControl.isStopped(this) || !chatGptForeground) return@postDelayed
                val freshRoot = rootInActiveWindow ?: return@postDelayed
                if (freshRoot.packageName?.toString() != TARGET) return@postDelayed
                if (panelEnd || nativeEnd || transfer != null || photos?.sending == true) return@postDelayed
                val freshControls = controlsIn(freshRoot, forceDiscovery = true)
                if (confirmedInCurrentLaunch &&
                    !ChatGptBridge.voiceLaunchRequested(this) &&
                    inactive(freshControls)) {
                    finishVerifiedVoiceSession("CHATGPT_UI_FINISHED")
                }
            }, 800L)
        }
        } // timedAccessibility: detectVoiceState
    }

    private fun communicationRecording(): Boolean = runCatching {
        getSystemService(AudioManager::class.java).activeRecordingConfigurations.any {
            it.clientAudioSource == android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION &&
                (Build.VERSION.SDK_INT < 29 || !it.isClientSilenced)
        }
    }.getOrDefault(false)

    private fun isConnecting(node: AccessibilityNodeInfo): Boolean =
        node.className?.toString() == "android.widget.ProgressBar" ||
            node.text?.toString()?.trim()?.startsWith("Подключение") == true ||
            node.contentDescription?.toString()?.trim()?.startsWith("Подключение") == true

    private fun confirmVoiceActive(windowId: Int) {
        volumeWindowId = windowId
        refreshVolumeFocus()
        if (!voiceObserved) {
            // The project screen may also contain a control named "Завершить".
            // Relearn controls on the live Voice surface for each new session.
            runtimeControlAddresses.clear()
            lastControlDiscoveryAt = 0L
            missingControlObservations = 0
            PlaybackOutputLevel.resetForNewVoiceSession()
            MonitorLog.add(this, "VOICE_ACTIVE_CONFIRMED atMs=${SystemClock.elapsedRealtime()}")
        }
        voiceObserved = true
        confirmedInCurrentLaunch = true
        voiceLaunchTimeoutGeneration.incrementAndGet()
        leavingVoice = false
        ChatGptBridge.clearVoiceRequest(this)
        // Keep the panel across the return to Linda.
        if (activeVoiceSince == 0L) activeVoiceSince = SystemClock.elapsedRealtime()
        if (!ChatGptBridge.backgroundSessionActive(this)) {
            ChatGptBridge.setBackgroundSession(this, true)
            missingAudioSince = 0L
            nextCheckAt = 0L
            nextReturnAt = 0L
        }
        updateVoiceVolume()
        refreshVoicePanel()
        revealVoiceTiles()
        // Check public playback/routing information after verified Voice start.
        if (overlayOutputLevel == null) logPlaybackRouting("voice_confirmed")
        startOverlayOutputMeter()
    }

    private data class InterruptedCall(
        val startedAt: Long, val muted: Boolean?, val windowId: Int,
        val confirmed: Boolean,
        val nativeEnd: Boolean,
        val uncertain: UsbVoiceTransfer?, val barrier: ChatGptVoiceEndCapture?,
        val volumeSession: VoiceVolumeSession,
        val createRecognizer: () -> org.vosk.Recognizer?
    )
    private var voiceWindowId = -1
    private var endRecognizerFactory: (() -> org.vosk.Recognizer?)? = null

    private fun startVoiceEndCapture(windowId: Int, createRecognizer: () -> org.vosk.Recognizer?) {
        voiceWindowId = windowId
        endRecognizerFactory = createRecognizer
        // This capture path has been verified on Android 10 with a Jarvis overlay.
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.Q || voiceEndOverlay == null) return
        val startedAt = activeVoiceSince
        val recognizer = runCatching(createRecognizer).getOrNull() ?: return
        voiceEndCapture = ChatGptVoiceEndCapture(this, recognizer) { phraseStart, phraseEnd ->
            val button = voiceEndButton ?: return@ChatGptVoiceEndCapture
            if (activeVoiceSince != startedAt || !managedCall() ||
                leavingVoice || waitingForClockResume || !button.isShown || !button.isEnabled ||
                endButtonPending || !isStableVoiceWithoutPendingCommand()
            ) return@ChatGptVoiceEndCapture
            val root = rootInActiveWindow ?: return@ChatGptVoiceEndCapture
            val onClock = MainActivity.clockInForeground() && root.packageName?.toString() == packageName
            if (!onClock && (root.windowId != windowId || root.packageName?.toString() != TARGET ||
                !isVoiceUiVisible(root))) return@ChatGptVoiceEndCapture
            val output = overlayOutputLevel ?: return@ChatGptVoiceEndCapture
            val playbackBlock = output.commandPlaybackBlock(phraseStart, phraseEnd)
            if (playbackBlock != null) {
                MonitorLog.add(this, "VOICE_END_COMMAND_REJECTED reason=$playbackBlock")
                return@ChatGptVoiceEndCapture
            }
            spokenEndPending = true
            MonitorLog.add(this, "VOICE_END_COMMAND_ACCEPTED")
            button.performClick()
        }.also { it.start() }
    }

    private fun stopVoiceEndCapture() {
        voiceEndCapture?.stop()
        voiceEndCapture = null
    }

    private fun isVoiceUiVisible(root: AccessibilityNodeInfo): Boolean {
        val controls = controlsIn(root)
        return controls.end != null && controls.mic != null
    }

    private fun sendMicCommand(action: String) {
        // The foreground microphone service is already running in our app.
        // Do not create it just because ChatGPT was opened independently.
        if (!CassandraState.serviceActive.value) return
        try {
            startService(Intent(this, CassandraListeningService::class.java).setAction(action))
        } catch (e: Exception) {
            MonitorLog.add(this, "MIC_HANDOFF_FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    override fun onInterrupt() {
        pauseVolume()
        if (transfer != null || panelEnd) requireNotificationEnd("interrupted")
        stopVoiceEndCapture()
        MonitorLog.add(this, "ACCESSIBILITY_INTERRUPTED")
    }

    override fun onDestroy() {
        filterVolumeKeys(false)
        browsecRecovery.stop()
        unregisterAudioSessionDiagnostics()
        voiceLaunchTimeoutGeneration.incrementAndGet()
        if (managedCall() && (confirmedInCurrentLaunch || nativeEnd) && instance === this) {
            interruptedCall = endRecognizerFactory?.let {
                InterruptedCall(activeVoiceSince, knownMicMuted, voiceWindowId, confirmedInCurrentLaunch,
                    nativeEnd || reviewingPhoto || panelEnd || endButtonPending || photos?.sending == true,
                    (recoveryRequest ?: transfer)?.also { it.requireManualCheck() }, releaseBarrier,
                    voiceVolume?.session ?: VoiceVolumeSession(), it)
            }
        }
        removeVoiceEndOverlay("service_destroyed")
        removeProbeCover("service_destroyed")
        if (instance === this) instance = null
        mainHandler.removeCallbacksAndMessages(null)
        transitionScanScheduled = false
        probeScheduled = false
        stopUiWatchdog()
        uiWatchdogThread.quitSafely()
        returnThread.quitSafely()
        super.onDestroy()
    }

    companion object {
        const val TARGET = "com.openai.chatgpt"
        private var interruptedCall: InterruptedCall? = null
        private const val VOICE_PROJECT = "Облако_Голосовые чаты Джарвис"
        // Static lifetime is this app process only (never persisted).
        private val runtimeControlAddresses = mutableMapOf<String, ControlAddress>()
        @Volatile private var instance: ChatGptUiMonitor? = null
        internal fun pcAudioRequested() {
            val service = instance ?: return
            if (service.voiceEndOverlay == null || service.endButtonPending) return
            service.mainHandler.removeCallbacks(service.checkPc)
            service.checkPc.run()
        }

        internal fun tryClockReturn(context: Context): Boolean {
            val service = instance ?: return false
            if (!service.waitingForClockResume && (service.coverView == null ||
                ChatGptBridge.probeRequested(context) || ChatGptBridge.endRequested(context))) return false
            if (MainActivity.canShowUsbPreview()) clockResumedAfterVoice(context)
            return true
        }
        internal fun adjustVoiceVolume(direction: Int, physical: Boolean = false) =
            instance?.updateVoiceVolume(direction, physical = physical) == true
        /** Called by the existing clock Activity after it has resumed. */
        fun clockResumedAfterVoice(context: Context) {
            val service = instance ?: return
            if (service.waitingForClockResume && !MainActivity.canShowUsbPreview()) return
            if (MainActivity.canShowUsbPreview() && !ChatGptBridge.probeRequested(context) &&
                !ChatGptBridge.endRequested(context)) service.removeProbeCover("clock_focused")
            service.chatGptForeground = false
            if (!service.waitingForClockResume) {
                if (service.nativeEnd && ChatGptBridge.verifiedBackgroundSession(context) &&
                    service.screenAvailable() && !ExitControl.isStopped(context)) {
                    service.openVoiceControls()
                    return
                }
                if (!ChatGptBridge.backgroundSessionActive(context) &&
                    !ChatGptBridge.voiceLaunchRequested(context)) {
                    service.sendMicCommand(CassandraListeningService.ACTION_CHATGPT_LEFT)
                }
                return
            }
            val t = service.transfer
            if (t != null && !t.claimReturn(service.waitingForClockResume, MainActivity.canShowUsbPreview())) return
            service.waitingForClockResume = false
            if (service.showTilesForPc) {
                MainActivity.showDashboard()
                service.showTilesForPc = false
            }
            MonitorLog.add(context, "CLOCK_RETURN_RESUMED sinceTapMs=${SystemClock.elapsedRealtime() - service.endTapAt}")
            service.removeVoiceEndOverlay("clock_resumed")
            service.removeProbeCover("clock_resumed")
            val requested = KernelWebcam.liveMicKey()
            if (requested != null && (t == null || requested == t.key) && !ExitControl.isStopped(context) &&
                !ExitControl.micPaused(context) && MainActivity.canShowUsbPreview()) {
                Webcam.poll(context)
                if (Webcam.pcVisible && KernelWebcam.micRequest() == requested.second &&
                    KernelWebcam.liveMicKey() == requested) {
                    MonitorLog.add(context, "USB_RESUME_COMMAND_DISPATCH sinceTapMs=${SystemClock.elapsedRealtime() - service.endTapAt}")
                    service.sendMicCommand(CassandraListeningService.ACTION_CONFIRM_VOICE_ENDED)
                    return
                }
            }
            // Allow the clock to draw before the Vosk recognizer is restarted.
            service.mainHandler.postDelayed({
                MonitorLog.add(context, "VOSK_RESUME_COMMAND_DISPATCH sinceTapMs=${SystemClock.elapsedRealtime() - service.endTapAt}")
                service.sendMicCommand(CassandraListeningService.ACTION_CONFIRM_VOICE_ENDED)
            }, 350L)
        }
        // addView alone does not mean Linda has drawn a frame yet.
        internal fun launchCovered(context: Context, intent: Intent,
                          standby: UsbStandby.Window? = null,
                          createEndRecognizer: (() -> org.vosk.Recognizer?)? = null,
                          onFailure: () -> Unit = {}) {
            val voice = createEndRecognizer != null
            val probe = !voice && ChatGptBridge.probeRequested(context)
            fun failed() {
                MonitorLog.add(context, "CHATGPT_COVERED_LAUNCH_FAILED voice=$voice")
                if (probe) ChatGptBridge.clearProbe(context)
                else if (!voice) ChatGptBridge.clearEndRequest(context)
                onFailure()
            }
            val service = instance ?: return failed()
            service.mainHandler.post {
                fun requested() = instance === service && !ExitControl.isStopped(context) &&
                    (!voice || KernelWebcam.mayLaunch(standby)) &&
                    if (voice) ChatGptBridge.voiceLaunchRequested(context)
                    else if (probe) ChatGptBridge.probeRequested(context) else ChatGptBridge.endRequested(context)
                if (!requested()) return@post failed()
                if (createEndRecognizer != null) {
                    service.startVoiceLaunchTimeout(standby, createEndRecognizer)
                    service.showVoiceEndOverlay()
                } else if (service.voiceEndOverlay == null) service.showProbeCover()
                val panel = service.voiceEndOverlay ?: if (voice) null else service.coverView
                fun dispatch() {
                    if (voice && service.waitingForClockResume) return
                    if (panel != null && panel.isShown && panel.isLaidOut && requested() &&
                        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) {
                        if (voice) service.projectLaunch?.let {
                            it.dispatched = true
                            service.scheduleProjectLaunchScan(it.pacing.minScanIntervalMs)
                        }
                        MonitorLog.add(context, "CHATGPT_COVERED_LAUNCH voice=$voice")
                        return
                    }
                    if (voice && service.voiceEndOverlay === panel) {
                        service.clearProjectLaunch()
                        service.removeVoiceEndOverlay("launch_failed")
                    } else if (!voice) service.removeProbeCover("launch_failed")
                    failed()
                }
                val frames = android.view.Choreographer.getInstance()
                frames.postFrameCallback { frames.postFrameCallback { dispatch() } }
            }
        }
        /**
         * ChatGPT may be foreground without our overlay after returning from Home:
         * don't relaunch ChatGPT or cover it with another black screen.
         * A direct scan is necessary because launching an already-foreground
         * Activity does not guarantee a fresh Accessibility event.
         */
        fun probeVisibleVoiceUi(context: Context): Boolean {
            val service = instance ?: return false
            if (!service.chatGptForeground ||
                ExitControl.isStopped(context)) return false
            service.mainHandler.postDelayed({
                if (!ExitControl.isStopped(service) && service.chatGptForeground &&
                    ChatGptBridge.probeRequested(service)) {
                    MonitorLog.add(service, "VOICE_PROBE_FORCED_FOREGROUND_SCAN")
                    service.detectVoiceState()
                }
            }, 350L)
            return true
        }
    }
}

/** Local, private bounded log. Enable only while collecting a test trace. */
object MonitorLog {
    private const val PREF = "chatgpt_ui_monitor"
    private const val KEY = "capture_enabled"
    private const val MAX_BYTES = 512_000L
    private val lock = Any()
    private val diagnostics = TraceBuffer()
    @Volatile private var generation = 0L
    private val ioThread = android.os.HandlerThread("AngelikaMonitorLogIO").apply { start() }
    private val ioHandler = android.os.Handler(ioThread.looper)

    fun enabled(context: Context): Boolean = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        .getBoolean(KEY, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply()
        add(context, if (enabled) "CAPTURE_STARTED" else "CAPTURE_STOPPED")
    }

    private fun file(context: Context) = File(context.filesDir, "chatgpt_ui_trace.txt")

    fun read(context: Context): String = synchronized(lock) {
        val saved = file(context).takeIf { it.exists() }?.readText().orEmpty()
        val recent = diagnostics.text()
        when {
            recent.isEmpty() -> saved.ifEmpty { "Журнал пока пуст." }
            else -> saved + "\nДиагностика в ОЗУ текущего сеанса\n" + recent
        }
    }

    fun clear(context: Context) = synchronized(lock) {
        generation++
        diagnostics.clear()
        file(context).delete()
        Unit
    }

    fun add(context: Context, message: String) {
        val current = generation
        message.chunked(900).forEachIndexed { i, chunk ->
            Log.d("CassandraChatGptUI", "part=${i + 1} $chunk")
        }
        val appContext = context.applicationContext
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        ioHandler.post {
            synchronized(lock) {
                if (current != generation) return@post
                val line = "[$stamp] $message\n"
                if (!TraceBuffer.persist(message)) {
                    diagnostics.add(line)
                    return@post
                }
                try {
                    val f = file(appContext)
                    if (f.exists() && f.length() > MAX_BYTES) {
                        val tail = f.readText().takeLast(250_000)
                        f.writeText("[earlier log truncated]\n$tail\n")
                    }
                    f.appendText(line)
                } catch (e: Exception) {
                    Log.w("CassandraChatGptUI", "Could not write trace", e)
                }
            }
        }
    }

}

/** Persistent request survives process recreation during the app switch. */
object ChatGptBridge {
    internal const val VOICE_LAUNCH_TIMEOUT_MS = 18_000L
    private const val PREF = "chatgpt_bridge"
    private const val KEY_PENDING = "pending_voice_launch"
    private const val KEY_TIME = "pending_at"
    private const val KEY_BACKGROUND = "background_voice_active"
    private const val KEY_OWNER = "background_owner_process"
    // A process-specific token distinguishes a previous process's guess from
    // state actually established by this running process.
    private val processToken: String = java.util.UUID.randomUUID().toString()
    fun recoveryRequired(context: Context): Boolean {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return p.getBoolean(KEY_BACKGROUND, false) &&
            p.getString(KEY_OWNER, "") != processToken
    }
    private const val KEY_PROBE_REQUESTED = "probe_requested_at"
    private const val KEY_RECOVERY_PROBE = "recovery_probe"
    private const val KEY_PROBE_REASON = "probe_reason"
    fun requestRecoveryProbe(context: Context): Boolean {
        if (!recoveryRequired(context)) return false
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (p.getLong(KEY_PROBE_REQUESTED, 0L) != 0L) return false
        return p.edit().putLong(KEY_PROBE_REQUESTED, System.currentTimeMillis())
            .putBoolean(KEY_RECOVERY_PROBE, true).commit()
    }
    fun recoveryProbeRequested(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_RECOVERY_PROBE, false)
    fun requestProbe(context: Context, reason: String = "AUDIO_ZERO"): Boolean {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (!verifiedBackgroundSession(context) || p.getLong(KEY_PROBE_REQUESTED, 0L) != 0L) return false
        return p.edit().putLong(KEY_PROBE_REQUESTED, System.currentTimeMillis())
            .putString(KEY_PROBE_REASON, reason).commit()
    }
    fun probeReason(context: Context): String =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_PROBE_REASON, "") ?: ""
    fun probeRequested(context: Context): Boolean {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val at = p.getLong(KEY_PROBE_REQUESTED, 0L)
        if (at == 0L) return false
        if (System.currentTimeMillis() - at !in 0L..15000L) {
            clearProbe(context)
            MonitorLog.add(context, "VOICE_PROBE_EXPIRED_NO_UI")
            return false
        }
        return true
    }
    fun clearProbe(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY_PROBE_REQUESTED).remove(KEY_RECOVERY_PROBE)
            .remove(KEY_PROBE_REASON).apply()
    }
    private const val KEY_END_REQUESTED = "end_voice_requested_at"
    fun requestEnd(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putLong(KEY_END_REQUESTED, System.currentTimeMillis()).commit()
        clearVoiceRequest(context)
        MonitorLog.add(context, "VOICE_END_REQUESTED")
    }
    fun endRequested(context: Context): Boolean {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val at = p.getLong(KEY_END_REQUESTED, 0L)
        if (at == 0L) return false
        val age = System.currentTimeMillis() - at
        if (age !in 0..30000L) {
            clearEndRequest(context)
            MonitorLog.add(context, "VOICE_END_REQUEST_EXPIRED")
            return false
        }
        return true
    }
    fun clearEndRequest(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY_END_REQUESTED).apply()
    }
    fun verifiedBackgroundSession(context: Context): Boolean =
        backgroundSessionActive(context) && !recoveryRequired(context)
    fun confirmEnded(context: Context, source: String) {
        // The service also receives ACTION_CONFIRM_VOICE_ENDED; only the FIRST
        // completion in this session produces a log record.
        val wasActive = backgroundSessionActive(context)
        clearEndRequest(context)
        setBackgroundSession(context, false)
        clearVoiceRequest(context)
        if (wasActive) MonitorLog.add(context, "VOICE_END_CONFIRMED source=$source")
    }
    fun confirmEndedByUser(context: Context) = confirmEnded(context, "USER_BUTTON")
    fun backgroundSessionActive(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_BACKGROUND, false)
    fun setBackgroundSession(context: Context, active: Boolean) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_BACKGROUND, active)
            .putString(KEY_OWNER, if (active) processToken else "").commit()
    }
    fun requestVoiceLaunch(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PENDING, true)
            .putLong(KEY_TIME, System.currentTimeMillis()).apply()
    }
    fun voiceLaunchRequested(context: Context): Boolean {
        val pref = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return pref.getBoolean(KEY_PENDING, false) &&
            System.currentTimeMillis() - pref.getLong(KEY_TIME, 0L) in 0..VOICE_LAUNCH_TIMEOUT_MS
    }
    fun clearVoiceRequest(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .remove(KEY_PENDING).remove(KEY_TIME).apply()
    }
}
