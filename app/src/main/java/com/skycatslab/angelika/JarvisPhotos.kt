package com.skycatslab.angelika

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.WindowManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo as Node
import java.util.UUID
import kotlin.concurrent.thread

/** One shutter press attaches only our uniquely named image to the running Voice chat. */
internal class JarvisPhotos(
    private val service: AccessibilityService,
    private val preview: FrontPreview,
    private val ready: () -> Boolean,
    private val requestHandoff: () -> Boolean,
    private val review: () -> Unit,
    private val render: (Boolean, String) -> Unit
) {
    private enum class Stage { IDLE, MENU, FILES, PICK, RETURN, ATTACH, VERIFY }
    private var stage = Stage.IDLE
    val sending get() = stage != Stage.IDLE
    private val handler = Handler(Looper.getMainLooper())
    private var deadline = 0L
    private var disposed = false
    private var name = ""
    private var file: Uri? = null
    // Both values are handed to the encoder on the main thread, in either order.
    private var reserved: Uri? = null
    private var captured: Bitmap? = null
    @Volatile private var encoding: Uri? = null
    private var startedAt = 0L
    private var lastScan = 0L
    private var voiceWindow = -1
    private var pickerWindow = -1
    private var gate: PhotoGate? = null
    private var uploadingButton: Node? = null
    private var lastFullCheck = 0L
    private var attempt = PickerAttempt()
    private var draftReview = DraftReview()
    private var attachment = AttachmentCheck()
    private var ungranted = emptyList<Uri>()
    private val chatUid by lazy { service.packageManager.getApplicationInfo(ChatGptUiMonitor.TARGET, 0).uid }
    private var restoreTouch: (() -> Unit)? = null
    private var scrolled = false
    private val pending = service.getSharedPreferences("jarvis_pending_photos", 0)
    private val resolver = service.contentResolver
    private val tick = Runnable { runCatching { step() }.onFailure { finish(false) } }
    private var zeroAt = 0L
    private var yielding = false
    private fun pcRequested(): Boolean {
        if (yielding && sending) return true
        if (!requestHandoff()) return false
        if (sending) {
            encoding = null
            yielding = true
            val current = attempt
            // If the host closes before checkPc takes the request, still abort this shot.
            handler.post {
                if (current === attempt && sending && !disposed) {
                    if (service.rootInActiveWindow?.let(::activePicker) == true)
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    finish(false)
                }
            }
        }
        return true
    }
    private val shutter = object : Runnable {
        private fun abort(reason: String) {
            log("shutter_aborted reason=$reason")
            finish(false)
        }

        override fun run() {
            if (disposed || !sending) return
            if (pcRequested()) return
            if (!ready() || !preview.started || !preview.isShown) return abort("preview_unavailable")
            val now = SystemClock.elapsedRealtime()
            if (zeroAt == 0L) {
                zeroAt = now
                preview.countdown(0)
                log("countdown=0 ms=${now - startedAt}")
                handler.postDelayed(this, 140)
                return
            }
            if (now - zeroAt > 2000L) return abort("timeout")
            // The accessibility lookup can outlast the frame. Let the main loop
            // deliver another TextureView update before deciding to capture.
            val root = service.rootInActiveWindow
            if (pcRequested()) return
            if (root != null && root.packageName?.toString() != ChatGptUiMonitor.TARGET)
                return abort("window_changed")
            val beforeRead = SystemClock.elapsedRealtime()
            val frameAt = preview.lastFrameAt
            val decision = frameDecision(zeroAt, frameAt, beforeRead)
            if (decision == FrameDecision.EXPIRED) return abort("timeout")
            if (root == null || decision == FrameDecision.WAIT) {
                log("waiting_for_frame window=${root != null} age=${beforeRead - frameAt}")
                handler.postDelayed(this, 32L)
                return
            }
            captured = runCatching { preview.frame() }.getOrNull() ?: return abort("texture_read")
            preview.countdown(null)
            log("frame ms=${beforeRead - startedAt} age=${beforeRead - frameAt} read=${SystemClock.elapsedRealtime() - beforeRead}")
            preview.status("Подготовка снимка…")
            saveWhenReady()
        }
    }

    init {
        preview.changed = { refresh() }
        pending.all.forEach { (key, value) ->
            if (value is String) cleanup(Uri.parse(key), value)
        }
    }

    // Only delete a URI we created, with its original unique display name.
    private fun cleanup(uri: Uri, expected: String) {
        thread(name = "JarvisCleanup") {
            val column = MediaStore.Images.Media.DISPLAY_NAME
            fun present(): Boolean = checkNotNull(resolver.query(uri, arrayOf(column), null, null, null)).use {
                it.moveToFirst() && it.getString(0) == expected
            }
            for (delay in listOf(0L, 350L, 1500L)) {
                if (delay > 0) Thread.sleep(delay)
                val gone = runCatching {
                    if (present()) resolver.delete(uri, null, null)
                    !present()
                }.getOrDefault(false)
                if (gone) {
                    pending.edit().remove(uri.toString()).apply()
                    log("cleanup=confirmed")
                    return@thread
                }
            }
            log("cleanup=retry_next_session")
        }
    }

    fun onUiChanged() {
        if (!sending || disposed || (stage == Stage.FILES && file == null)) return
        handler.removeCallbacks(tick)
        val interval = if (stage == Stage.ATTACH && uploadingButton != null) 100 else 130
        handler.postDelayed(tick, (lastScan + interval - SystemClock.elapsedRealtime()).coerceAtLeast(0))
    }

    private fun log(msg: String) = MonitorLog.add(service, "PHOTO $msg")
    fun ownsPicker(pkg: String) = sending && stage in setOf(Stage.FILES, Stage.PICK, Stage.RETURN) &&
        pkg in setOf("com.google.android.documentsui", "com.android.documentsui")

    fun activePicker(root: Node?) = root != null && ownsPicker(root.packageName?.toString().orEmpty()) &&
        (pickerWindow == -1 || root.windowId == pickerWindow)

    fun cancelForEnd() {
        val picker = if (sending) service.rootInActiveWindow?.takeIf(::activePicker) else null
        if (sending) log("cancel_for_end stage=$stage")
        dispose()
        render(false, "Съёмка остановлена")
        if (picker != null && service.rootInActiveWindow?.let {
                it.packageName == picker.packageName && it.windowId == picker.windowId
            } == true) service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    fun refresh() {
        if (disposed) return
        if (ready()) preview.visibility = View.VISIBLE
        else if (preview.visibility == View.VISIBLE) {
            cancelForEnd()
        }
        render(ready() && preview.started && !sending, if (sending) "Отправляю…" else "Снимок")
    }

    private fun Node.nodes(requireComplete: Boolean = false): List<Node> {
        val list = arrayListOf(this)
        var i = 0
        while (i < list.size && list.size < 360) {
            val node = list[i++]
            if (requireComplete && node.childCount > 60) return emptyList()
            for (j in 0 until node.childCount.coerceAtMost(60)) {
                val child = node.getChild(j)
                if (child != null) list.add(child) else if (requireComplete) return emptyList()
            }
        }
        if (requireComplete && i < list.size) return emptyList()
        return list
    }
    private fun List<Node>.named(label: String) = firstOrNull {
        it.text?.toString() == label || it.contentDescription?.toString() == label
    }
    private fun Node.button() = generateSequence(this) { it.parent }.take(7).firstOrNull { it.isClickable }
    private fun Node.click(): Boolean = button()?.let { it.isEnabled && it.performAction(Node.ACTION_CLICK) } == true

    private fun Node.findButton(label: String): Node? {
        val todo = ArrayDeque<Node>()
        todo.add(this)
        var budget = 180
        while (todo.isNotEmpty() && budget-- > 0) {
            val node = todo.removeFirst()
            if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
            for (index in 0 until node.childCount.coerceAtMost(60)) node.getChild(index)?.let(todo::add)
        }
        return null
    }

    private fun cleanVoice(nodes: List<Node>) = nodes.named("Завершить") != null &&
        nodes.named("Вложение") != null && nodes.named("Отправить сообщение") == null &&
        nodes.none { removalLabel(it.contentDescription?.toString()) || it.text?.toString() == "Удалить" } &&
        nodes.none { it.isEditable && !it.text.isNullOrBlank() && !it.isShowingHintText }

    // Some layouts omit the preview from the visible tree. Count only named
    // removal controls in this ChatGPT window. Never activate those controls.
    private fun removalCount(root: Node, nodes: List<Node>): Int {
        val all = nodes.filter { removalLabel(it.contentDescription?.toString()) }.toMutableSet()
        if (root.windowId == voiceWindow && nodes.isNotEmpty()) {
            root.findAccessibilityNodeInfosByText("Удалить").filterTo(all) {
                it.windowId == voiceWindow && it.packageName?.toString() == ChatGptUiMonitor.TARGET &&
                    removalLabel(it.contentDescription?.toString()) && it.button() != null
            }
        }
        return all.size
    }

    // DocumentsUI returns different URIs from Recents and from the Pictures folder.
    private fun shotUris(uri: Uri) = listOf(
        DocumentsContract.buildDocumentUri("com.android.providers.media.documents", "image:${ContentUris.parseId(uri)}"),
        DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Pictures/Jarvis/$name"),
        uri
    )

    private fun readAccess(uri: Uri) = runCatching {
        service.checkUriPermission(uri, -1, chatUid, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }.getOrNull()

    fun capture() {
        if (disposed || !ready() || sending || !preview.started || pcRequested()) return
        startedAt = SystemClock.elapsedRealtime()
        val root = service.rootInActiveWindow ?: return
        val nodes = root.nodes(requireComplete = true)
        voiceWindow = root.windowId
        if (root.packageName != ChatGptUiMonitor.TARGET || !cleanVoice(nodes) || removalCount(root, nodes) != 0) {
            preview.status("Нет свободного поля сообщения")
            log("draft or missing voice")
            return
        }
        if (Build.VERSION.SDK_INT < 29) { preview.status("Нужен Android 10"); return }
        pickerWindow = -1
        yielding = false
        attempt = PickerAttempt()
        draftReview = DraftReview()
        attachment = AttachmentCheck()
        ungranted = emptyList()
        scrolled = false
        gate = null
        name = "JV" + UUID.randomUUID().toString().take(8) + ".jpg"
        if (pcRequested() || nodes.named("Вложение")?.click() != true) {
            preview.status("Не удалось открыть вложения")
            return
        }
        // Navigate the menu while the phone settles. Only the TextureView is captured.
        zeroAt = 0L
        preview.countdown(1)
        preview.status("Снимок через секунду")
        log("countdown=1 ms=${SystemClock.elapsedRealtime() - startedAt}")
        handler.postDelayed(shutter, 1000)
        enter(Stage.MENU)
        prepareFile(name)
        refresh()
    }

    private fun prepareFile(shot: String) {
        thread(name = "JarvisPrepare") {
            var uri: Uri? = null
            val result = runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, shot)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Jarvis")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val dest = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
                uri = dest
                check(pending.edit().putString(dest.toString(), shot).commit())
            }
            handler.post {
                if (disposed || !sending || shot != name) {
                    uri?.let { cleanup(it, shot) }
                    return@post
                }
                reserved = uri
                if (result.isFailure || !ready()) return@post finish(false)
                log("prepared ms=${SystemClock.elapsedRealtime() - startedAt}")
                saveWhenReady()
            }
        }
    }

    private fun saveWhenReady() {
        val dest = reserved ?: return
        val bitmap = captured ?: return
        if (pcRequested()) return
        val shot = name
        reserved = null
        captured = null
        encoding = dest
        thread(name = "JarvisShot") {
            val begin = SystemClock.elapsedRealtime()
            val result = runCatching {
                val photo = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height,
                    Matrix().apply { setScale(-1f, 1f) }, false)
                val flipped = SystemClock.elapsedRealtime()
                var bytes = 0L
                try {
                    checkNotNull(resolver.openOutputStream(dest)).use { output ->
                        val stream = output.buffered()
                        check(photo.compress(Bitmap.CompressFormat.JPEG, 83, stream))
                        stream.flush()
                        bytes = runCatching { (output as? java.io.FileOutputStream)?.channel?.size() }.getOrNull() ?: -1L
                    }
                } finally {
                    photo.recycle()
                }
                val encoded = SystemClock.elapsedRealtime()
                val values = ContentValues()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                // Cancellation while encoding must leave this row private for cleanup.
                check(encoding === dest)
                check(resolver.update(dest, values, null, null) == 1)
                "mirror=${flipped - begin} jpegIO=${encoded - flipped} publish=${SystemClock.elapsedRealtime() - encoded} bytes=$bytes"
            }
            bitmap.recycle()
            handler.post {
                if (disposed || !sending || shot != name) {
                    cleanup(dest, shot)
                    return@post
                }
                file = dest
                if (result.isFailure || !ready()) finish(false)
                else {
                    log("saved ms=${SystemClock.elapsedRealtime() - startedAt} ${result.getOrNull()}")
                    handler.removeCallbacks(tick)
                    handler.post(tick)
                }
            }
        }
    }

    private fun enter(next: Stage) {
        uploadingButton = null
        stage = next
        deadline = SystemClock.elapsedRealtime() + if (next == Stage.ATTACH) 25000 else 9000
        log("stage=$stage ms=${SystemClock.elapsedRealtime() - startedAt}")
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, when (next) {
            Stage.ATTACH, Stage.VERIFY -> 55
            Stage.FILES -> if (file == null) 9000L else 100L
            Stage.PICK -> 240
            else -> 100
        })
    }

    // DocumentsUI exposes its RecyclerView rows without ACTION_CLICK on MIUI 12.
    // Only pass a tap through the overlay over the exact title of this shot.
    private fun titleArea(title: Node): Rect? {
        val area = Rect()
        val root = service.rootInActiveWindow
        if (!activePicker(root) || root?.windowId != title.windowId ||
            !title.refresh() || title.text?.toString() != name ||
            title.viewIdResourceName != "android:id/title" || title.packageName != root.packageName ||
            !title.isVisibleToUser || !title.isEnabled || title.isSelected) return null
        title.getBoundsInScreen(area)
        val visible = Rect().also(root::getBoundsInScreen)
        var parent = title.parent
        while (parent != null) {
            if (parent.isSelected || parent.isChecked) return null
            if (parent.isScrollable) {
                if (!visible.intersect(Rect().also(parent::getBoundsInScreen))) return null
                break
            }
            parent = parent.parent
        }
        if (!area.intersect(visible) || area.height() < 12 || area.width() < 16) return null
        if (!scrolled && visible.bottom - area.bottom < 24) {
            scrolled = true
            title.performAction(Node.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)
            return null
        }
        return area
    }

    private fun pick(title: Node, area: Rect) {
        val shot = attempt
        val window = preview.rootView
        val manager = service.getSystemService(WindowManager::class.java)
        val params = window.layoutParams as WindowManager.LayoutParams
        val original = params.flags
        params.flags = original or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        manager.updateViewLayout(window, params)
        restoreTouch = {
            if (window.isAttachedToWindow && params.flags != original) {
                params.flags = original
                manager.updateViewLayout(window, params)
            }
        }
        handler.postDelayed({ if (shot === attempt) restoreOverlayTouch() }, 600)
        handler.postDelayed({
            if (disposed || shot !== attempt || stage != Stage.RETURN) return@postDelayed
            if (pcRequested()) return@postDelayed
            if (!ready() || restoreTouch == null || runCatching { titleArea(title) }.getOrNull() != area) {
                log("picker_target_changed")
                return@postDelayed finish(false)
            }
            val path = Path().apply { moveTo(area.exactCenterX(), area.exactCenterY()) }
            val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 80)).build()
            if (pcRequested()) return@postDelayed
            shot.dispatch()
            val accepted = service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                private fun complete(ok: Boolean) {
                    if (disposed || shot !== attempt || stage != Stage.RETURN) return
                    restoreOverlayTouch()
                    log("picker_gesture completed=$ok")
                    if (!ok) return finish(false)
                    shot.complete()
                    onUiChanged()
                }
                override fun onCompleted(gestureDescription: GestureDescription) = complete(true)
                override fun onCancelled(gestureDescription: GestureDescription) = complete(false)
            }, handler)
            if (!accepted) finish(false)
        }, 130)
    }

    private fun restoreOverlayTouch() {
        val restore = restoreTouch ?: return
        restoreTouch = null
        runCatching(restore)
    }

    private fun step() {
        lastScan = SystemClock.elapsedRealtime()
        if (disposed || !ready()) return finish(false)
        if (pcRequested()) return
        val root = service.rootInActiveWindow
        val pkg = root?.packageName?.toString().orEmpty()
        if (SystemClock.elapsedRealtime() >= deadline) {
            log("timeout=$stage chat=${pkg == ChatGptUiMonitor.TARGET} picker=${activePicker(root)} gesture=${attempt.completed} gate=$gate")
            if (activePicker(root)) service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            return finish(false)
        }
        if (root != null && ownsPicker(pkg) && (stage == Stage.PICK || stage == Stage.FILES)) {
            if (pickerWindow == -1) pickerWindow = root.windowId
            val target = root.findAccessibilityNodeInfosByViewId("android:id/title").ifEmpty { root.nodes() }.singleOrNull {
                it.viewIdResourceName == "android:id/title" && it.text?.toString() == name
            }
            val area = target?.let(::titleArea)
            if (attempt.ready(area?.toShortString(), lastScan) && target != null && area != null) {
                val uri = file ?: return finish(false)
                ungranted = shotUris(uri).takeIf { candidates ->
                    candidates.all { readAccess(it) == PackageManager.PERMISSION_DENIED } &&
                        root.nodes(requireComplete = true).let { entries ->
                            entries.isNotEmpty() && entries.none {
                                it.viewIdResourceName == "android:id/action_mode_close_button" ||
                                    it.viewIdResourceName == "android:id/action_mode_bar" ||
                                    (it.viewIdResourceName == "android:id/title" && (it.isSelected || it.isChecked))
                            }
                        }
                }.orEmpty()
                log("grant_candidates=${ungranted.size}")
                preview.status("Загрузка снимка…")
                enter(Stage.RETURN)
                pick(target, area)
                return
            }
        } else if (root != null && pkg == ChatGptUiMonitor.TARGET) {
            when (stage) {
                Stage.MENU -> {
                    val menu = service.windows.asSequence().mapNotNull { it.root }.filter { it.packageName == pkg && it.windowId != root.windowId }
                        .firstNotNullOfOrNull { it.findButton("Файлы") }
                        ?: root.findButton("Файлы")
                    if (menu != null && !pcRequested() && menu.click()) return enter(Stage.FILES)
                }
                Stage.FILES -> if (file != null && !pcRequested() && root.findButton("Загрузить файлы")?.click() == true) return enter(Stage.PICK)
                Stage.RETURN -> {
                    if (attempt.returned(root.windowId == voiceWindow)) return enter(Stage.ATTACH)
                    if (root.windowId != voiceWindow) return finish(false)
                }
                Stage.ATTACH -> {
                    val scanAt = SystemClock.elapsedRealtime()
                    val pendingButton = uploadingButton
                    if (pendingButton != null && root.windowId == voiceWindow && scanAt - lastFullCheck < 350) {
                        val refreshed = runCatching { pendingButton.refresh() }.getOrDefault(false)
                        val now = SystemClock.elapsedRealtime()
                        if (waitForUpload(pendingButton.windowId == voiceWindow, refreshed,
                                pendingButton.isVisibleToUser, pendingButton.isEnabled, now - lastFullCheck)) {
                            handler.postDelayed(tick, minOf(100L, 350L - (now - lastFullCheck)))
                            return
                        }
                        if (refreshed && pendingButton.isEnabled) log("button_active ms=${now - startedAt}")
                    }
                    uploadingButton = null
                    lastFullCheck = scanAt
                    val nodes = root.nodes(requireComplete = true)
                    val label = nodes.singleOrNull { it.isVisibleToUser && it.isSendLabel() }
                    val control = label?.button()
                    val treeAt = SystemClock.elapsedRealtime()
                    val files = removalCount(root, nodes)
                    val removalAt = SystemClock.elapsedRealtime()
                    val draft = nodes.any { it.isEditable && !it.text.isNullOrBlank() && !it.isShowingHintText }
                    val attach = nodes.named("Вложение") != null
                    val base = photoGate(root.windowId == voiceWindow, files, draft, attach,
                        control != null, control?.isEnabled == true, nodes.isNotEmpty())
                    val grantIndex = ungranted.map(::readAccess).let { access ->
                        if (null in access) null else access.indices.singleOrNull {
                            access[it] == PackageManager.PERMISSION_GRANTED
                        }
                    }
                    val granted = grantIndex != null
                    val voice = nodes.named("Завершить") != null || nodes.named("Включить микрофон") != null ||
                        nodes.named("Выключить микрофон") != null
                    val editor = nodes.singleOrNull { it.isEditable }?.isVisibleToUser == true
                    val confirmed = attachment.ready(base, grantIndex, attach, control?.isVisibleToUser == true,
                        control?.isEnabled == true, voice, editor)
                    val state = if (confirmed) PhotoGate.READY else base
                    if (!draft && !voice && attach && (files == 1 || granted) && root.windowId == voiceWindow &&
                        control?.isVisibleToUser == true && !control.isEnabled) uploadingButton = control
                    val checkedAt = SystemClock.elapsedRealtime()
                    log("scan t=${lastScan-startedAt} root=${scanAt-lastScan} tree=${treeAt-scanAt} " +
                        "remove=${removalAt-treeAt} checks=${checkedAt-removalAt} enabled=${control?.isEnabled}")
                    if (gate != state) {
                        gate = state
                        log("gate=$state files=$files draft=$draft attach=$attach send=${control != null} " +
                            "grant=$granted enabled=${control?.isEnabled} voice=$voice editor=$editor " +
                            "ms=${SystemClock.elapsedRealtime() - startedAt}")
                    }
                    if (draftReview.needed(lastScan, state, !draft, control?.isEnabled == true && attach,
                            nodes.named("Завершить") != null)) {
                        log("unconfirmed reason=hidden_attachment")
                        finish(false)
                        review()
                        return
                    }
                    if (attempt.completed && confirmed && control != null && ready() &&
                        label.refresh() && label.isSendLabel() &&
                        label.isVisibleToUser && label.button() == control && control.refresh() &&
                        control.isVisibleToUser && control.isClickable && control.isEnabled &&
                        service.rootInActiveWindow?.let { it.windowId == voiceWindow &&
                            it.packageName?.toString() == ChatGptUiMonitor.TARGET } == true && ready() && !pcRequested()) {
                        val clicked = control.performAction(Node.ACTION_CLICK)
                        log("send_click=$clicked")
                        if (!clicked) return finish(false)
                        return enter(Stage.VERIFY)
                    }
                }
                Stage.VERIFY -> if (root.windowId == voiceWindow) {
                    val nodes = root.nodes(requireComplete = true)
                    if (cleanVoice(nodes) && removalCount(root, nodes) == 0) return finish(true)
                }
                else -> Unit
            }
        } else if (stage == Stage.ATTACH && root != null) {
            return finish(false)
        }
        handler.postDelayed(tick, when (stage) {
            Stage.ATTACH -> if (uploadingButton != null) 100L else 190L
            Stage.PICK, Stage.RETURN, Stage.VERIFY -> 110L
            else -> 190L
        })
    }

    private fun Node.isSendLabel() = contentDescription?.toString()?.trim() == "Отправить сообщение" ||
        (isClickable && !isEditable && text?.toString()?.trim() == "Отправить сообщение")

    private fun finish(ok: Boolean) {
        uploadingButton = null
        encoding = null
        handler.removeCallbacks(shutter)
        reserved?.let { cleanup(it, name) }
        reserved = null
        captured?.recycle()
        captured = null
        preview.countdown(null)
        restoreOverlayTouch()
        log("done=$ok stage=$stage ms=${SystemClock.elapsedRealtime() - startedAt}")
        handler.removeCallbacks(tick)
        file?.let { cleanup(it, name) }
        file = null
        ungranted = emptyList()
        stage = Stage.IDLE
        if (!disposed) {
            preview.status(if (ok) "✓ Снимок отправлен" else "Отправка не подтверждена")
            refresh()
        }
    }

    fun dispose() {
        if (disposed) return
        encoding = null
        disposed = true
        handler.removeCallbacks(shutter)
        restoreOverlayTouch()
        handler.removeCallbacks(tick)
        preview.changed = {}
        preview.close()
        if (sending) finish(false)
        preview.visibility = View.GONE
    }
}
