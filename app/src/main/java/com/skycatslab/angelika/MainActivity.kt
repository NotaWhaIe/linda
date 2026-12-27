package com.skycatslab.angelika

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.app.TimePickerDialog
import android.provider.Settings
import android.media.AudioManager
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import kotlin.math.roundToInt
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.skycatslab.angelika.ui.theme.AngelikaTheme
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Clock in idle mode, scrolling transcript and events during a Realtime conversation. */
class MainActivity : ComponentActivity() {
    private val usbNotice = UsbNotice()
    private val presence = IdlePresence(this)
    private var accessibilityGranted by mutableStateOf(false)
    private var accessibilityConnected by mutableStateOf(false)
    private var brightnessPermissionGranted by mutableStateOf(false)
    // Voice command is applied only after the user grants WRITE_SETTINGS and returns.
    private var pendingVoiceBrightnessChange: AssistantDeviceLevels.Change? = null
    private var clockResumed by mutableStateOf(false)
    private var settingsOpenedAutomatically = false
    private var recoveryProbeAttempted = false

    companion object {
        // Only the Clock Activity can finish itself. Do not remove a whole task:
        // that could unintentionally close the ChatGPT Activity on some devices.
        private var clockRef: java.lang.ref.WeakReference<MainActivity>? = null
        internal fun clockInForeground() = clockRef?.get()?.clockResumed == true
        internal fun releaseClockCamera() {
            clockRef?.get()?.presence?.stop()
        }
        internal fun canShowUsbPreview(): Boolean {
            val clock = clockRef?.get() ?: return false
            return clock.clockResumed && !clock.isFinishing && !clock.isDestroyed &&
                clock.hasWindowFocus() &&
                clock.getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
                clock.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false
        }
        internal fun restoreClockTask() {
            val clock = clockRef?.get() ?: return
            if (clock.clockResumed || clock.isFinishing || clock.isDestroyed ||
                clock.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked != false ||
                clock.getSystemService(android.os.PowerManager::class.java)?.isInteractive != true) return
            runCatching {
                val manager = clock.getSystemService(android.app.ActivityManager::class.java)
                @Suppress("DEPRECATION")
                manager?.appTasks?.firstOrNull { it.taskInfo?.let { info -> info.id == clock.taskId && info.topActivity == clock.componentName } == true }?.moveToFront()
            }
        }
        @Volatile private var dashboardUntil = 0L

        /** Open the same OS permission page as the Settings tile, from the visible
         * clock Activity. Starting an Activity directly from a background Service
         * is restricted on modern Android versions.
         */
        internal fun requestBrightnessPermissionForVoice(change: AssistantDeviceLevels.Change): Boolean {
            val clock = clockRef?.get() ?: return false
            if (!clock.clockResumed || clock.isFinishing || clock.isDestroyed) return false
            clock.runOnUiThread {
                if (!clock.clockResumed || clock.isFinishing || clock.isDestroyed) {
                    MonitorLog.add(clock, "BRIGHTNESS_VOICE_PERMISSION_UI_SKIPPED reason=clock_not_resumed")
                    return@runOnUiThread
                }
                if (Settings.System.canWrite(clock)) {
                    // Permission may have been granted after the Service checked it.
                    val applied = AssistantDeviceLevels(clock).apply(change)
                    MonitorLog.add(clock, "BRIGHTNESS_VOICE_PERMISSION_ALREADY_GRANTED applied=$applied")
                    CassandraState.status.value = if (applied) "Яркость: ${change.percent}%" else
                        "Не удалось изменить яркость"
                    return@runOnUiThread
                }
                clock.pendingVoiceBrightnessChange = change
                val launched = clock.requestBrightnessPermission()
                if (!launched) clock.pendingVoiceBrightnessChange = null
                MonitorLog.add(clock, "BRIGHTNESS_VOICE_PERMISSION_SETTINGS_REQUESTED " +
                    "launched=$launched target=${change.percent}")
            }
            return true
        }

        fun showActiveAfterFailedVoiceLaunch() = showDashboard()

        fun showDashboard() {
            dashboardUntil = SystemClock.elapsedRealtime() + 30_000L
        }

        fun finishClockForNativeChatGpt() {
            val clock = clockRef?.get() ?: return
            if (!clock.isFinishing && !clock.isDestroyed) {
                clock.finish()
                MonitorLog.add(clock, "VOICE_NATIVE_HANDOFF_CLOCK_FINISHED")
            }
        }
    }

    private val linkedVolume by lazy { LinkedVolume(getSystemService(AudioManager::class.java), this) }
    private var phoneVolumeObserver: android.content.BroadcastReceiver? = null
    private val handledVolumeKeys = mutableSetOf<Int>()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> AudioManager.ADJUST_RAISE
            KeyEvent.KEYCODE_VOLUME_DOWN -> AudioManager.ADJUST_LOWER
            else -> return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_UP && handledVolumeKeys.remove(event.keyCode)) return true
        if (event.action == KeyEvent.ACTION_DOWN && clockResumed && hasWindowFocus()) {
            val handled = ChatGptUiMonitor.adjustVoiceVolume(direction, physical = true) ||
                (!ChatGptBridge.backgroundSessionActive(this) && !ChatGptBridge.voiceLaunchRequested(this) &&
                    runCatching { linkedVolume.idleKey(direction) }.getOrDefault(false))
            if (handled) {
                if (presence.dark) presence.wake()
                handledVolumeKeys.add(event.keyCode)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        phoneVolumeObserver?.let { unregisterReceiver(it) }
        presence.stop()
        if (clockRef?.get() === this) clockRef = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        usbNotice.resume(this)
        clockResumed = true
        runCatching { linkedVolume.observePhone() }
        brightnessPermissionGranted = BrightnessProbeDimmer.canDim(this)
        BrightnessProbeDimmer.restore(this, "CLOCK_RESUMED")
        val pendingBrightness = pendingVoiceBrightnessChange
        if (pendingBrightness != null) {
            pendingVoiceBrightnessChange = null // Never replay automatically a second time.
            if (brightnessPermissionGranted) {
                val applied = AssistantDeviceLevels(this).apply(pendingBrightness)
                CassandraState.status.value = if (applied) "Яркость: ${pendingBrightness.percent}%" else
                    "Не удалось изменить яркость"
                MonitorLog.add(this, "BRIGHTNESS_VOICE_PERMISSION_RETURN granted=true " +
                    "applied=$applied target=${pendingBrightness.percent}")
            } else {
                CassandraState.status.value = "Нужно разрешение на изменение яркости"
                MonitorLog.add(this, "BRIGHTNESS_VOICE_PERMISSION_RETURN granted=false " +
                    "target=${pendingBrightness.percent}")
            }
        }
        if (brightnessPermissionGranted && CassandraState.serviceActive.value) {
            sendServiceAction(CassandraListeningService.ACTION_SYNC_DEVICE_PROFILES)
        }
        refreshAccessibility()
        MonitorLog.add(this, "MAIN_ACTIVITY_RESUMED backgroundVoice=${ChatGptBridge.backgroundSessionActive(this)} " +
            "serviceActive=${CassandraState.serviceActive.value} " +
            "accessibilityGranted=$accessibilityGranted accessibilityConnected=$accessibilityConnected")
        // In the one-button Voice overlay flow, hide the overlay only once
        // these clock screens have resumed. Restart Vosk after the UI handoff.
        if (!ChatGptUiMonitor.tryClockReturn(this)) {
            window.decorView.post { ChatGptUiMonitor.clockResumedAfterVoice(this) }
        }
        startListeningServiceIfNeeded("activity_resume")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) presence.stop()
        if (hasFocus) ChatGptUiMonitor.tryClockReturn(this)
        if (!hasFocus && Webcam.pcReserved && clockResumed) Webcam.pauseMedia()
    }

    override fun onPause() {
        presence.stop()
        usbNotice.pause(this)
        clockResumed = false
        if (!Webcam.pauseForUsb()) {
            Webcam.pauseMedia()
        }
        super.onPause()
    }

    override fun onStop() {
        Webcam.hidden()
        super.onStop()
    }

    private fun refreshAccessibility(): Boolean {
        val granted = AccessibilityGate.isGranted(this)
        val connected = granted && AccessibilityGate.isConnected(this)
        if (granted == accessibilityGranted && connected == accessibilityConnected) return false
        accessibilityGranted = granted
        accessibilityConnected = connected
        MonitorLog.add(this, "ACCESSIBILITY_UI_STATE_CHANGED granted=$granted connected=$connected")
        return true
    }

    private fun startListeningServiceIfNeeded(source: String) {
        if (ExitControl.micPaused(this)) return
        if (!accessibilityGranted || !hasMicrophonePermission() || CassandraState.serviceActive.value) return
        if (ChatGptBridge.recoveryRequired(this)) {
            beginStaleVoiceRecovery(source)
        } else if (!ChatGptBridge.backgroundSessionActive(this)) {
            sendServiceAction(CassandraListeningService.ACTION_START)
        }
    }

    /**
     * An Accessibility grant made by ADB does not resume this Activity.
     * A stale ChatGPT background-session flag must be verified against the real
     * ChatGPT UI before local Vosk can safely take the microphone again.
     */
    private fun beginStaleVoiceRecovery(source: String) {
        if (recoveryProbeAttempted || !hasMicrophonePermission() ||
            CassandraState.serviceActive.value || !AccessibilityGate.isGranted(this) ||
            !AccessibilityGate.isConnected(this) ||
            !ChatGptBridge.recoveryRequired(this)) return

        recoveryProbeAttempted = true
        if (!ChatGptBridge.requestRecoveryProbe(this)) {
            MonitorLog.add(this, "STALE_VOICE_RECOVERY_PROBE_NOT_REQUESTED source=$source")
            CassandraState.status.value = "Проверьте прошлый разговор ChatGPT"
            return
        }
        MonitorLog.add(this, "STALE_VOICE_RECOVERY_PROBE_REQUESTED source=$source")
        val launch = packageManager.getLaunchIntentForPackage(ChatGptUiMonitor.TARGET)
        if (launch == null) {
            ChatGptBridge.clearProbe(this)
            CassandraState.status.value = "ChatGPT недоступен — проверьте разговор вручную"
            MonitorLog.add(this, "STALE_VOICE_RECOVERY_CHATGPT_NOT_FOUND")
            return
        }
        CassandraState.status.value = "Проверяю прошлый разговор ChatGPT…"
        BrightnessProbeDimmer.dim(this, "STARTUP_RECOVERY_PROBE")
        ChatGptUiMonitor.launchCovered(this, launch) {
            BrightnessProbeDimmer.restore(this, "STARTUP_PROBE_LAUNCH_FAILED")
            CassandraState.status.value = "Не удалось проверить ChatGPT"
        }
    }

    private fun requestBrightnessPermission(): Boolean {
        return try {
            startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
            true
        } catch (e: Exception) {
            MonitorLog.add(this, "BRIGHTNESS_PERMISSION_SETTINGS_FAILED ${e.javaClass.simpleName}")
            Toast.makeText(this, "Не удалось открыть настройки яркости", Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (KernelWebcam.paired) {
            DeskPipe.start(cacheDir)
            DeskPanel.start(cacheDir)
        }
        MediaLink.start(this)
        clockRef = java.lang.ref.WeakReference(this)
        phoneVolumeObserver = runCatching {
            LinkedVolume.observe(this) {
                runCatching { linkedVolume.observePhone() }
                LinkedVolume.revision.intValue++
            }
        }.getOrNull()
        // A deliberate user launch re-enables the ChatGPT automation.
        ExitControl.setStopped(this, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        window.navigationBarColor = android.graphics.Color.BLACK

        refreshAccessibility()

        setContent {
            var microphoneAllowed by remember { mutableStateOf(hasMicrophonePermission()) }
            var showSettings by remember { mutableStateOf(false) }
            var showAccessibilityExplanation by remember { mutableStateOf(!accessibilityGranted) }
            var assistantSettings by remember { mutableStateOf(AssistantClockSettingsStore.load(this)) }
            LaunchedEffect(showSettings) {
                while (true) {
                    if (!showSettings) assistantSettings = AssistantClockSettingsStore.load(this@MainActivity)
                    delay(3_000L)
                }
            }
            // A service reconnect does not cause this Activity to resume.
            LaunchedEffect(Unit) {
                while (true) {
                    delay(1_500L)
                    val micAllowedNow = hasMicrophonePermission()
                    if (micAllowedNow != microphoneAllowed) {
                        microphoneAllowed = micAllowedNow
                        MonitorLog.add(this@MainActivity,
                            "MICROPHONE_PERMISSION_UI_CHANGED allowed=$micAllowedNow source=poll")
                    }
                    if (refreshAccessibility() && clockResumed) {
                        startListeningServiceIfNeeded("accessibility_poll")
                    }
                }
            }
            // Elapsed realtime: unaffected by date/time setting changes on the phone.
            val activityCreatedAt = remember { SystemClock.elapsedRealtime() }
            var manualWakeAt by remember { mutableLongStateOf(activityCreatedAt) }
            var nowElapsed by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(Unit) {
                while (true) {
                    nowElapsed = SystemClock.elapsedRealtime()
                    if (clockResumed && !showSettings) Webcam.poll(this@MainActivity)
                    delay(if (KernelWebcam.paired && clockResumed) 250L else 500L)
                }
            }
            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                microphoneAllowed = granted
                if (granted) {
                    refreshAccessibility()
                    startListeningServiceIfNeeded("microphone_permission")
                } else CassandraState.status.value = "Нужно разрешение на микрофон"
            }

            var clockMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(Unit) {
                while (true) {
                    clockMillis = System.currentTimeMillis()
                    delay(60_000L - (clockMillis % 60_000L))
                }
            }

            val alertEventMs = CassandraState.lastAlertEventElapsedMs.longValue
            val alertEventName = CassandraState.lastAlertEventName.value
            LaunchedEffect(alertEventMs) {
                if (alertEventMs > 0L) MonitorLog.add(this@MainActivity,
                    "DASHBOARD_ALERT_RECEIVED event=$alertEventName elapsedMs=$alertEventMs")
            }
            // Ambient Vosk partials must not keep an empty desk lit.
            val detectPerson = assistantSettings.clockPresence &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            val recognizedTextMs = if (detectPerson) CassandraState.lastAddressedElapsedMs.longValue
                else CassandraState.lastRecognizedTextElapsedMs.longValue
            AngelikaTheme(darkTheme = true, dynamicColor = false) {
                if (CassandraState.isTalking.value || CassandraState.showConversationLog.value) {
                    ConversationDebugScreen(
                        active = CassandraState.isTalking.value,
                        assistantName = assistantSettings.displayName,
                        onToggleGuard = {
                            sendServiceAction(CassandraListeningService.ACTION_TOGGLE_MIC_GUARD)
                        },
                        onFinish = {
                            sendServiceAction(CassandraListeningService.ACTION_END_TALK)
                        },
                        onClose = { CassandraState.showConversationLog.value = false },
                        onCopy = { copyLogToClipboard() },
                        onShare = { shareLog() }
                    )
                } else if (showSettings) {
                    AssistantSettingsScreen(
                        current = assistantSettings,
                        canWriteBrightness = brightnessPermissionGranted,
                        onDeleteAlarm = { id ->
                            sendServiceAction(CassandraListeningService.ACTION_DELETE_ALARM,
                                CassandraListeningService.EXTRA_ALARM_ID to id)
                        },
                        onDeleteNote = { id ->
                            sendServiceAction(CassandraListeningService.ACTION_DELETE_NOTE,
                                CassandraListeningService.EXTRA_NOTE_ID to id)
                        },
                        onDeleteReminder = { id ->
                            sendServiceAction(CassandraListeningService.ACTION_DELETE_REMINDER,
                                CassandraListeningService.EXTRA_REMINDER_ID to id)
                        },
                        onRequestBrightnessPermission = { requestBrightnessPermission() },
                        onOpenChatGpt = { openChatGptFromSettings() },
                        onClose = { updated ->
                            // X is the single commit point for every editable setting.
                            if (AssistantClockSettingsStore.save(this, updated)) {
                                val nameChanged = updated.name != assistantSettings.name
                                val day = AssistantDeviceLevels(this).isDayNow(updated)
                                val volumeChanged = updated.volumeFor(day) != assistantSettings.volumeFor(day)
                                assistantSettings = updated
                                showSettings = false
                                if (CassandraState.serviceActive.value) {
                                    sendServiceAction(CassandraListeningService.ACTION_SYNC_DEVICE_PROFILES,
                                        CassandraListeningService.EXTRA_VOLUME_CHANGED to if (volumeChanged) 1L else 0L)
                                }
                                if (nameChanged && CassandraState.serviceActive.value) {
                                    sendServiceAction(CassandraListeningService.ACTION_RELOAD_ASSISTANT_NAME)
                                }
                            } else {
                                Toast.makeText(this, "Не удалось сохранить настройки", Toast.LENGTH_LONG).show()
                            }
                        }
                    )
                } else {
                    // A touch on the visible idle clock returns to the dashboard.
                    // Until permissions are granted, leave the active UI accessible.
                    var expanded by remember { mutableStateOf(false) }
                    val panelItem = DeskPanel.item.value
                    val interrupt = !clockResumed || CassandraState.alarmRinging.value ||
                        CassandraState.reminderVisibleId.longValue >= 0L || Webcam.active.value ||
                        UsbDictation.active.value || CassandraState.jarvisBusy.value
                    LaunchedEffect(interrupt) { if (interrupt) expanded = false }
                    val idleScreen = !expanded && !BuildConfig.USB_VIDEO_TEST && !Webcam.active.value && !UsbDictation.active.value && !CassandraState.alarmRinging.value &&
                        CassandraState.reminderVisibleId.longValue < 0L &&
                        accessibilityConnected && microphoneAllowed &&
                        nowElapsed >= maxOf(dashboardUntil, (panelItem?.received ?: -60_000L) + 60_000L) &&
                        nowElapsed - maxOf(recognizedTextMs, manualWakeAt, alertEventMs) >= 30_000L
                    LaunchedEffect(idleScreen) {
                        MonitorLog.add(this@MainActivity,
                            "DASHBOARD_SCREEN mode=${if (idleScreen) "CLOCK" else "ACTIVE"}" +
                                " alert=$alertEventName alertAgeMs=${if (alertEventMs > 0L) SystemClock.elapsedRealtime() - alertEventMs else -1L}")
                    }
                    var jarvisStarting by remember { mutableStateOf(false) }
                    LaunchedEffect(jarvisStarting) {
                        if (jarvisStarting) {
                            delay(1500)
                            jarvisStarting = false
                        }
                    }
                    val jarvisReady = !Webcam.active.value && microphoneAllowed && accessibilityGranted && accessibilityConnected &&
                        (CassandraState.isListening.value || UsbDictation.ready.value) && !CassandraState.isProcessingCommand.value &&
                        !CassandraState.jarvisBusy.value && !CassandraState.isTalking.value &&
                        !CassandraState.alarmRinging.value
                    val startJarvis: () -> Unit = {
                        if (!jarvisStarting && jarvisReady) {
                            jarvisStarting = true
                            manualWakeAt = SystemClock.elapsedRealtime()
                            sendServiceAction(CassandraListeningService.ACTION_JARVIS)
                        }
                    }
                    // Reserve the same space for navigation on both screens. Showing the
                    // buttons must not resize and remeasure the entire dashboard.
                    DashboardNavigation(window, idleScreen)
                    if (idleScreen) {
                        if (detectPerson && !jarvisStarting) {
                            DisposableEffect(Unit) { onDispose { presence.stop() } }
                            androidx.compose.runtime.SideEffect { if (clockResumed) presence.poll() }
                        }
                        ProximityWake {
                            if (clockResumed) {
                                if (presence.dark) presence.wake() else manualWakeAt = SystemClock.elapsedRealtime()
                            }
                        }
                        if (presence.dark) {
                            // No invisible controls. First touch restores only the clock.
                            Box(Modifier.fillMaxSize().background(Color.Black)
                                .semantics { contentDescription = "Показать часы" }
                                .clickable { presence.wake() })
                        } else FloatingIdleClockScreen(
                            onStartJarvis = if (jarvisReady) startJarvis else null,
                            clockMillis = clockMillis,
                            onShowActive = { manualWakeAt = SystemClock.elapsedRealtime() }
                        )
                    }
                    ClockScreen(
                        visible = !idleScreen,
                        resumed = clockResumed && !idleScreen && !expanded,
                        onOpenPanel = {
                            if (!interrupt) expanded = true
                            else Toast.makeText(this, "Дождитесь освобождения камеры и микрофона", Toast.LENGTH_SHORT).show()
                        },
                        clockMillis = clockMillis,
                        assistantName = assistantSettings.displayName,
                        microphoneAllowed = microphoneAllowed,
                        onRequestMic = { permissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        jarvisReady = jarvisReady,
                        jarvisStarting = jarvisStarting,
                        onStartJarvis = startJarvis,
                        onExit = { exitCompletely() },
                        onCancelTimer = { sendServiceAction(CassandraListeningService.ACTION_CANCEL_TIMER_UI) },
                        onStopAlarm = { sendServiceAction(CassandraListeningService.ACTION_STOP_RINGING_ALARM) },
                        onDismissReminder = { id ->
                            sendServiceAction(CassandraListeningService.ACTION_DISMISS_REMINDER,
                                CassandraListeningService.EXTRA_REMINDER_ID to id)
                        },
                        onDisableMic = { sendServiceAction(CassandraListeningService.ACTION_PAUSE) },
                        onEnableMic = {
                            if (ChatGptBridge.verifiedBackgroundSession(this)) {
                                // Returning Home does not end Voice. Verify the UI before taking the mic.
                                val target = packageManager.getLaunchIntentForPackage(ChatGptUiMonitor.TARGET)
                                if (target != null && AccessibilityGate.isConnected(this) &&
                                    (ChatGptBridge.probeRequested(this) ||
                                        ChatGptBridge.requestProbe(this, "MIC_RESUME"))) {
                                    MonitorLog.add(this, "MIC_RESUME_VERIFY_BACKGROUND_VOICE")
                                    ChatGptUiMonitor.launchCovered(this, target)
                                } else {
                                    CassandraState.status.value = "Не удалось проверить голосовой режим ChatGPT"
                                }
                            } else if (ChatGptBridge.backgroundSessionActive(this)) {
                                ChatGptBridge.confirmEndedByUser(this)
                                sendServiceAction(CassandraListeningService.ACTION_CONFIRM_VOICE_ENDED)
                            } else if (accessibilityGranted) {
                                sendServiceAction(CassandraListeningService.ACTION_START)
                            } else {
                                showAccessibilityExplanation = true
                            }
                        },
                        accessibilityGranted = accessibilityGranted,
                        accessibilityConnected = accessibilityConnected,
                        onOpenAccessibility = { showAccessibilityExplanation = true },
                        onOpenSettings = {
                            Webcam.pauseMedia()
                            showSettings = true
                        }
                    )
                    if (expanded && !interrupt) {
                        ExpandedDeskPanel {
                            expanded = false
                            manualWakeAt = SystemClock.elapsedRealtime()
                        }
                    }
                }
                if (showAccessibilityExplanation && !accessibilityGranted) {
                    AlertDialog(
                        onDismissRequest = { showAccessibilityExplanation = false },
                        title = { Text("Разрешение для управления ChatGPT") },
                        text = {
                            Text(
                                "${assistantSettings.displayName} использует службу специальных возможностей, чтобы " +
                                    "находить кнопки в приложении ChatGPT и запускать или " +
                                    "завершать голосовой разговор. Android предоставит службе " +
                                    "доступ к содержимому интерфейса ChatGPT.\n\n" +
                                    "Нажмите «Открыть настройки», выберите " +
                                    "«${getString(R.string.app_name)}» и включите основной " +
                                    "переключатель. Подтвердите разрешение Android.\n\n" +
                                    "Пункт «Быстрый запуск» включать не нужно."
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                showAccessibilityExplanation = false
                                openAccessibilitySettings()
                            }) { Text("Открыть настройки") }
                        },
                        dismissButton = {
                            TextButton(onClick = { showAccessibilityExplanation = false }) {
                                Text("Позже")
                            }
                        }
                    )
                }
            }
        }
    }

    private fun openChatGptFromSettings() {
        val launch = packageManager.getLaunchIntentForPackage(ChatGptUiMonitor.TARGET)
        if (launch == null) {
            Toast.makeText(this, "Приложение ChatGPT не найдено", Toast.LENGTH_LONG).show()
            return
        }
        try {
            startActivity(launch)
            MonitorLog.add(this, "SETTINGS_OPEN_NATIVE_CHATGPT")
        } catch (error: Exception) {
            MonitorLog.add(this, "SETTINGS_OPEN_NATIVE_CHATGPT_FAILED ${error.javaClass.simpleName}")
            Toast.makeText(this, "Не удалось открыть ChatGPT", Toast.LENGTH_LONG).show()
        }
    }

    private fun requestChatGptVoiceEnd() {
        if (!AccessibilityGate.isGranted(this)) {
            CassandraState.status.value = "Включите Accessibility для завершения ChatGPT"
            openAccessibilitySettings()
            return
        }
        if (!AccessibilityGate.isConnected(this)) {
            CassandraState.status.value = "Служба специальных возможностей подключается"
            return
        }
        ChatGptBridge.requestEnd(this)
        CassandraState.status.value = "Закрываю голосовой режим ChatGPT…"
        val launch = packageManager.getLaunchIntentForPackage(ChatGptUiMonitor.TARGET)
        if (launch == null) {
            MonitorLog.add(this, "VOICE_END_FAILED_CHATGPT_NOT_INSTALLED")
            CassandraState.status.value = "Не найдено приложение ChatGPT"
            ChatGptBridge.clearEndRequest(this)
        } else {
            MonitorLog.add(this, "VOICE_END_OPENING_CHATGPT")
            ChatGptUiMonitor.launchCovered(this, launch)
        }
    }

    private fun exitCompletely() {
        // Stop future Accessibility actions before the microphone service is stopped.
        ExitControl.setStopped(this, true)
        if (CassandraState.serviceActive.value) {
            sendServiceAction(CassandraListeningService.ACTION_STOP_ALL)
        }
        // The foreground service will close AudioRecord, Vosk and any Live client.
        // This closes OUR task, not the separate ChatGPT application.
        finishAndRemoveTask()
    }

    private fun dialogueText(): String = CassandraState.dialogue.joinToString("\n") {
        val who = when (it.kind) {
            DialogueKind.SYSTEM -> "СОБЫТИЕ"
            DialogueKind.USER -> "ВЫ"
            DialogueKind.ASSISTANT -> AssistantClockSettingsStore.load(this).displayName
            DialogueKind.WARNING -> "ВНИМАНИЕ"
            DialogueKind.SOURCE -> "ИСТОЧНИК"
        }
        "${it.timestamp} [$who] ${it.text}${it.url?.let { link -> " — $link" } ?: ""}"
    }

    private fun copyLogToClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Cassandra dialogue", dialogueText()))
        Toast.makeText(this, "Журнал скопирован", Toast.LENGTH_SHORT).show()
    }

    private fun shareLog() {
        val text = dialogueText()
        if (text.isBlank()) {
            Toast.makeText(this, "Пока нет записей журнала", Toast.LENGTH_SHORT).show()
            return
        }
        // Native Android share sheet; user can choose Gmail, a messenger, etc.
        // Nothing leaves the device before the user selects an app and sends it.
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Журнал ${AssistantClockSettingsStore.load(this@MainActivity).displayName}")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        try {
            startActivity(Intent.createChooser(send, "Поделиться журналом"))
        } catch (_: Exception) {
            Toast.makeText(this, "Не найдено приложение для отправки", Toast.LENGTH_LONG).show()
        }
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun sendServiceAction(action: String, extra: Pair<String, Long>? = null) {
        if (action == CassandraListeningService.ACTION_START && !AccessibilityGate.isGranted(this)) {
            CassandraState.status.value = "Accessibility выключена — Vosk не запущен"
            return
        }
        val intent = Intent(this, CassandraListeningService::class.java).setAction(action)
        if (extra != null) intent.putExtra(extra.first, extra.second)
        try {
            if (action == CassandraListeningService.ACTION_START) {
                ContextCompat.startForegroundService(this, intent)
            } else {
                startService(intent)
            }
        } catch (error: Exception) {
            CassandraState.status.value = "Ошибка службы: ${error.message}"
        }
    }
}

@Composable
private fun ConversationDebugScreen(
    active: Boolean,
    assistantName: String,
    onToggleGuard: () -> Unit,
    onFinish: () -> Unit,
    onClose: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit
) {
    // Compact diagnostics: no clocks, no large cards and no automatic jumping
    // while a streaming response grows character by character.
    val allLines = CassandraState.dialogue
    val localContext = LocalContext.current
    var showEvents by remember { mutableStateOf(false) }
    var followTail by remember { mutableStateOf(true) }
    val displayLines = if (showEvents) allLines.toList()
        else allLines.filter { it.kind != DialogueKind.SYSTEM }
    val listState = rememberLazyListState()
    LaunchedEffect(displayLines.size, followTail, showEvents) {
        if (followTail && displayLines.isNotEmpty()) {
            listState.scrollToItem(displayLines.lastIndex)
        }
    }

    // High-contrast neutral buttons; the old Material theme had lavender text
    // which was unreadable against gray backgrounds on the S8.
    val buttonColors = ButtonDefaults.buttonColors(
        containerColor = Color(0xFF223A50),
        contentColor = Color.White,
        disabledContainerColor = Color(0xFF1B2530),
        disabledContentColor = Color(0xFF95A6B7)
    )
    Column(
        modifier = Modifier.fillMaxSize()
            .background(Color(0xFF070C12))
            .padding(start = 9.dp, end = 9.dp, top = 4.dp, bottom = 4.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).background(
                if (active) Color(0xFF63D997) else Color.Gray, CircleShape))
            Spacer(Modifier.width(6.dp))
            Text("$assistantName · ДИАЛОГ", color = Color(0xFFE4EDF7),
                fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(8.dp))
            Text(
                if (active) CassandraState.voiceStatus.value else "Разговор завершён",
                modifier = Modifier.weight(1f), color = Color(0xFFB7C7D8),
                fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                if (CassandraState.micGuardEnabled.value) "ЭХО: ЗАЩИТА"
                else "МИКРОФОН: ОТКРЫТ",
                color = if (CassandraState.micGuardEnabled.value)
                    Color(0xFFEFD08B) else Color(0xFF85DBAA),
                fontSize = 10.sp, fontWeight = FontWeight.Bold
            )
        }
        Text(
            "АКТИВАЦИЯ: «${CassandraState.wakeTriggeredPhrase.value}» " +
                "(${CassandraState.wakeTriggerSource.value})",
            color = Color(0xFF79D5F4), fontSize = 11.sp,
            maxLines = 3, overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(3.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            items(displayLines, key = { it.id }) { entry ->
                val color = when (entry.kind) {
                    DialogueKind.USER -> Color(0xFF9CE7B8)
                    DialogueKind.ASSISTANT -> Color(0xFFE2EBF7)
                    DialogueKind.WARNING -> Color(0xFFFFBA87)
                    DialogueKind.SYSTEM -> Color(0xFF91A5BB)
                    DialogueKind.SOURCE -> Color(0xFF76BDFC)
                }
                val label = when (entry.kind) {
                    DialogueKind.USER -> "ВЫ"
                    DialogueKind.ASSISTANT -> "КАСС."
                    DialogueKind.WARNING -> "ОШИБКА"
                    DialogueKind.SYSTEM -> "СИСТ."
                    DialogueKind.SOURCE -> "ССЫЛКА"
                }
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    Text(entry.timestamp, modifier = Modifier.width(58.dp),
                        color = Color(0xFF8799AD), fontSize = 10.sp,
                        lineHeight = 13.sp, fontFamily = FontFamily.Monospace)
                    Text(label, modifier = Modifier.width(55.dp),
                        color = color, fontSize = 10.sp,
                        lineHeight = 13.sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = entry.text,
                        modifier = Modifier.weight(1f).then(
                            if (entry.kind == DialogueKind.SOURCE && entry.url != null)
                                Modifier.clickable {
                                    runCatching { localContext.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(entry.url))
                                    ) }
                                }
                            else Modifier
                        ),
                        color = color,
                        fontSize = 12.sp,
                        lineHeight = 14.sp
                    )
                }
            }
        }
        Spacer(Modifier.height(3.dp))
        Row(modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            @Composable
            fun SmallButton(title: String, onClick: () -> Unit) {
                Button(
                    onClick = onClick,
                    colors = buttonColors,
                    modifier = Modifier.height(32.dp),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(5.dp),
                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 0.dp)
                ) {
                    Text(title, fontSize = 11.sp, maxLines = 1, color = Color.White)
                }
            }
            SmallButton(if (showEvents) "Скрыть события" else "События") {
                showEvents = !showEvents
            }
            SmallButton(if (followTail) "Пауза ленты" else "Вниз") {
                followTail = !followTail
            }
            SmallButton("Копировать", onCopy)
            SmallButton("Отправить", onShare)
            if (active) {
                SmallButton(
                    if (CassandraState.micGuardEnabled.value) "Разрешить прерывать" else "Эхо-защита",
                    onToggleGuard
                )
            }
            Spacer(Modifier.weight(1f))
            if (active) {
                SmallButton("Завершить", onFinish)
            } else {
                SmallButton("К часам", onClose)
            }
        }
    }
}

/** Palette and tile geometry match ChatGptUiMonitor's working flat overlay. */
private object ClockTiles {
    val Back = Color(0xFF060C14)
    val Header = Color(0xFF152737)       // colorHeader = rgb(21, 39, 55)
    val Clock = Color(0xFF0F4C6D)        // colorClock = rgb(15, 76, 109)
    // Distinct, restrained backgrounds for the eight dashboard tiles.
    val Timer = Color(0xFF14585D)       // deep teal
    val Camera = Color(0xFF343F75)   // indigo
    val Alarms = Color(0xFF513760)      // muted violet
    val Notes = Color(0xFF594527)       // bronze
    val Reminders = Color(0xFF235443)   // forest green
    val Meter = Color(0xFF112A3B)        // colorMeter = rgb(17, 42, 59)
    val Status = Color(0xFF2D234C)       // colorSession = rgb(45, 35, 76)
    val Mic = Color(0xFF194E37)          // active microphone background
    val Settings = Color(0xFF334B64)     // slate blue
    val Alert = Color(0xFF941D2E)        // colorEnd = rgb(148, 29, 46)
    val Muted = Color(0xFF622D38)      // inactive microphone background
    val Text = Color.White
    val Hint = Color(0xFFBBD9ED)
    val Active = Color(0xFF43E7A0)
}

@Composable
private fun FlatTile(
    modifier: Modifier = Modifier,
    color: Color,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .background(color)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        content = content
    )
}

/** Each tile shares exactly the same large numeric font and footer hierarchy. */
@Composable
private fun DashboardStatusTile(
    symbol: String,
    heading: String,
    primary: String,
    detail: String,
    modifier: Modifier,
    color: Color,
    onClick: (() -> Unit)? = null,
    extra: String? = null,
    onClose: (() -> Unit)? = null,
    primaryColor: Color = Color.White
) {
    FlatTile(modifier = modifier, color = color, onClick = onClick) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val compact = maxWidth < 125.dp || maxHeight < 115.dp
            val numericSize = minOf(if (compact) 30f else 46f, (maxWidth.value - 8f) / 3.35f).coerceAtLeast(22f)
            Row(Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = if (compact) 2.dp else 9.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(symbol, color = ClockTiles.Hint, fontSize = 14.sp, maxLines = 1)
                Spacer(Modifier.width(5.dp))
                Text(heading, color = ClockTiles.Hint, fontSize = 11.sp,
                    maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
            Text(primary, color = primaryColor, fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Light, fontSize = numericSize.sp,
                maxLines = 1, softWrap = false,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 2.dp))
            Text(extra ?: detail, color = ClockTiles.Hint, fontSize = if (compact) 11.sp else 12.sp,
                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.BottomCenter)
                    .padding(horizontal = 5.dp, vertical = if (compact) 2.dp else 9.dp))
            if (onClose != null) {
                // Independent close target: the main tile remains clickable.
                Box(Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 4.dp)
                    .size(25.dp).background(Color(0xFFCF2939), CircleShape)
                    .clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                    Text("×", color = Color.White, fontSize = 21.sp,
                        fontWeight = FontWeight.Bold, lineHeight = 22.sp)
                }
            }
        }
    }
}

// Shared by the dashboard and the voice overlay.
internal object JarvisLayout {
    const val cameraFooter = 25
    const val diameter = 90
    const val meterWidth = 46
    const val headerHeight = 58
    const val footerHeight = 45
    const val gap = 3
}

@Composable
private fun JarvisButton(ready: Boolean, starting: Boolean, onStart: () -> Unit,
                         diameter: Float = JarvisLayout.diameter.toFloat(), passThrough: Boolean = false) {
    val brightness = if (starting) {
        val transition = rememberInfiniteTransition(label = "Jarvis")
        transition.animateFloat(1f, 0.55f,
            infiniteRepeatable(tween(320), RepeatMode.Reverse), label = "Pulse").value
    } else 1f
    val enabled = ready && !starting
    val green = if (ready || starting) Color(0xFF009E60) else Color(0xFF35564C)
    Box(
        Modifier.size(diameter.dp).clip(CircleShape)
            .background(green.copy(alpha = brightness))
            .border(2.dp, Color.White.copy(alpha = 0.32f), CircleShape)
            .then(if (!enabled && passThrough) Modifier else Modifier
                .semantics { contentDescription = "Запустить Джарвиса" }
                .clickable(enabled = enabled, role = Role.Button, onClick = onStart)),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size((diameter * 44f / JarvisLayout.diameter).dp)) {
            val u = size.minDimension / 24f
            val ink = Color.White.copy(alpha = if (ready || starting) 1f else 0.55f)
            drawRoundRect(ink, Offset(8.5f*u, 2*u), Size(7*u, 12*u), CornerRadius(3.5f*u))
            drawArc(ink, 0f, 180f, false, Offset(5*u, 4*u), Size(14*u, 14*u),
                style = Stroke(2*u, cap = StrokeCap.Round))
            drawLine(ink, Offset(12*u, 18*u), Offset(12*u, 22*u), 2*u)
            drawLine(ink, Offset(9*u, 22*u), Offset(15*u, 22*u), 2*u, StrokeCap.Round)
        }
    }
}

// MIUI 12 reports zero for Compose navigationBarsIgnoringVisibility in landscape.
@Suppress("DEPRECATION")
@Composable
private fun navigationLeft(): androidx.compose.ui.unit.Dp {
    val view = androidx.compose.ui.platform.LocalView.current
    return with(LocalDensity.current) { (view.rootWindowInsets?.stableInsetLeft ?: 0).toDp() }
}

@Suppress("DEPRECATION")
@Composable
private fun DashboardNavigation(window: android.view.Window, idle: Boolean) {
    val decor = window.decorView
    val original = remember(decor) { decor.systemUiVisibility }
    DisposableEffect(decor) { onDispose { decor.systemUiVisibility = original } }
    androidx.compose.runtime.SideEffect {
        val layout = original or android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        val flags = if (idle) layout or android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY else layout
        if (decor.systemUiVisibility != flags) decor.systemUiVisibility = flags
    }
}

@Composable
private fun ClockScreen(
    visible: Boolean,
    resumed: Boolean,
    onOpenPanel: () -> Unit,
    clockMillis: Long,
    assistantName: String,
    microphoneAllowed: Boolean,
    onRequestMic: () -> Unit,
    jarvisReady: Boolean,
    jarvisStarting: Boolean,
    onStartJarvis: () -> Unit,
    onDisableMic: () -> Unit,
    onEnableMic: () -> Unit,
    onExit: () -> Unit,
    onDismissReminder: (Long) -> Unit,
    onCancelTimer: () -> Unit,
    onStopAlarm: () -> Unit,
    accessibilityGranted: Boolean,
    accessibilityConnected: Boolean,
    onOpenAccessibility: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val time = remember(clockMillis / 60000L) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(clockMillis))
    }
    val context = LocalContext.current
    var usbMenu by remember(visible) { mutableStateOf(false) }
    if (usbMenu && resumed) {
        AlertDialog(
            onDismissRequest = { usbMenu = false },
            title = { Text("Веб-камера USB") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (KernelWebcam.paired) {
                        TextButton(onClick = { usbMenu = false; KernelWebcam.retry(false) }) {
                            Text("Подключить с Jarvis")
                        }
                    }
                    if (KernelWebcam.paired) {
                        TextButton(onClick = { usbMenu = false; Webcam.startGuest(context) }) {
                            Text("Камера и микрофон по запросу ПК · без ADB")
                        }
                    }
                    Text("В режимах ниже ADB и Jarvis отключатся.")
                    if (!BuildConfig.USB_VIDEO_TEST) {
                        TextButton(onClick = { usbMenu = false; Webcam.startLocal(context, LocalUsb.CALL, false) }) {
                            Text("Фронтальная со звуком")
                        }
                        TextButton(onClick = { usbMenu = false; Webcam.startLocal(context, LocalUsb.CALL, true) }) {
                            Text("Задняя со звуком")
                        }
                    }
                    if (BuildConfig.USB_VIDEO_TEST) {
                        TextButton(onClick = { usbMenu = false; Webcam.startLocal(context, LocalUsb.VIDEO, false) }) {
                            Text("Тест фронтальной без звука")
                        }
                    }
                    TextButton(onClick = { usbMenu = false; Webcam.startLocal(context, LocalUsb.VIDEO, true) }) {
                        Text("Тест задней без звука · 90 с")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { usbMenu = false }) { Text("Отмена") } }
        )
    }
    val isListening = CassandraState.isListening.value || UsbDictation.ready.value
    val isProcessing = isListening && CassandraState.isProcessingCommand.value
    // On the active screen the microphone and settings tiles are always visible.
    val recognized = if (visible) CassandraState.wakeVoskHypothesis.value.ifBlank { "—" } else "—"
    // Label describes the actual state, not the action performed by tapping.
    val micTitle = if (UsbDictation.ready.value) "Готов для ПК" else if (isListening) "Включён" else "Выключен"
    val permissionsMissing = !accessibilityGranted || !microphoneAllowed
    var permissionBlinkOn by remember { mutableStateOf(true) }
    LaunchedEffect(permissionsMissing) {
        permissionBlinkOn = true
        while (permissionsMissing) {
            delay(650L)
            permissionBlinkOn = !permissionBlinkOn
        }
    }

    val gap = JarvisLayout.gap.dp  // Identical to the working overlay grid.
    // Keep the grid measured, but never place hidden controls or host a hidden inbox.
    val panel = Modifier.fillMaxSize().layout { measurable, constraints ->
        val grid = measurable.measure(constraints)
        layout(grid.width, grid.height) { if (visible) grid.place(0, 0) }
    }
    Column(
        modifier = panel.then(if (visible) Modifier else Modifier.clearAndSetSemantics { })
            .padding(start = navigationLeft()).background(ClockTiles.Back).padding(gap),
        verticalArrangement = Arrangement.spacedBy(gap)
    ) {
        // Full-width header: the status dot replaces the old purple Vosk tile.
        Row(
            modifier = Modifier.fillMaxWidth().height(JarvisLayout.headerHeight.dp),
            horizontalArrangement = Arrangement.spacedBy(gap)
        ) {
            FlatTile(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                color = ClockTiles.Header
            ) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(start = 2.dp, end = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FlatTile(
                        modifier = Modifier.size(48.dp).semantics {
                            contentDescription = if (accessibilityGranted) "Настройки" else "Разрешить доступ"
                        },
                        color = if (accessibilityGranted) ClockTiles.Header
                            else if (permissionBlinkOn) ClockTiles.Alert else Color(0xFF5E1425),
                        onClick = if (accessibilityGranted) onOpenSettings else onOpenAccessibility
                    ) {
                        Text(if (accessibilityGranted) "⚙︎" else "!", Modifier.align(Alignment.Center),
                            color = ClockTiles.Text, fontSize = 26.sp)
                    }
                    Text(
                        time, color = ClockTiles.Text, fontFamily = FontFamily.Monospace,
                        fontSize = 32.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                    val remaining = CassandraState.timerRemainingSeconds.longValue
                    if (remaining >= 0L) {
                        Text("⌛ " + AssistantTimerDuration.countdown(remaining), color = ClockTiles.Text,
                            fontSize = 16.sp, modifier = Modifier.padding(start = 16.dp))
                        Text("×", color = Color(0xFFFFC37E), fontSize = 24.sp,
                            modifier = Modifier.semantics { contentDescription = "Отменить таймер" }
                                .clickable(onClick = onCancelTimer).padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                    Spacer(Modifier.weight(1f))
                    val panelContext = LocalContext.current
                    Text("Todoist", color = Color(0xFFAFE4FF), fontSize = 15.sp,
                        modifier = Modifier.clickable {
                            panelContext.startActivity(Intent(panelContext, TodoistSetup::class.java))
                        }.padding(10.dp))
                    val statusLabel = when {
                        !accessibilityGranted -> "● Нужен доступ"
                        !microphoneAllowed -> "● Нет микрофона"
                        !accessibilityConnected -> "● Подключение службы"
                        UsbDictation.active.value -> "● Микрофон занят ПК"
                        UsbDictation.ready.value -> "● ПК · Слушаю имя"
                        isProcessing -> "● ${assistantName} думает"
                        isListening -> "● ${assistantName} слушает команды"
                        else -> "● Пауза"
                    }
                    Text(
                        statusLabel,
                        color = when {
                            permissionsMissing || !accessibilityConnected -> Color(0xFFFFC37E)
                            isProcessing -> Color(0xFFEAB308)
                            isListening -> ClockTiles.Active
                            else -> Color(0xFFB7C7D8)
                        },
                        fontSize = 15.sp, maxLines = 1, softWrap = false
                    )
                }
            }
            FlatTile(
                modifier = Modifier.width(58.dp).fillMaxHeight(),
                color = ClockTiles.Header, onClick = onExit
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("×", color = Color.White, fontSize = 34.sp)
                }
            }
        }

        // Only the two meter composables read this state. Do not refresh the preview on audio ticks.
        val usbDb = if (resumed && Webcam.active.value && KernelWebcam.selected && !Webcam.videoOnly) {
            produceState<Int?>(initialValue = null) {
                while (true) {
                    value = KernelWebcam.usbMicDb()
                    delay(80L)
                }
            }
        } else null
        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(gap)
        ) {
            FlatTile(modifier = Modifier.width(JarvisLayout.meterWidth.dp).fillMaxHeight(), color = ClockTiles.Meter) {
                if (visible) MicInputMeter(Modifier.fillMaxSize(), usbDb)
            }
            val alarmRevision = CassandraState.alarmRevision.intValue
            val alarms = remember(alarmRevision, clockMillis / 60000L) {
                AssistantAlarmStore.load(context)
            }
            val nearestAlarm = remember(alarms, clockMillis / 60000L) {
                alarms.mapNotNull { a -> a.nextMs(clockMillis)?.let { a to it } }
                    .minByOrNull { it.second }
            }
            val alarmTime = nearestAlarm?.second?.let {
                SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(it))
            } ?: "--:--"
            val nextAlarmText = if (CassandraState.alarmRinging.value)
                "Звонит · нажми для остановки"
            else if (nearestAlarm != null) "Следующий: $alarmTime" else "Следующий: —"
            BoxWithConstraints(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                val density = LocalDensity.current
                val side = (maxWidth - JarvisLayout.diameter.dp - gap * 4) / 2
                val controls = JarvisLayout.cameraFooter.dp
                // Each unit contributes four physical pixels across and three down.
                val units = with(density) {
                    minOf((side - gap - 108.dp).roundToPx() / 4,
                        (maxHeight - gap - controls - 100.dp).roundToPx() / 3)
                        .coerceAtLeast(1)
                }
                val cameraWidth = with(density) { (units * 4).toDp() }
                val topHeight = controls + with(density) { (units * 3).toDp() }
                // Retain only the empty host on the clock, never its tasks or network worker.
                androidx.compose.ui.viewinterop.AndroidView(
                    modifier = Modifier.align(Alignment.CenterStart).width(side).fillMaxHeight()
                        .background(Color(0xFF112A3B)),
                    factory = { TodoistPanel(it, initiallyActive = false) },
                    onRelease = { it.setActive(false) },
                    update = { it.setActive(resumed) }
                )
                Column(Modifier.align(Alignment.CenterEnd).width(side).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(gap)) {
                    Row(Modifier.height(topHeight), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        val cameraTile = Modifier.width(cameraWidth).fillMaxHeight()
                        if (Webcam.active.value && resumed && !Webcam.overlay.value) {
                            androidx.compose.ui.viewinterop.AndroidView(
                                modifier = cameraTile,
                                factory = { FrontPreview(it, tile = true).apply {
                                    contentDescription = "Выключить веб-камеру"
                                    setOnClickListener { Webcam.stop(byUser = true) }
                                } },
                                onRelease = { it.close() },
                                update = {
                                    it.resumeTile()
                                    it.status(when {
                                        Webcam.wifiSession -> "Wi-Fi · Стоп"
                                        !Webcam.connected.value && KernelWebcam.selected -> "USB · Стоп"
                                        !Webcam.connected.value -> "USB · Отмена"
                                        Webcam.automatic.value -> "● ПК · Стоп"
                                        else -> "● USB · Стоп"
                                    })
                                }
                            )
                        } else {
                            DashboardStatusTile("📷", "ВЕБ-КАМЕРА", if (Webcam.wifiReady.value) "Wi-Fi" else "USB",
                                Webcam.message.value, cameraTile, ClockTiles.Camera,
                                onClick = {
                                    when {
                                        Webcam.wifiReady.value -> Webcam.message.value = "Выберите камеру на ПК"
                                        Webcam.companion.value -> Webcam.set(context, true)
                                        KernelWebcam.paired && KernelWebcam.busy -> Unit
                                        KernelWebcam.selected && !Webcam.waiting.value -> usbMenu = true
                                        else -> Webcam.set(context, !Webcam.active.value && !Webcam.waiting.value)
                                    }
                                },
                                onClose = if (Webcam.companion.value) ({ Webcam.leaveUsb(byUser = true) }) else null)
                        }
                        if (UsbDictation.active.value) {
                            DashboardStatusTile("🎙", if (Webcam.wifiReady.value) "МИКРОФОН WI-FI" else "МИКРОФОН USB", "Стоп",
                                if (UsbDictation.sendingAudio) "Говорите" else "Подключение…",
                                Modifier.weight(1f).fillMaxHeight(), ClockTiles.Mic,
                                onClick = { KernelWebcam.stopAudio() })
                        } else if (Webcam.active.value) {
                            WebcamMicTile(Modifier.weight(1f).fillMaxHeight(), usbDb)
                        } else DashboardStatusTile("🎙", "МИКРОФОН", if (!microphoneAllowed) "!" else if (isListening) "●" else "⊗",
                            if (!microphoneAllowed) "Разрешить доступ" else micTitle.replace('\n', ' '),
                            Modifier.weight(1f).fillMaxHeight(),
                            if (!microphoneAllowed) {
                                if (permissionBlinkOn) ClockTiles.Alert else Color(0xFF5E1425)
                            } else if (isListening) ClockTiles.Mic else ClockTiles.Muted,
                            primaryColor = when {
                                isProcessing -> Color(0xFFEAB308)
                                isListening -> Color(0xFF54E8A6)
                                else -> Color(0xFFFF5260)
                            },
                            onClick = {
                                when {
                                    !microphoneAllowed -> onRequestMic()
                                    !accessibilityGranted -> onOpenAccessibility()
                                    isListening -> onDisableMic()
                                    else -> onEnableMic()
                                }
                            })
                    }
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        DashboardStatusTile("⏰", "БУДИЛЬНИКИ", "${alarms.size}", nextAlarmText,
                            Modifier.width(cameraWidth).fillMaxHeight(), ClockTiles.Alarms,
                            onClick = if (CassandraState.alarmRinging.value) onStopAlarm else onOpenSettings,
                            extra = if (CassandraState.alarmRinging.value) "Остановить" else null)
                        DeskPanelTile(Modifier.weight(1f).fillMaxHeight(), resumed, onOpenPanel)
                    }
                }
                if (visible) JarvisButton(
                    ready = jarvisReady,
                    starting = jarvisStarting,
                    onStart = onStartJarvis
                )
            }
        }
        FlatTile(
            modifier = Modifier.fillMaxWidth().height(JarvisLayout.footerHeight.dp),
            color = ClockTiles.Header
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 15.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Распознано:", color = Color.White, fontSize = 18.sp)
                Spacer(Modifier.width(8.dp))
                Text(
                    recognized, color = Color(0xFF79D5F4),
                    fontSize = 19.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Keep both countdowns anchored to the ring. */
@Composable
internal fun WeeklyQuota(stats: DeskLink.Stats?, modifier: Modifier) {
    val remaining = stats?.weeklyRemaining
    val countdown = stats?.resetIn ?: "—"
    val spares = stats?.spareResets?.toString() ?: "—"
    val label = remaining?.let { "$it%" } ?: "—"
    BoxWithConstraints(modifier.semantics {
        contentDescription = "Недельный лимит Codex, осталось $label, до обновления $countdown" +
            ", сбросов в запасе $spares"
    }, contentAlignment = Alignment.Center) {
        val ringSize = maxWidth / 1.5f
        Canvas(Modifier.size(ringSize)) {
            val width = size.minDimension * 0.075f
            val radius = (size.minDimension - width) / 2
            drawCircle(Color(0xFF393939), radius, style = Stroke(width))
            if (remaining != null && remaining > 0) {
                drawArc(Color(0xFFA8A8A8), -90f, 360f * remaining / 100f, false,
                    Offset(width / 2, width / 2), Size(radius * 2, radius * 2),
                    style = Stroke(width, cap = StrokeCap.Round))
            }
        }
        val scale = LocalDensity.current.fontScale
        Text(countdown, Modifier.offset(y = -(ringSize / 2 + 14.dp)),
            color = Color(0xFFBDBDBD), fontSize = (14f / scale).sp, maxLines = 1)
        Text("В запасе: $spares", Modifier.offset(y = ringSize / 2 + 14.dp),
            color = Color(0xFF92C9D9), fontSize = (12f / scale).sp, maxLines = 1)
        stats?.expiresIn?.let { duration ->
            Text("Сгорит через $duration",
                Modifier.offset(y = ringSize / 2 + 30.dp).requiredWidth(116.dp),
                color = if (stats.expiresSoon) Color(0xFFFF6464) else Color(0xFF92C9D9),
                fontSize = (10.5f / scale).sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 1)
        }
        val ratio = if (remaining == 100) 0.26f else 0.31f
        Text(label, color = Color(0xFFC0C0C0), fontWeight = FontWeight.Medium,
            fontSize = (ringSize.value * ratio / LocalDensity.current.fontScale).sp,
            maxLines = 1, softWrap = false)
    }
}

@Composable
private fun FloatingIdleClockScreen(
    clockMillis: Long,
    onStartJarvis: (() -> Unit)?,
    onShowActive: () -> Unit
) {
    val time = remember(clockMillis / 60000L) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(clockMillis))
    }
    val date = remember(clockMillis / 60000L) {
        val ru = Locale("ru", "RU")
        val today = Date(clockMillis)
        val weekday = SimpleDateFormat("EEE", ru).format(today).trimEnd('.')
            .lowercase(ru).replaceFirstChar { it.uppercaseChar() }
        SimpleDateFormat("yyyy.MM.dd", ru).format(today) + "_" + weekday
    }
    // Brightness is controlled globally through Settings.System.SCREEN_BRIGHTNESS.
    // Do not dim the clock text a second time with per-pixel alpha.
    val clockTextColor = Color.White
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black).clickable(onClick = onShowActive).padding(start = navigationLeft())
    ) {
        val scale = LocalDensity.current.fontScale
        val gap = JarvisLayout.gap.dp
        val meter = JarvisLayout.meterWidth.dp + gap
        val diameter = JarvisLayout.diameter.dp
        val separator = diameter + 18.dp
        // Reserve the fixed quota column so changing digits cannot move the clock axis.
        val clockStart = meter / 2 + minOf(78.dp, maxWidth * 0.105f) / 2 + 55.dp + 27.dp // left navigation inset
        val available = maxWidth - meter - gap * 2 - separator
        val timeSize = minOf(247f, available.value * 0.36f, maxHeight.value * 0.51f) / scale
        Box(
            Modifier.fillMaxSize().padding(gap).padding(
                start = clockStart,
                top = JarvisLayout.headerHeight.dp + gap,
                bottom = JarvisLayout.footerHeight.dp + gap
            ),
            contentAlignment = Alignment.Center
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                for ((index, part) in time.split(':').withIndex()) {
                    if (index == 1) Spacer(Modifier.width(separator))
                    Text(part, color = clockTextColor, fontFamily = FontFamily.Monospace,
                        fontSize = timeSize.sp, lineHeight = (timeSize * 1.04f).sp,
                        fontWeight = FontWeight.Light, maxLines = 1, softWrap = false)
                }
            }
            if (UsbDictation.ready.value) Text("Микрофон для ПК",
                modifier = Modifier.align(Alignment.TopCenter), color = ClockTiles.Active,
                fontSize = (14f / scale).sp)
            JarvisButton(ready = onStartJarvis != null, starting = false,
                onStart = onStartJarvis ?: onShowActive, passThrough = true)
        }
        // The stand is centered on the physical panel, including the left navigation bar.
        val clockAxis = Modifier.padding(start = clockStart)
        val standCenter = Modifier.offset(x = (-22).dp)
        Text(
            date, color = clockTextColor, fontSize = (28f / scale).sp,
            modifier = clockAxis.align(Alignment.BottomCenter).padding(bottom = 53.dp),
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis
        )
        DeskStrip(
            quotaModifier = Modifier.align(Alignment.CenterStart)
                .padding(start = meter / 2)
                .offset(y = 3.dp)
                .size(minOf(78.dp, maxWidth * 0.105f)),
            pcModifier = standCenter.align(Alignment.TopCenter).padding(top = 6.dp),
            phoneModifier = standCenter.align(Alignment.BottomCenter).padding(bottom = 6.dp)
        )
    }
}

private fun formatClockMinutes(value: Int): String =
    "%02d:%02d".format(Locale.ROOT, value / 60, value % 60)

private data class SettingsDeleteRequest(
    val kind: String,
    val id: Long,
    val description: String
)

@Composable
private fun AssistantSettingsScreen(
    current: AssistantClockSettings,
    canWriteBrightness: Boolean,
    onDeleteReminder: (Long) -> Unit,
    onDeleteAlarm: (Long) -> Unit,
    onDeleteNote: (Long) -> Unit,
    onRequestBrightnessPermission: () -> Unit,
    onOpenChatGpt: () -> Unit,
    onClose: (AssistantClockSettings) -> Unit
) {
    var pendingDeletion by remember { mutableStateOf<SettingsDeleteRequest?>(null) }
    pendingDeletion?.let { request ->
        AlertDialog(
            onDismissRequest = { pendingDeletion = null },
            title = { Text("Подтвердить удаление") },
            text = {
                val itemName = when (request.kind) {
                    "Будильник" -> "будильник"
                    "Заметка" -> "заметку"
                    "Напоминание" -> "напоминание"
                    else -> "элемент"
                }
                Text("Удалить $itemName?\n\n${request.description}")
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDeletion = null
                    when (request.kind) {
                        "Будильник" -> onDeleteAlarm(request.id)
                        "Заметка" -> onDeleteNote(request.id)
                        "Напоминание" -> onDeleteReminder(request.id)
                    }
                }) { Text("Удалить", color = Color(0xFFD32F2F)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeletion = null }) { Text("Отмена") }
            }
        )
    }
    val context = LocalContext.current
    val alarmRevision = CassandraState.alarmRevision.intValue
    val alarmItems = remember(alarmRevision) {
        AssistantAlarmStore.load(context).sortedWith(compareBy({ it.nextMs() ?: Long.MAX_VALUE }, { it.id }))
    }
    val noteRevision = CassandraState.noteRevision.intValue
    val noteItems = remember(noteRevision) { AssistantNoteStore.load(context).sortedByDescending { it.createdMs } }
    val reminderRevision = CassandraState.reminderRevision.intValue
    val reminderItems = remember(reminderRevision) {
        AssistantReminderStore.load(context).sortedBy { it.deadlineMs }
    }
    var name by remember(current) { mutableStateOf(current.name) }
    var clockPresence by remember(current) { mutableStateOf(current.clockPresence) }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        clockPresence = granted
        if (!granted) Toast.makeText(context, "Для этой функции нужен доступ к камере", Toast.LENGTH_LONG).show()
    }
    var dayStart by remember(current) { mutableStateOf(current.dayStartMinutes) }
    var nightStart by remember(current) { mutableStateOf(current.nightStartMinutes) }
    var dayBrightness by remember(current) { mutableStateOf(current.dayBrightnessPercent.toString()) }
    var nightBrightness by remember(current) { mutableStateOf(current.nightBrightnessPercent.toString()) }
    var dayVolume by remember(current) { mutableStateOf(current.dayVolumePercent?.toString() ?: "") }
    var nightVolume by remember(current) { mutableStateOf(current.nightVolumePercent?.toString() ?: "") }
    val dayVolumePercent = dayVolume.toIntOrNull()
    val nightVolumePercent = nightVolume.toIntOrNull()
    val dayVolumeValid = dayVolume.isBlank() || (dayVolumePercent != null && dayVolumePercent in 0..100)
    val nightVolumeValid = nightVolume.isBlank() || (nightVolumePercent != null && nightVolumePercent in 0..100)
    val dayPercent = dayBrightness.toIntOrNull()
    val nightPercent = nightBrightness.toIntOrNull()
    val nameValid = name.trim().any { it.isLetter() }
    val timeValid = dayStart != nightStart
    val dayValid = dayPercent != null && dayPercent in 0..100
    val nightValid = nightPercent != null && nightPercent in 0..100
    val valid = nameValid && timeValid && dayValid && nightValid && dayVolumeValid && nightVolumeValid

    Column(
        modifier = Modifier.fillMaxSize().background(ClockTiles.Back).padding(3.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(54.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            FlatTile(Modifier.weight(1f).fillMaxHeight(), ClockTiles.Header) {
                Box(Modifier.fillMaxSize().padding(start = 16.dp), Alignment.CenterStart) {
                    Text("НАСТРОЙКИ", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold)
                }
            }
            FlatTile(
                Modifier.width(60.dp).fillMaxHeight(), ClockTiles.Header,
                onClick = {
                    if (valid) {
                        onClose(
                            current.copy(
                                clockPresence = clockPresence,
                                name = name.trim().replace(Regex("\\s+"), " "),
                                dayStartMinutes = dayStart,
                                nightStartMinutes = nightStart,
                                dayBrightnessPercent = dayPercent!!,
                                nightBrightnessPercent = nightPercent!!,
                                dayVolumePercent = dayVolumePercent,
                                nightVolumePercent = nightVolumePercent,
                                dayMediaVolumePercent = if (dayVolumePercent == current.dayVolumePercent)
                                    current.dayMediaVolumePercent else dayVolumePercent,
                                nightMediaVolumePercent = if (nightVolumePercent == current.nightVolumePercent)
                                    current.nightMediaVolumePercent else nightVolumePercent
                            )
                        )
                    } else {
                        android.widget.Toast.makeText(
                            context,
                            "Проверьте имя, время дня/ночи, громкость и яркость (0–100%)",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            ) {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    Text("×", color = Color.White, fontSize = 34.sp)
                }
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().weight(1f)
                .verticalScroll(rememberScrollState())
                .background(ClockTiles.Meter).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FlatTile(
                modifier = Modifier.fillMaxWidth().height(58.dp),
                color = ClockTiles.Settings,
                onClick = onOpenChatGpt
            ) {
                Box(Modifier.fillMaxSize().padding(horizontal = 15.dp),
                    contentAlignment = Alignment.CenterStart) {
                    Text("↗  Открыть ChatGPT", color = Color.White,
                        fontSize = 19.sp, fontWeight = FontWeight.Medium)
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Гасить часы, когда никого нет", color = Color.White, fontSize = 18.sp)
                    Text("Фронтальная камера ищет фигуру на телефоне. Кадры не сохраняются и не передаются. " +
                        "В темноте коснитесь экрана.", color = ClockTiles.Hint, fontSize = 13.sp)
                }
                androidx.compose.material3.Switch(checked = clockPresence, onCheckedChange = { enabled ->
                    if (enabled && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
                        PackageManager.PERMISSION_GRANTED) cameraPermission.launch(Manifest.permission.CAMERA)
                    else clockPresence = enabled
                }, modifier = Modifier.semantics { contentDescription = "Гасить часы по присутствию" })
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Имя", color = Color.White, fontSize = 18.sp)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(32) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Имя помощника / слово активации") },
                    isError = !nameValid,
                    textStyle = androidx.compose.ui.text.TextStyle(
                        color = Color.White, fontSize = 18.sp
                    )
                )
            }
            Text(
                "Сохраните имя кнопкой «×». Произнесите имя отдельно для запуска ChatGPT. " +
                    "Выберите имя, которое распознаёт Vosk.",
                color = ClockTiles.Hint, fontSize = 12.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FlatTile(
                    modifier = Modifier.weight(1f).height(65.dp),
                    color = ClockTiles.Clock,
                    onClick = {
                        TimePickerDialog(context, { _, h, m -> dayStart = h * 60 + m },
                            dayStart / 60, dayStart % 60, true).show()
                    }
                ) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Начало дня", color = ClockTiles.Hint, fontSize = 15.sp)
                        Text(formatClockMinutes(dayStart), color = Color.White, fontSize = 24.sp)
                    }
                }
                FlatTile(
                    modifier = Modifier.weight(1f).height(65.dp),
                    color = ClockTiles.Status,
                    onClick = {
                        TimePickerDialog(context, { _, h, m -> nightStart = h * 60 + m },
                            nightStart / 60, nightStart % 60, true).show()
                    }
                ) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Начало ночи", color = ClockTiles.Hint, fontSize = 15.sp)
                        Text(formatClockMinutes(nightStart), color = Color.White, fontSize = 24.sp)
                    }
                }
            }
            if (!timeValid) Text(
                "Начало дня и ночи должно различаться",
                color = Color(0xFFFFB4A6), fontSize = 12.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = dayBrightness,
                    onValueChange = { value ->
                        if (value.length <= 3 && value.all { it.isDigit() }) dayBrightness = value
                    },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Яркость днём, %") },
                    isError = !dayValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 18.sp)
                )
                OutlinedTextField(
                    value = nightBrightness,
                    onValueChange = { value ->
                        if (value.length <= 3 && value.all { it.isDigit() }) nightBrightness = value
                    },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Яркость ночью, %") },
                    isError = !nightValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 18.sp)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = dayVolume,
                    onValueChange = { value ->
                        if (value.length <= 3 && value.all { it.isDigit() }) dayVolume = value
                    },
                    modifier = Modifier.weight(1f), singleLine = true,
                    label = { Text("Громкость днём, %") },
                    placeholder = { Text("Не задана") },
                    isError = !dayVolumeValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 18.sp)
                )
                OutlinedTextField(
                    value = nightVolume,
                    onValueChange = { value ->
                        if (value.length <= 3 && value.all { it.isDigit() }) nightVolume = value
                    },
                    modifier = Modifier.weight(1f), singleLine = true,
                    label = { Text("Громкость ночью, %") },
                    placeholder = { Text("Не задана") },
                    isError = !nightVolumeValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 18.sp)
                )
            }
            if (!canWriteBrightness) {
                FlatTile(
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    color = ClockTiles.Status,
                    onClick = onRequestBrightnessPermission
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Разрешить изменение яркости экрана", color = Color.White, fontSize = 17.sp)
                    }
                }
            }
            Text(
                "Яркость (днём/ночью) теперь управляет и подсветкой телефона, " +
                    "и яркостью часов на чёрном экране. Для изменения подсветки требуется " +
                    "системное разрешение. Пустая громкость — не менять уровень, пока " +
                    "его не зададут. Все поля сохраняются по крестику ×.",
                color = ClockTiles.Hint, fontSize = 12.sp
            )
            Text("БУДИЛЬНИКИ", color = Color.White,
                fontSize = 19.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 12.dp))
            if (alarmItems.isEmpty()) {
                Text("Нет будильников", color = ClockTiles.Hint, fontSize = 17.sp)
            } else {
                alarmItems.forEach { alarm ->
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(alarm.label(), modifier = Modifier.weight(1f),
                            color = Color.White, fontSize = 17.sp)
                        RedDeleteCircle(onClick = {
                            pendingDeletion = SettingsDeleteRequest("Будильник", alarm.id, alarm.label())
                        })
                    }
                }
            }
            Text("ЗАМЕТКИ", color = Color.White,
                fontSize = 19.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 12.dp))
            if (noteItems.isEmpty()) {
                Text("Нет заметок", color = ClockTiles.Hint, fontSize = 17.sp)
            } else {
                noteItems.forEach { note ->
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(note.text, modifier = Modifier.weight(1f),
                            color = Color.White, fontSize = 17.sp)
                        RedDeleteCircle(onClick = {
                            pendingDeletion = SettingsDeleteRequest("Заметка", note.id, note.text)
                        })
                    }
                }
            }
            Text("НАПОМИНАНИЯ", color = Color.White,
                fontSize = 19.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 12.dp))
            if (reminderItems.isEmpty()) {
                Text("Нет напоминаний", color = ClockTiles.Hint, fontSize = 17.sp)
            } else {
                reminderItems.forEach { reminder ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val formattedAt = remember(reminder.deadlineMs) {
                                SimpleDateFormat("d MMMM, HH:mm", Locale("ru", "RU"))
                                    .format(Date(reminder.deadlineMs))
                            }
                            Text(formattedAt, color = ClockTiles.Hint, fontSize = 14.sp)
                            Text(reminder.text, color = Color.White,
                                fontSize = 17.sp, lineHeight = 21.sp)
                        }
                        RedDeleteCircle(onClick = {
                            pendingDeletion = SettingsDeleteRequest("Напоминание", reminder.id, reminder.text)
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun RedDeleteCircle(modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier.size(34.dp).background(Color(0xFFD32F2F), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text("×", color = Color.White, fontSize = 26.sp,
            lineHeight = 28.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun WebcamMicTile(modifier: Modifier, usbDb: State<Int?>?) {
    val db = usbDb?.value
    val streaming = db != null || (!KernelWebcam.selected && Webcam.audio.value)
    val status = when {
        Webcam.videoOnly -> "Без звука"
        streaming -> "Звук на ПК"
        !Webcam.connected.value -> "Ожидание ПК"
        Webcam.audio.value -> "Нет сигнала"
        else -> "ПК не запросил звук"
    }
    FlatTile(modifier, if (streaming) ClockTiles.Mic else ClockTiles.Meter) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceEvenly) {
            Text("МИКРОФОН USB", color = ClockTiles.Hint, fontSize = 11.sp, lineHeight = 13.sp)
            Text(when (db) {
                null -> "—"
                UsbMicMeter.SILENCE -> "−∞ дБFS"
                else -> "$db дБFS"
            }, color = if (streaming) ClockTiles.Active else ClockTiles.Hint,
                fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(status, color = Color.White, textAlign = TextAlign.Center,
                lineHeight = 14.sp, fontSize = 12.sp)
            Text("Джарвис на паузе", color = ClockTiles.Hint, textAlign = TextAlign.Center,
                lineHeight = 13.sp, fontSize = 11.sp)
        }
    }
}

/** Keep the assistant input and USB output separate. */
@Composable
private fun MicInputMeter(modifier: Modifier, usbDb: State<Int?>?) {
    val webcam = Webcam.active.value
    val db = usbDb?.value
    val level = if (webcam) db?.let { UsbMicMeter.fraction(it) } ?: 0f
        else CassandraState.micInputLevel.floatValue
    val listening = if (webcam) db != null else CassandraState.isListening.value || UsbDictation.active.value
    if (BuildConfig.DEBUG && db != null) {
        val updates = remember { intArrayOf(0, 0) }
        androidx.compose.runtime.SideEffect {
            updates[0]++
            if (level >= 0.5f / 12f) updates[1]++
        }
        DisposableEffect(Unit) {
            onDispose {
                android.util.Log.i("LindaUSB", "meter cleared updates=" + updates[0] + " lit=" + updates[1])
            }
        }
    }
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("MIC", color = Color(0xFF879AAD), fontSize = 9.sp)
        Spacer(Modifier.height(5.dp))
        for (segment in 11 downTo 0) {
            val active = listening && level >= (segment + 0.5f) / 12f
            val tint = when {
                !active -> Color(0xFF263542)
                segment >= 10 -> Color(0xFFF26768)
                segment >= 8 -> Color(0xFFF4C76D)
                else -> Color(0xFF64D8A0)
            }
            Box(
                Modifier.width(15.dp).height(6.dp)
                    .background(tint, RoundedCornerShape(2.dp))
            )
            Spacer(Modifier.height(3.dp))
        }
        Text(if (webcam) "USB" else "dB", color = Color(0xFF879AAD), fontSize = 9.sp)
    }
}
