package com.minis.app.display

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.system.Os
import android.view.Surface
import com.minis.core.VirtualDisplayProtocol
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Standalone privileged VirtualDisplay server launched via Root `app_process`.
 * Drops to UID 1000 (system), creates a TRUSTED + DESTROY_CONTENT_ON_REMOVAL
 * virtual display, and serves JPEG frames over `127.0.0.1:<port>`.
 */
object VirtualDisplayServer {

    private const val DISPLAY_NAME = "MinisNanoDisplay"
    private const val IDLE_TIMEOUT_MS = 5 * 60 * 1000L

    private val running = AtomicBoolean(true)
    private val lastActivityMs = AtomicLong(System.currentTimeMillis())
    private val latestBitmap = AtomicReference<Bitmap?>(null)
    private val frameLock = Any()
    private val readerLock = Any()

    @Suppress("DEPRECATION")
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 4) kotlin.system.exitProcess(2)
        if (Process.myUid() == 0) {
            runCatching { Os.setgid(1000) }
            runCatching { Os.setuid(1000) }
        }
        val port = args[0].toIntOrNull()?.coerceIn(1024, 65535) ?: kotlin.system.exitProcess(2)
        val width = args[1].toIntOrNull()?.coerceIn(360, 2160) ?: VirtualDisplayProtocol.DEFAULT_WIDTH
        val height = args[2].toIntOrNull()?.coerceIn(640, 4096) ?: VirtualDisplayProtocol.DEFAULT_HEIGHT
        val dpi = args[3].toIntOrNull()?.coerceIn(160, 480) ?: VirtualDisplayProtocol.DEFAULT_DPI

        runCatching { if (Looper.getMainLooper() == null) Looper.prepareMainLooper() }

        val imageThread = HandlerThread("NanoVDisplayImg").apply { start() }
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ drainLatest(it, width, height) }, Handler(imageThread.looper))

        val vd = try {
            createDisplay(width, height, dpi, reader.surface)
        } catch (t: Throwable) {
            System.err.println("CreateVirtualDisplay failed: ${t.message}")
            reader.close()
            imageThread.quitSafely()
            kotlin.system.exitProcess(1)
        }

        val displayId = vd.display?.displayId ?: -1
        if (displayId <= 0) kotlin.system.exitProcess(1)

        val server = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1")).apply { reuseAddress = true }
        lastActivityMs.set(System.currentTimeMillis())
        Thread({
            while (running.get()) {
                try { Thread.sleep(5_000L) } catch (_: InterruptedException) { break }
                if (System.currentTimeMillis() - lastActivityMs.get() > IDLE_TIMEOUT_MS) {
                    running.set(false)
                    runCatching { server.close() }
                    break
                }
            }
        }, "NanoVDisplayWatchdog").apply { isDaemon = true; start() }

        println("READY $displayId $width $height $dpi")
        System.out.flush()

        try {
            while (running.get()) {
                val client = try { server.accept() } catch (_: Throwable) {
                    if (!running.get()) break else continue
                }
                handleClient(client, displayId, width, height, dpi, reader)
            }
        } finally {
            running.set(false)
            runCatching { server.close() }
            runCatching { vd.release() }
            runCatching { reader.close() }
            runCatching { imageThread.quitSafely() }
            synchronized(frameLock) { latestBitmap.getAndSet(null)?.recycle() }
        }
        kotlin.system.exitProcess(0)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun createDisplay(w: Int, h: Int, dpi: Int, surface: Surface): VirtualDisplay {
        val at = Class.forName("android.app.ActivityThread")
        val sysMain = at.getDeclaredMethod("systemMain").invoke(null)
        val sysCtx = at.getDeclaredMethod("getSystemContext").invoke(sysMain) as Context
        val dm = sysCtx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val flags = VirtualDisplayProtocol.TRUSTED_DISPLAY_FLAGS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                val cfg = VirtualDisplayConfig.Builder(DISPLAY_NAME, w, h, dpi)
                    .setSurface(surface).setFlags(flags).build()
                dm.createVirtualDisplay(cfg, null, null)
            }.getOrNull()?.let { return it }
        }
        return dm.createVirtualDisplay(DISPLAY_NAME, w, h, dpi, surface, flags)
            ?: throw IllegalStateException("createVirtualDisplay returned null")
    }

    private fun drainLatest(reader: ImageReader, expectedW: Int, expectedH: Int) {
        synchronized(readerLock) {
            var img: Image? = null
            try {
                img = reader.acquireLatestImage() ?: return
                val plane = img.planes[0]
                val strideW = expectedW + (plane.rowStride - plane.pixelStride * expectedW) / plane.pixelStride
                val raw = Bitmap.createBitmap(strideW, expectedH, Bitmap.Config.ARGB_8888)
                raw.copyPixelsFromBuffer(plane.buffer)
                val cropped = if (strideW != expectedW) {
                    Bitmap.createBitmap(raw, 0, 0, expectedW, expectedH).also { raw.recycle() }
                } else raw
                synchronized(frameLock) {
                    val old = latestBitmap.getAndSet(cropped)
                    if (old != null && old !== cropped && !old.isRecycled) old.recycle()
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { img?.close() }
            }
        }
    }

    private fun handleClient(
        client: Socket,
        displayId: Int,
        width: Int,
        height: Int,
        dpi: Int,
        reader: ImageReader,
    ) {
        lastActivityMs.set(System.currentTimeMillis())
        try {
            client.soTimeout = 5000
            val line = BufferedReader(InputStreamReader(client.inputStream, Charsets.UTF_8)).readLine()?.trim() ?: return
            val parts = line.split(Regex("\\s+"))
            val out = client.outputStream
            when (parts.firstOrNull()?.uppercase()) {
                "PING" -> out.write("PONG\n".toByteArray())
                "INFO" -> out.write("OK $displayId $width $height $dpi\n".toByteArray())
                "CAPTURE" -> {
                    val maxEdge = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(160, 2160) ?: 1080
                    val quality = parts.getOrNull(2)?.toIntOrNull()?.coerceIn(10, 100) ?: 75
                    drainLatest(reader, width, height)
                    val jpg = encodeFrame(maxEdge, quality, width, height)
                    if (jpg != null) {
                        out.write("OK ${jpg.size}\n".toByteArray())
                        out.write(jpg)
                    } else {
                        out.write("ERR no_frame\n".toByteArray())
                    }
                }
                "STOP" -> {
                    out.write("OK\n".toByteArray())
                    running.set(false)
                }
                else -> out.write("ERR unknown\n".toByteArray())
            }
            out.flush()
        } catch (_: Throwable) {
        } finally {
            runCatching { client.close() }
        }
    }

    private fun encodeFrame(maxEdge: Int, quality: Int, w: Int, h: Int): ByteArray? {
        val snap = synchronized(frameLock) {
            val cur = latestBitmap.get()
            if (cur != null && !cur.isRecycled) cur.copy(Bitmap.Config.ARGB_8888, false)
            else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.parseColor("#111318")) }
        }
        return try {
            val scaled = if (snap.width > maxEdge || snap.height > maxEdge) {
                val s = maxEdge.toFloat() / maxOf(snap.width, snap.height)
                Bitmap.createScaledBitmap(snap, (snap.width * s).roundToInt().coerceAtLeast(1), (snap.height * s).roundToInt().coerceAtLeast(1), true)
                    .also { if (it !== snap) snap.recycle() }
            } else snap
            ByteArrayOutputStream().use { baos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                scaled.recycle()
                baos.toByteArray()
            }
        } catch (_: Throwable) {
            if (!snap.isRecycled) snap.recycle()
            null
        }
    }
}
