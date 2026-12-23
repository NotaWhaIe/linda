@file:Suppress("DEPRECATION")
package com.skycatslab.angelika

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs

/** Local clock sensor. No FrontPreview, Webcam buffers, JPEGs or network operations. */
internal class ClockCamera(
    private val context: Context,
    private val rotation: () -> Int,
    private val onScore: (Float) -> Long,
    private val onFailure: () -> Unit
) {
    companion object {
        private fun worker(name: String) = Handler(
            HandlerThread(name, Process.THREAD_PRIORITY_BACKGROUND).apply { start() }.looper
        )
        private val main = Handler(Looper.getMainLooper())
        private val cameraThread by lazy { worker("ClockCamera") }
        private val analysis by lazy { worker("ClockDetector") }
        private var closing = 0
        val releasing get() = closing > 0

        /** Called on the main thread after stopping observation. Never block USB polling. */
        fun afterRelease(resume: () -> Unit): Boolean {
            if (closing == 0) return false
            cameraThread.post { main.post(resume) }
            return true
        }
    }

    @Volatile private var closed = false
    // Each resource lives on its own worker. Camera release does not wait for inference.
    private var camera: Camera? = null
    private var surface: SurfaceTexture? = null
    private var detector: ClockPersonDetector? = null
    private var width = 0
    private var height = 0
    private var orientation = 0
    private var samples = 0
    private val scene = SceneChange()
    private var nextFullScan = 0L
    private var computeMs = 0L
    private val timeout = Runnable { fail("timeout") }
    private val sample = Runnable { requestFrame() }

    fun start() {
        main.postDelayed(timeout, 8_000L)
        cameraThread.post {
            guarded {
                val info = Camera.CameraInfo()
                val id = (0 until Camera.getNumberOfCameras()).first {
                    Camera.getCameraInfo(it, info)
                    info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
                }
                orientation = info.orientation
                val cam = Camera.open(id)
                camera = cam
                if (closed) return@guarded
                cam.setErrorCallback { _, _ -> fail("HAL") }
                val params = cam.parameters
                val size = params.supportedPreviewSizes.minBy {
                    abs(it.width - 320) + abs(it.height - 240)
                }
                params.setPreviewSize(size.width, size.height)
                params.previewFormat = ImageFormat.NV21
                params.supportedPreviewFpsRange?.filter { it[1] >= 10_000 }
                    ?.minByOrNull { it[1] }?.let { params.setPreviewFpsRange(it[0], it[1]) }
                cam.parameters = params
                val actual = cam.parameters
                check(actual.previewFormat == ImageFormat.NV21)
                width = actual.previewSize.width
                height = actual.previewSize.height
                surface = SurfaceTexture(false)
                cam.setPreviewTexture(surface)
                if (closed) return@guarded
                cam.startPreview()
                main.post { if (!closed) main.postDelayed(sample, 650L) }
            }
        }
    }

    private fun requestFrame() {
        if (closed) return
        val degrees = (orientation + rotation() * 90) % 360
        cameraThread.post {
            guarded {
                camera?.setOneShotPreviewCallback { data, source ->
                    if (data == null) return@setOneShotPreviewCallback
                    if (closed || camera !== source) {
                        data.fill(0)
                        return@setOneShotPreviewCallback
                    }
                    analysis.post {
                        try {
                            guarded analyze@{
                                val start = SystemClock.elapsedRealtime()
                                val changed = scene.changed(data, width, height)
                                if (!changed && start < nextFullScan) {
                                    main.post { if (!closed) main.postDelayed(sample, ClockPresence.DARK_POLL_MS) }
                                    return@analyze
                                }
                                val engine = detector ?: ClockPersonDetector(context).also { detector = it }
                                val score = engine.detect(data, width, height, degrees)
                                check(score in 0f..1f)
                                computeMs += SystemClock.elapsedRealtime() - start
                                if (++samples == 1 || samples % 120 == 0)
                                    Log.i("LindaClock", "samples=$samples meanMs=${computeMs / samples} size=${width}x$height rotation=$degrees")
                                main.post {
                                    if (!closed) {
                                        main.removeCallbacks(timeout)
                                        main.postDelayed(timeout, 8_000L)
                                        val delay = onScore(score)
                                        nextFullScan = if (delay == ClockPresence.DARK_POLL_MS)
                                            SystemClock.elapsedRealtime() + 3_600L else 0L
                                        main.postDelayed(sample, delay)
                                    }
                                }
                            }
                        } finally {
                            data.fill(0)
                        }
                    }
                }
            }
        }
    }

    private inline fun guarded(action: () -> Unit) {
        if (closed) return
        try {
            action()
        } catch (e: Exception) {
            fail(e.javaClass.simpleName)
        } catch (e: LinkageError) {
            fail(e.javaClass.simpleName)
        }
    }

    private fun fail(reason: String) {
        main.post {
            if (!closed) {
                Log.w("LindaClock", "camera unavailable: $reason")
                close()
                onFailure()
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(timeout)
        main.removeCallbacks(sample)
        closing++
        cameraThread.post {
            runCatching { camera?.stopPreview() }
            runCatching { camera?.release() }
            camera = null
            surface?.release()
            surface = null
            main.post { closing-- }
        }
        analysis.post {
            detector?.close()
            detector = null
        }
    }
}
