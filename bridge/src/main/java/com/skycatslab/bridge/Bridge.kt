package com.skycatslab.bridge

import android.app.*
import android.content.*
import android.os.*
import android.widget.Button
import kotlin.concurrent.thread

private fun Context.prefs() = createDeviceProtectedStorageContext()
    .getSharedPreferences("bridge", Context.MODE_PRIVATE)
private fun Context.enabled() = prefs().getBoolean("enabled", false)
private fun Context.launch() = startForegroundService(Intent(this, Bridge::class.java))

class Boot : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (context.enabled()) context.launch()
    }
}

class Control : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(Button(this).apply {
            text = if (enabled()) "Остановить ADB по Wi-Fi" else "Включить ADB по Wi-Fi для своего ПК"
            filterTouchesWhenObscured = true
            setOnClickListener {
                val on = !enabled()
                if (prefs().edit().putBoolean("enabled", on).commit()) {
                    if (on) launch() else stopService(Intent(context, Bridge::class.java))
                }
                finish()
            }
        })
    }
}

class Bridge : Service() {
    @Volatile private var running = false
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        if (!enabled()) { stopSelf(); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("debug", "ADB по Wi-Fi", NotificationManager.IMPORTANCE_LOW))
        val control = PendingIntent.getActivity(this, 0, Intent(this, Control::class.java), PendingIntent.FLAG_IMMUTABLE)
        startForeground(1, Notification.Builder(this, "debug").setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Redmi ADB по Wi-Fi").setContentText("Только для своего ПК. Нажмите для отключения.")
            .setOngoing(true).setContentIntent(control).build())
        if (!running) {
            running = true
            thread(name = "RedmiBridge", isDaemon = true) {
                while (running) {
                    try { Transport.listen(createDeviceProtectedStorageContext()) { running } }
                    catch (e: Exception) { android.util.Log.w("RedmiBridge", e.javaClass.simpleName) }
                    if (running) Thread.sleep(4000)
                }
            }
        }
        return START_STICKY
    }
    override fun onDestroy() {
        running = false
        Transport.close()
        super.onDestroy()
    }
}