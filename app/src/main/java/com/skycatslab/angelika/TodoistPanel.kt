package com.skycatslab.angelika

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast

private val provider = ComponentName("com.todoist", "com.todoist.appwidget.provider.ItemListAppWidgetProvider")
private const val HOST = 7842
private const val KEY = "widget"
private fun Context.settings() = getSharedPreferences("todoist_panel", Context.MODE_PRIVATE)

@Suppress("DEPRECATION")
class TodoistSetup : Activity() {
    private val host by lazy { AppWidgetHost(this, HOST) }
    private val manager by lazy { AppWidgetManager.getInstance(this) }
    private var pending = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state != null) {
            pending = state.getInt(KEY)
            return
        }
        try {
            if (manager.installedProviders.none { it.provider == provider }) {
                fail("Установите Todoist с виджетом списка задач")
                return
            }
            pending = host.allocateAppWidgetId()
            if (manager.bindAppWidgetIdIfAllowed(pending, provider)) configure()
            else startActivityForResult(Intent(AppWidgetManager.ACTION_APPWIDGET_BIND)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, pending)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, provider), 1)
        } catch (_: Exception) { fail("Не удалось подключить виджет Todoist") }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(KEY, pending)
        super.onSaveInstanceState(outState)
    }

    private fun configure() {
        val info = manager.getAppWidgetInfo(pending)
        if (info?.provider != provider) return fail("Виджет Todoist недоступен")
        if (info.configure == null) save()
        else host.startAppWidgetConfigureActivityForResult(this, pending, 0, 2, null)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return fail("Настройка отменена")
        try {
            if (requestCode == 1) configure() else if (requestCode == 2) save()
        } catch (_: Exception) { fail("Не удалось настроить Todoist") }
    }

    private fun save() {
        val old = settings().getInt(KEY, 0)
        settings().edit().putInt(KEY, pending).apply()
        pending = 0
        if (old != 0) runCatching { host.deleteAppWidgetId(old) }
        Toast.makeText(this, "Список Todoist подключён", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun fail(message: String) {
        if (pending != 0) runCatching { host.deleteAppWidgetId(pending) }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }
}

internal class TodoistPanel(context: Context, initiallyActive: Boolean = true) : FrameLayout(context) {
    private val host = AppWidgetHost(context, HOST)
    private var listening = false
    private var active = initiallyActive
    private val populate = Runnable {
        if (active && isAttachedToWindow) {
            if (childCount == 0) loadPanel()
            (getChildAt(0) as? TodoistInbox)?.startUpdates()
        }
    }

    init { visibility = if (active) VISIBLE else INVISIBLE }

    fun setActive(value: Boolean) {
        if (value == active) return
        active = value
        visibility = if (active) VISIBLE else INVISIBLE
        if (!active) {
            removeCallbacks(populate)
            val inbox = getChildAt(0) as? TodoistInbox
            if (inbox != null) inbox.stopUpdates() else clearPanel()
        } else if (isAttachedToWindow) postOnAnimation(populate)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (active) postOnAnimation(populate)
    }

    private fun loadPanel() {
        val key = java.io.File(context.noBackupFilesDir, "todoist.key")
        if (key.isFile) {
            addView(TodoistInbox(context, key), LayoutParams(-1, -1))
            return
        }
        val id = context.settings().getInt(KEY, 0)
        try {
            val info = AppWidgetManager.getInstance(context).getAppWidgetInfo(id)
            if (info?.provider == provider) {
                val widget = host.createView(context, id, info)
                widget.setPadding(0, 0, 0, 0)
                addView(widget, LayoutParams(-1, -1))
                widget.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                    val density = resources.displayMetrics.density
                    val w = ((r - l) / density).toInt()
                    val h = ((b - t) / density).toInt()
                    if (w > 0 && h > 0) runCatching { widget.updateAppWidgetSize(null, w, h, w, h) }
                }
                host.startListening()
                listening = true
                return
            }
        } catch (_: RuntimeException) { removeAllViews() }
        addView(TextView(context).apply {
            gravity = Gravity.CENTER
            textSize = 17f
            setTextColor(android.graphics.Color.WHITE)
            text = "Задачи Todoist\n\nНажмите «Todoist» в верхней строке Линды до разговора"
        })
    }

    private fun clearPanel() {
        removeCallbacks(populate)
        if (listening) runCatching { host.stopListening() }
        listening = false
        removeAllViews()
    }

    override fun onDetachedFromWindow() {
        clearPanel()
        super.onDetachedFromWindow()
    }
}
