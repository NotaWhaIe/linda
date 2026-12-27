package com.skycatslab.angelika

import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlin.concurrent.thread

internal object PanelFrame {
    const val MAX_BYTES = 6 * 1024 * 1024
    // On Android 10 AnimatedImageTh cannot call JNI to read a Java byte array.
    // A direct buffer lets Skia read every frame from native memory.
    fun read(input: DataInputStream): ByteBuffer {
        require(input.readInt() == 0x4c504e31) // LPN1
        val length = input.readInt()
        require(length in 1..MAX_BYTES)
        val buffer = ByteBuffer.allocateDirect(length)
        val chunk = ByteArray(minOf(32 * 1024, length))
        while (buffer.hasRemaining()) {
            val n = minOf(chunk.size, buffer.remaining())
            input.readFully(chunk, 0, n)
            buffer.put(chunk, 0, n)
        }
        buffer.flip()
        return buffer
    }

    fun checkSize(width: Int, height: Int) =
        width in 1..1920 && height in 1..1920 && width.toLong() * height <= 2_073_600
}

/** A single in-memory preview. Only the paired, debuggable build has this pipe. */
internal object DeskPanel {
    class Item(val image: Drawable?, val received: Long = SystemClock.elapsedRealtime())
    val item = mutableStateOf<Item?>(null)
    private var started = false

    @Synchronized fun start(cache: File) {
        if (started || !BuildConfig.DEBUG) return
        started = true
        val path = File(cache, "panel.pipe").path
        thread(name = "LindaPanel", isDaemon = true) {
            while (true) {
                try {
                    if (!File(path).exists()) Os.mkfifo(path, 384)
                    check(OsConstants.S_ISFIFO(Os.lstat(path).st_mode))
                    // Sleep in open until one sender connects. A disconnect ends this frame.
                    val fd = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 0)
                    try {
                        val bytes = PanelFrame.read(DataInputStream(FileInputStream(fd)))
                        val source = ImageDecoder.createSource(bytes)
                        val drawable = ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                            require(PanelFrame.checkSize(info.size.width, info.size.height))
                            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        }
                        if (drawable is AnimatedImageDrawable) drawable.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                        item.value = Item(drawable)
                    } catch (_: Exception) {
                        item.value = Item(null)
                    } finally {
                        Os.close(fd)
                    }
                } catch (_: Exception) {
                    Thread.sleep(3000)
                }
            }
        }
    }
}

@Composable
private fun PanelImage(image: Drawable) {
    key(image) {
        AndroidView(factory = { context ->
            ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageDrawable(image)
                (image as? AnimatedImageDrawable)?.start()
            }
        }, modifier = Modifier.fillMaxSize(), onRelease = { view ->
            if (image.callback === view) {
                (image as? AnimatedImageDrawable)?.stop()
                view.setImageDrawable(null)
            }
        })
    }
}

@Composable
internal fun DeskPanelTile(modifier: Modifier, active: Boolean, open: () -> Unit) {
    val item = DeskPanel.item.value
    Box(modifier.background(Color(0xff154248))
        .semantics { contentDescription = "Экран ПК" }.clickable(onClick = open),
        contentAlignment = Alignment.Center) {
        if (item?.image != null && active) PanelImage(item.image)
        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Экран ПК", color = Color.White, fontSize = 17.sp)
            Text(if (item == null) "Открыть" else if (item.image == null) "Ошибка файла" else "Просмотр",
                color = Color(0xffa6e4dc), fontSize = 13.sp)
        }
    }
}

@Composable
internal fun ExpandedDeskPanel(close: () -> Unit) {
    val item = DeskPanel.item.value
    BackHandler(onBack = close)
    Box(Modifier.fillMaxSize().background(Color(0xff060c14)).clickable(onClick = close),
        contentAlignment = Alignment.Center) {
        if (item?.image != null) PanelImage(item.image)
        else Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (item == null) "Экран ПК" else "Не удалось открыть файл",
                color = Color.White, fontSize = 25.sp)
            Spacer(Modifier.height(12.dp))
            Text("На компьютере выберите файл в Проводнике.\nПравая кнопка мыши → Отправить → Линда\n\nФото, GIF, WebP или видео до 10 секунд без звука.",
                color = Color(0xffb4d7e7), fontSize = 16.sp, textAlign = TextAlign.Center)
        }
        Row(Modifier.align(Alignment.TopEnd).background(Color(0xaa142435))) {
            if (item != null) TextButton(onClick = { DeskPanel.item.value = null; close() }) {
                Text("Удалить", color = Color.White)
            }
            TextButton(onClick = close) { Text("Свернуть", color = Color.White) }
        }
    }
}
