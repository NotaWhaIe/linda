package com.skycatslab.angelika

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

internal data class InboxChange(val id: String, val title: String?, val created: String = "")

internal fun mergeInbox(old: Map<String, InboxChange>, full: Boolean, changes: List<InboxChange>) =
    (if (full) mutableMapOf() else old.toMutableMap()).apply {
        for (change in changes) {
            if (change.title == null) remove(change.id) else put(change.id, change)
        }
    }

internal class TodoistInbox(context: Context, private val key: File) : LinearLayout(context) {
    private val ui = Handler(Looper.getMainLooper())
    // First accessed on the worker. The overlay and dashboard can share the pool,
    // but neither may cancel the other's request.
    private object Network {
        val client = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(false).build()
    }
    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val heading = TextView(context)
    private val body = TextView(context)
    private val scroll = ScrollView(context)
    private var session: InboxSession? = null

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(17, 42, 59))
        setPadding(dp(13), dp(10), dp(10), dp(8))
        heading.setTextColor(Color.rgb(150, 216, 248))
        heading.textSize = 14f
        heading.typeface = Typeface.DEFAULT_BOLD
        heading.text = "Входящие  ·  Загрузка…"
        addView(heading, LayoutParams(-1, -2))
        body.textSize = 13.5f
        body.setTextColor(Color.WHITE)
        body.setLineSpacing(dp(2).toFloat(), 1f)
        body.setPadding(0, dp(5), dp(4), dp(4))
        scroll.addView(body, android.widget.FrameLayout.LayoutParams(-1, -2))
        addView(scroll, LayoutParams(-1, 0, 1f))
    }

    fun startUpdates() {
        if (session != null) return
        val next = InboxSession()
        session = next
        next.start()
    }

    fun stopUpdates() {
        val old = session ?: return
        session = null
        old.stop()
        heading.text = "Входящие  ·  Загрузка…"
        body.text = ""
        scroll.scrollTo(0, 0)
    }

    override fun onDetachedFromWindow() {
        stopUpdates()
        super.onDetachedFromWindow()
    }

    // Only the empty views survive on the clock. Each activation owns its data and requests.
    private inner class InboxSession {
        @Volatile private var currentCall: okhttp3.Call? = null
        private val worker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        private var cursor = "*"
        private var inbox = ""
        private var rows = emptyMap<String, InboxChange>()
        private var failures = 0

        fun start() {
            worker.execute { poll() }
        }

        fun stop() {
            worker.shutdownNow()
            currentCall?.cancel()
            ui.removeCallbacksAndMessages(null)
        }

        private fun poll() {
            var delay = 2L
            try {
                val request = Request.Builder().url("https://api.todoist.com/api/v1/sync")
                    .header("Authorization", "Bearer " + key.readText().trim())
                    .post(FormBody.Builder().add("sync_token", cursor)
                        .add("resource_types", """["user","items"]""").build()).build()
                val call = Network.client.newCall(request)
                currentCall = call
                if (worker.isShutdown) return
                call.execute().use { response ->
                    when (response.code) {
                        401, 403 -> {
                            show("Проверьте ключ Todoist", null)
                            return
                        }
                        429 -> delay = response.header("Retry-After")?.toLongOrNull()?.coerceIn(5, 3600) ?: 60
                        400 -> cursor = "*"
                    }
                    check(response.isSuccessful)
                    val data = JSONObject(requireNotNull(response.body).string())
                    val next = data.getString("sync_token")
                    val full = data.optBoolean("full_sync") || cursor == "*"
                    val project = data.optJSONObject("user")?.optString("inbox_project_id")
                        ?.takeIf { it.isNotBlank() } ?: inbox
                    check(project.isNotBlank())
                    val items = data.optJSONArray("items")
                    val changes = (0 until (items?.length() ?: 0)).map { i ->
                        val task = items!!.getJSONObject(i)
                        val active = task.optString("project_id") == project &&
                            !task.optBoolean("is_deleted") && !task.optBoolean("checked") &&
                            task.isNull("completed_at")
                        InboxChange(task.getString("id"), if (active) task.getString("content") else null,
                            task.optString("added_at"))
                    }
                    if (full || changes.isNotEmpty() || failures > 0) {
                        rows = mergeInbox(rows, full, changes)
                        val list = rows.values.sortedByDescending { it.created }
                        show("Входящие  ·  " + list.size, if (list.isEmpty()) "Нет задач"
                            else list.joinToString("\n") { "•  " + it.title })
                    }
                    inbox = project
                    cursor = next
                    failures = 0
                }
            } catch (_: Exception) {
                if (worker.isShutdown) return
                failures = (failures + 1).coerceAtMost(4)
                delay = maxOf(delay, 2L shl failures)
                show("Нет обновлений  ·  повтор через " + delay + " с", null)
            } finally {
                currentCall = null
            }
            if (!worker.isShutdown) runCatching { worker.schedule({ poll() }, delay, TimeUnit.SECONDS) }
        }

        private fun show(label: String, text: String?) {
            ui.post {
                if (session !== this@InboxSession || !isAttachedToWindow) return@post
                heading.text = label
                if (text != null && text != body.text.toString()) {
                    body.text = text
                    scroll.scrollTo(0, 0)
                }
            }
        }
    }
}
