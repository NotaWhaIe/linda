@file:Suppress("DEPRECATION")
package com.skycatslab.angelika

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.view.Gravity
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

internal class FrontPreview(context: Context, val tile: Boolean = false) : FrameLayout(context), TextureView.SurfaceTextureListener {
    private val texture = TextureView(context)
    private val timer = TextView(context).apply {
        gravity = Gravity.CENTER
        textSize = 68f
        setTextColor(Color.WHITE)
        setShadowLayer(10f, 0f, 3f, Color.BLACK)
        visibility = GONE
    }
    var lastFrameAt = 0L
        private set

    fun countdown(number: Int?) {
        timer.text = number?.toString().orEmpty()
        timer.visibility = if (number == null) GONE else VISIBLE
    }
    private val label = TextView(context).apply {
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(110, 236, 184))
        textSize = 14f
        setBackgroundColor(Color.rgb(17, 42, 59))
    }
    private val footer = ((if (tile) JarvisLayout.cameraFooter else 46) * resources.displayMetrics.density).toInt()
    private var rotation = 0
    private var generation = 0
    private var camera: Camera? = null
    private var pendingStart = false
    private var waitingForClock = false
    private val releaseTimeout = Runnable {
        if (waitingForClock) cameraError(IllegalStateException("Clock camera release timeout"))
    }
    private var frameWidth = 0
    private var frameHeight = 0
    var started = false
        private set
    var changed: () -> Unit = {}

    init {
        setBackgroundColor(Color.rgb(6, 12, 20))
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        addView(label, LayoutParams(LayoutParams.MATCH_PARENT, footer, Gravity.BOTTOM))
        if (!tile) addView(timer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
            bottomMargin = footer
        })
        texture.surfaceTextureListener = this
        status("Подключаю камеру…")
    }

    private var caption = ""
    fun status(value: String) {
        caption = value
        refreshCaption()
    }

    fun refreshCaption() {
        val usb = !tile && Webcam.active.value
        label.text = if (!usb) caption else {
            val action = if (Webcam.connected.value) "● USB · Выключить" else "USB · Отмена"
            if (caption == "● Фронтальная") action else "$caption · $action"
        }
        label.setOnClickListener(if (usb) OnClickListener { Webcam.stop() } else null)
        label.isClickable = usb
    }

    fun resumeTile() {
        if (tile && camera == null && texture.isAvailable) {
            texture.surfaceTexture?.let { onSurfaceTextureAvailable(it, texture.width, texture.height) }
        }
    }

    fun stream(enable: Boolean) {
        refreshCaption()
        val cam = camera ?: return
        val ticket = ++generation
        cam.setPreviewCallbackWithBuffer(null)
        if (!enable) return
        val params = cam.parameters
        val size = params.previewSize
        if (params.previewFormat != android.graphics.ImageFormat.NV21) {
            Webcam.stop("Формат недоступен")
            return
        }
        val length = size.width * size.height * 3 / 2
        // UVC samples the latest frame at 24 Hz. Keep the 30 Hz source intact.
        val nativeUsb = KernelWebcam.selected
        var next = 0L
        cam.setPreviewCallbackWithBuffer { data, source ->
            if (ticket != generation || source !== camera || data == null) return@setPreviewCallbackWithBuffer
            val now = android.os.SystemClock.elapsedRealtime()
            if (!nativeUsb && now < next) {
                source.addCallbackBuffer(data)
                return@setPreviewCallbackWithBuffer
            }
            if (!nativeUsb) next = now + 60
            Webcam.offer(this, Webcam.Frame(data, size.width, size.height, rotation) {
                if (ticket == generation && source === camera) source.addCallbackBuffer(data)
            })
        }
        repeat(3) { cam.addCallbackBuffer(ByteArray(length)) }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val available = measuredHeight - footer
        if (frameWidth == 0 || measuredWidth <= 0 || available <= 0) return
        val scale = minOf(measuredWidth.toFloat() / frameWidth, available.toFloat() / frameHeight)
        texture.measure(
            MeasureSpec.makeMeasureSpec((frameWidth * scale).roundToInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((frameHeight * scale).roundToInt(), MeasureSpec.EXACTLY)
        )
        (texture.layoutParams as LayoutParams).topMargin = (available - texture.measuredHeight) / 2
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val cam = camera ?: return
        if (!pendingStart || height <= footer || texture.width <= 0 || texture.height <= 0) return
        pendingStart = false
        if (tile) android.util.Log.i("LindaPreview", "tile=${width}x$height frame=${texture.width}x${texture.height} footer=${label.height} top=${texture.top} bottom=${texture.bottom} controls=${label.top}")
        try {
            cam.startPreview()
        } catch (e: Exception) {
            cameraError(e)
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
        if (camera != null || waitingForClock || !isAttachedToWindow || !Webcam.claim(this)) return
        MainActivity.releaseClockCamera()
        val ticket = generation
        waitingForClock = ClockCamera.afterRelease {
            if (waitingForClock && ticket == generation && texture.surfaceTexture === surface) {
                removeCallbacks(releaseTimeout)
                waitingForClock = false
                onSurfaceTextureAvailable(surface, w, h)
            }
        }
        if (waitingForClock) {
            postDelayed(releaseTimeout, 3_000L)
            return
        }
        try {
            val info = Camera.CameraInfo()
            val rear = tile && Webcam.rear
            val facing = if (rear) Camera.CameraInfo.CAMERA_FACING_BACK else Camera.CameraInfo.CAMERA_FACING_FRONT
            val id = (0 until Camera.getNumberOfCameras()).first {
                Camera.getCameraInfo(it, info)
                info.facing == facing
            }
            val cam = Camera.open(id)
            camera = cam
            val screen = (display?.rotation ?: 0) * 90
            rotation = (info.orientation + if (rear) 360 - screen else screen) % 360
            val degrees = if (rear) rotation else (360 - rotation) % 360
            val params = cam.parameters
            val sizes = params.supportedPreviewSizes
            val limit = if (Webcam.active.value) 960 else 1920
            val size = sizes.filter { it.width <= limit && abs(it.width.toFloat()/it.height - 4f/3) < 0.02f }
                .maxByOrNull { it.width } ?: sizes.minBy { abs(it.width - 1280) }
            params.setPreviewSize(size.width, size.height)
            val fixedRate = Webcam.active.value && KernelWebcam.selected &&
                params.supportedPreviewFpsRange?.any { it[0] == 30000 && it[1] == 30000 } == true
            if (fixedRate) params.setPreviewFpsRange(30000, 30000)
            try {
                cam.parameters = params
            } catch (e: RuntimeException) {
                if (!fixedRate) throw e
                // Some HALs reject a supported range in combination with this preview size.
                cam.parameters = cam.parameters.apply { setPreviewSize(size.width, size.height) }
            }
            cam.setDisplayOrientation(degrees)
            frameWidth = if (degrees % 180 == 0) size.width else size.height
            frameHeight = if (degrees % 180 == 0) size.height else size.width
            cam.setPreviewTexture(surface)
            if (Webcam.active.value) stream(true)
            // Wait for the first layout with the camera's aspect ratio before delivering frames.
            pendingStart = true
            requestLayout()
            MonitorLog.add(context, "CAMERA_PREVIEW rear=$rear id=$id size=${frameWidth}x$frameHeight degrees=$degrees")
        } catch (e: Exception) {
            cameraError(e)
        }
    }

    private fun cameraError(e: Exception) {
        close()
        if (Webcam.active.value) Webcam.stop("Нет доступа к камере")
        status(if (e is SecurityException) "Разрешите Линде доступ к камере" else "Камера недоступна")
        MonitorLog.add(context, "FRONT_PREVIEW error=${e.javaClass.simpleName}")
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        lastFrameAt = android.os.SystemClock.elapsedRealtime()
        if (!pendingStart && !started && camera != null) {
            started = true
            if (!tile) status("● Фронтальная")
            changed()
        }
    }
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean { close(); return true }

    fun frame(): Bitmap? {
        if (!started) return null
        val scale = minOf(1f, 1024f / maxOf(frameWidth, frameHeight))
        return texture.getBitmap((frameWidth * scale).roundToInt(), (frameHeight * scale).roundToInt())
    }

    fun close() {
        removeCallbacks(releaseTimeout)
        waitingForClock = false
        lastFrameAt = 0L
        countdown(null)
        generation++
        Webcam.release(this)
        pendingStart = false
        started = false
        camera?.let { cam ->
            runCatching { cam.stopPreview() }
            cam.release()
        }
        camera = null
    }
}
