package com.skycatslab.angelika

import android.content.Context
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bundled EfficientDet-Lite0 detection_metadata_1. uint8 RGB input, postprocessed COCO output. */
internal class ClockPersonDetector(context: Context) : AutoCloseable {
    private val input = ByteBuffer.allocateDirect(320 * 320 * 3)
    private val boxes = arrayOf(Array(25) { FloatArray(4) })
    private val classes = arrayOf(FloatArray(25))
    private val scores = arrayOf(FloatArray(25))
    private val count = FloatArray(1)
    private val outputs = mapOf<Int, Any>(0 to boxes, 1 to classes, 2 to scores, 3 to count)
    private val runtime = context.assets.open("efficientdet_lite0.tflite").use {
        val bytes = it.readBytes()
        val model = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        model.put(bytes).rewind()
        Interpreter(model, Interpreter.Options().setNumThreads(1))
    }

    fun detect(bytes: ByteArray, width: Int, height: Int, rotation: Int): Float {
        try {
            nv21ToRgb(bytes, width, height, rotation, input)
            runtime.runForMultipleInputsOutputs(arrayOf(input), outputs)
            return personScore(boxes[0], classes[0], scores[0], count[0].toInt())
        } finally {
            input.clear()
            while (input.hasRemaining()) input.putLong(0L)
        }
    }

    override fun close() = runtime.close()
}

/** Scale the full front sensor, including the edges. NV21 chroma pairs are V then U. */
internal fun nv21ToRgb(data: ByteArray, width: Int, height: Int, rotation: Int, rgb: ByteBuffer) {
    require(rotation == 0 || rotation == 90 || rotation == 180 || rotation == 270)
    rgb.clear()
    for (row in 0 until 320) {
        for (col in 0 until 320) {
            val x = when (rotation) { 90 -> row; 180 -> 319 - col; 270 -> 319 - row; else -> col } * width / 320
            val y = when (rotation) { 90 -> 319 - col; 180 -> 319 - row; 270 -> col; else -> row } * height / 320
            val uv = width * height + (y / 2) * width + (x and -2)
            val v = (data[uv].toInt() and 255) - 128
            val u = (data[uv + 1].toInt() and 255) - 128
            val luma = 298 * ((data[y * width + x].toInt() and 255) - 16).coerceAtLeast(0) + 128
            rgb.put(((luma + 409 * v) shr 8).coerceIn(0, 255).toByte())
            rgb.put(((luma - 100 * u - 208 * v) shr 8).coerceIn(0, 255).toByte())
            rgb.put(((luma + 516 * u) shr 8).coerceIn(0, 255).toByte())
        }
    }
    rgb.rewind()
}
