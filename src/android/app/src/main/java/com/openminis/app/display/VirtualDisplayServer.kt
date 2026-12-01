package com.openminis.app.display

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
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
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Privileged standalone process invoked via Root `app_process`:
 *
 *   su -c "CLASSPATH=<apk> app_process /system/bin \
 *     com.openminis.app.display.VirtualDisplayServer <port> <width> <height> <dpi> <hostPid>"
 *
 * Drops from UID 0 (root) to UID 1000 (system) before touching Binder so that
 * `DisplayManagerService` accepts `ActivityThread.systemMain().systemContext`
 * (`opPackageName = "android"`) without throwing `SecurityException: packageName
 * must match the calling uid`. Serves low-latency JPEG frames over loopback
 * TCP (`127.0.0.1:<port>`) to avoid SELinux UNIX-socket cross-domain denials.
 */
object VirtualDisplayServer {

    private const val DISPLAY_NAME = "MinisVirtualDisplay"
    private const val IDLE_TIMEOUT_MS = 5 * 60 * 1000L // 5 min inactivity auto-reclaim

    private val running = AtomicBoolean(true)
    private val lastActivityMs = AtomicLong(System.currentTimeMillis())
    private val latestBitmap = AtomicReference<Bitmap?>(null)
    private val frameLock = Any()
    private val readerLock = Any()

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 5) {
            System.err.println("Usage: VirtualDisplayServer <port> <width> <height> <dpi> <hostPid>")
            kotlin.system.exitProcess(2)
        }

        // Drop from UID 0 (root) to UID 1000 (system) BEFORE initializing ActivityThread
        // or Binder, so DisplayManagerService's callingUid == opPackageName ("android")
        // check succeeds on Android 12–16 across Magisk, KernelSU, and APatch.
        if (Process.myUid() == 0) {
            try {
                Os.setgid(1000)
                Os.setuid(1000)
            } catch (t: Throwable) {
                System.err.println("Warning: failed to drop uid to 1000: ${t.message}")
            }
        }

        val port = args[0].toIntOrNull()?.coerceIn(1024, 65535) ?: run {
            System.err.println("Invalid port: ${args[0]}")
            kotlin.system.exitProcess(2)
        }
        val width = args[1].toIntOrNull()?.coerceIn(360, 2160) ?: VirtualDisplayProtocol.DEFAULT_WIDTH
        val height = args[2].toIntOrNull()?.coerceIn(640, 4096) ?: VirtualDisplayProtocol.DEFAULT_HEIGHT
        val dpi = args[3].toIntOrNull()?.coerceIn(160, 480) ?: VirtualDisplayProtocol.DEFAULT_DPI
        val hostPid = args[4].toIntOrNull() ?: -1

        try {
            if (Looper.getMainLooper() == null) {
                @Suppress("DEPRECATION")
                Looper.prepareMainLooper()
            }
        } catch (_: Throwable) {}

        val imageThread = HandlerThread("MinisVDisplayImage").apply { start() }
        val imageHandler = Handler(imageThread.looper)

        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader.setOnImageAvailableListener({ reader ->
            drainLatestImage(reader, width, height)
        }, imageHandler)

        val virtualDisplay = try {
            createTrustedVirtualDisplay(width, height, dpi, imageReader.surface)
        } catch (t: Throwable) {
            System.err.println("Failed to create VirtualDisplay: ${t.javaClass.simpleName}: ${t.message}")
            t.printStackTrace(System.err)
            imageReader.close()
            imageThread.quitSafely()
            kotlin.system.exitProcess(1)
        }

        val displayId = virtualDisplay.display?.displayId ?: -1
        if (displayId <= 0) {
            System.err.println("VirtualDisplay returned invalid displayId=$displayId")
            runCatching { virtualDisplay.release() }
            imageReader.close()
            imageThread.quitSafely()
            kotlin.system.exitProcess(1)
        }

        val serverSocket = try {
            ServerSocket(port, 8, InetAddress.getByName("127.0.0.1")).apply {
                reuseAddress = true
            }
        } catch (t: Throwable) {
            System.err.println("Failed to bind 127.0.0.1:$port: ${t.message}")
            runCatching { virtualDisplay.release() }
            imageReader.close()
            imageThread.quitSafely()
            kotlin.system.exitProcess(1)
        }

        // Idle-timeout watchdog: avoids /proc/<hostPid> which is invisible under
        // Android's hidepid=2 mount once we drop to UID 1000 (system).
        lastActivityMs.set(System.currentTimeMillis())
        Thread({
            while (running.get()) {
                try {
                    Thread.sleep(5_000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (System.currentTimeMillis() - lastActivityMs.get() > IDLE_TIMEOUT_MS) {
                    running.set(false)
                    runCatching { serverSocket.close() }
                    break
                }
            }
        }, "MinisVDisplayWatchdog").apply {
            isDaemon = true
            start()
        }

        println("READY $displayId $width $height $dpi")
        System.out.flush()

        try {
            while (running.get()) {
                val client: Socket = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }
                handleClient(client, displayId, width, height, dpi, imageReader)
            }
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            runCatching { virtualDisplay.release() }
            runCatching { imageReader.close() }
            runCatching { imageThread.quitSafely() }
            synchronized(frameLock) {
                latestBitmap.getAndSet(null)?.recycle()
            }
        }
        kotlin.system.exitProcess(0)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun createTrustedVirtualDisplay(
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
    ): VirtualDisplay {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val systemMain = activityThreadClass.getDeclaredMethod("systemMain").invoke(null)
        val systemContext = activityThreadClass.getDeclaredMethod("getSystemContext")
            .invoke(systemMain) as Context

        val dm = systemContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val flags = VirtualDisplayProtocol.TRUSTED_DISPLAY_FLAGS

        // Android 14+ (API 34+): public DisplayManager.createVirtualDisplay(VirtualDisplayConfig, Handler, Callback).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val builder = VirtualDisplayConfig.Builder(DISPLAY_NAME, width, height, dpi)
                    .setSurface(surface)
                    .setFlags(flags)
                val config = builder.build()
                val vd = dm.createVirtualDisplay(config, null, null)
                if (vd != null) return vd
            } catch (t: Throwable) {
                System.err.println("VirtualDisplayConfig path failed, trying legacy overload: ${t.message}")
            }
        }

        val vd = dm.createVirtualDisplay(DISPLAY_NAME, width, height, dpi, surface, flags)
            ?: throw IllegalStateException("DisplayManager.createVirtualDisplay returned null")
        return vd
    }

    private fun drainLatestImage(reader: ImageReader, expectedW: Int, expectedH: Int) {
        synchronized(readerLock) {
            var image: Image? = null
            try {
                image = reader.acquireLatestImage() ?: return
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * expectedW
                val strideWidth = expectedW + rowPadding / pixelStride

                val raw = Bitmap.createBitmap(strideWidth, expectedH, Bitmap.Config.ARGB_8888)
                raw.copyPixelsFromBuffer(buffer)

                val cropped = if (strideWidth != expectedW) {
                    Bitmap.createBitmap(raw, 0, 0, expectedW, expectedH).also { raw.recycle() }
                } else {
                    raw
                }

                synchronized(frameLock) {
                    val old = latestBitmap.getAndSet(cropped)
                    if (old != null && old !== cropped && !old.isRecycled) {
                        old.recycle()
                    }
                }
            } catch (_: Throwable) {
                // Frame drop is harmless; next frame will replace it.
            } finally {
                runCatching { image?.close() }
            }
        }
    }

    private fun handleClient(
        client: Socket,
        displayId: Int,
        width: Int,
        height: Int,
        dpi: Int,
        imageReader: ImageReader,
    ) {
        lastActivityMs.set(System.currentTimeMillis())
        try {
            client.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(client.inputStream, Charsets.UTF_8))
            val out: OutputStream = client.outputStream
            val line = reader.readLine()?.trim() ?: return
            val parts = line.split(Regex("\\s+"))
            when (parts.firstOrNull()?.uppercase()) {
                "PING" -> {
                    out.write("PONG\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                "INFO" -> {
                    out.write("OK $displayId $width $height $dpi\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                "CAPTURE" -> {
                    val maxEdge = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(160, 2160) ?: 1280
                    val quality = parts.getOrNull(2)?.toIntOrNull()?.coerceIn(10, 100) ?: 80
                    // Try draining any queued frame right before encoding.
                    drainLatestImage(imageReader, width, height)
                    val jpeg = encodeLatestFrame(maxEdge, quality, width, height)
                    if (jpeg != null) {
                        out.write("OK ${jpeg.size}\n".toByteArray(Charsets.UTF_8))
                        out.write(jpeg)
                        out.flush()
                    } else {
                        out.write("ERR no_frame\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                }
                "STOP" -> {
                    out.write("OK\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                    running.set(false)
                }
                else -> {
                    out.write("ERR unknown_command\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { client.close() }
        }
    }

    private fun encodeLatestFrame(maxEdge: Int, quality: Int, width: Int, height: Int): ByteArray? {
        val snapshot: Bitmap = synchronized(frameLock) {
            val cur = latestBitmap.get()
            if (cur != null && !cur.isRecycled) {
                cur.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                // Before the first app draws onto the virtual display, emit a clean dark frame
                // instead of failing capture so preview / initial screen_view stays responsive.
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(android.graphics.Color.parseColor("#111318"))
                }
            }
        }

        return try {
            val scaled = if (snapshot.width > maxEdge || snapshot.height > maxEdge) {
                val scale = maxEdge.toFloat() / maxOf(snapshot.width, snapshot.height).toFloat()
                val sw = (snapshot.width * scale).roundToInt().coerceAtLeast(1)
                val sh = (snapshot.height * scale).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(snapshot, sw, sh, true).also {
                    if (it !== snapshot) snapshot.recycle()
                }
            } else {
                snapshot
            }
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            scaled.recycle()
            baos.toByteArray()
        } catch (_: Throwable) {
            if (!snapshot.isRecycled) snapshot.recycle()
            null
        }
    }
}
