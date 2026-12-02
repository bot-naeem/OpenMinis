package com.minis.app.display

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.view.WindowManager
import com.minis.app.root.RootShell
import com.minis.core.VirtualDisplayProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Host lifecycle manager for the Root VirtualDisplay.
 * Reuses the active display across turns; never bounces running apps to Display 0.
 */
object VirtualDisplayManager {

    data class Snapshot(
        val active: Boolean = false,
        val displayId: Int = -1,
        val width: Int = 0,
        val height: Int = 0,
        val lastPackage: String? = null,
        val lastError: String? = null,
    )

    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    @Volatile private var port: Int = -1
    @Volatile private var info: VirtualDisplayProtocol.DisplayInfo? = null
    @Volatile private var lastPkg: String? = null

    fun activeDisplayId(): Int = info?.displayId ?: -1

    fun recordPackage(pkg: String?) {
        if (pkg.isNullOrBlank()) return
        lastPkg = pkg
        publish()
    }

    @Synchronized
    fun ensureReady(context: Context, autoPreview: Boolean): VirtualDisplayProtocol.DisplayInfo? {
        val appCtx = context.applicationContext
        val existing = info
        val curPort = port
        if (existing != null && curPort > 0 && (ping(curPort) || ping(curPort))) {
            if (autoPreview) VirtualDisplayPreview.show(appCtx)
            return existing
        }

        stopInternal()
        if (!RootShell.isRootGranted()) {
            publish(lastError = "未获得 Root 权限")
            return null
        }

        val spec = resolveSpec(appCtx)
        val freePort = runCatching {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        }.getOrDefault(-1)
        val apk = appCtx.applicationInfo.sourceDir.orEmpty()
        if (freePort <= 0 || apk.isBlank()) {
            publish(lastError = "无法分配本地端口或定位 APK")
            return null
        }

        val logFile = "/data/local/tmp/minis_nano_vd.log"
        val cmd = "rm -f $logFile; CLASSPATH='${apk.replace("'", "'\\''")}' " +
            "setsid app_process /system/bin com.minis.app.display.VirtualDisplayServer " +
            "$freePort ${spec.width} ${spec.height} ${spec.dpi} </dev/null >$logFile 2>&1 &"
        val launch = RootShell.runSu(cmd, timeoutMs = 5_000L)
        if (launch == null || launch.exitCode != 0) {
            publish(lastError = "启动副屏进程失败: ${launch?.stderr}")
            return null
        }

        val deadline = System.currentTimeMillis() + 4_500L
        var ready: VirtualDisplayProtocol.DisplayInfo? = null
        while (System.currentTimeMillis() < deadline) {
            ready = queryInfo(freePort)
            if (ready != null) break
            try { Thread.sleep(120L) } catch (_: InterruptedException) { break }
        }
        if (ready == null) {
            val tail = RootShell.runSu("cat $logFile 2>/dev/null | tail -n 5", 2000L)?.stdout?.trim().orEmpty()
            publish(lastError = "副屏服务启动超时: $tail")
            return null
        }

        port = freePort
        info = ready
        publish(lastError = null)
        if (autoPreview) VirtualDisplayPreview.show(appCtx)
        return ready
    }

    @Synchronized
    fun stop() {
        VirtualDisplayPreview.hide()
        stopInternal()
        lastPkg = null
        publish(lastError = null)
    }

    fun captureJpeg(maxEdge: Int = 1080, quality: Int = 75): ByteArray? {
        val p = port
        if (p <= 0) return null
        return try {
            connect(p, 4000).use { s ->
                s.getOutputStream().write("CAPTURE $maxEdge $quality\n".toByteArray())
                s.getOutputStream().flush()
                val input = BufferedInputStream(s.getInputStream())
                val len = VirtualDisplayProtocol.parseCaptureHeader(readLine(input)) ?: return null
                val out = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = input.read(out, off, len - off)
                    if (n <= 0) return null
                    off += n
                }
                out
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun captureBitmap(maxEdge: Int = 540, quality: Int = 65): Bitmap? {
        val jpg = captureJpeg(maxEdge, quality) ?: return null
        return BitmapFactory.decodeByteArray(jpg, 0, jpg.size)
    }

    fun injectTap(x: Int, y: Int): Boolean {
        val id = activeDisplayId()
        if (id <= 0) return false
        val cmd = VirtualDisplayProtocol.buildInputCommand(id, "tap", x.toString(), y.toString())
        return RootShell.runSu(cmd, 3000L)?.exitCode == 0
    }

    fun bringToMainScreen(context: Context, pkg: String? = lastPkg): Boolean {
        val target = pkg?.takeIf { it.isNotBlank() } ?: return false
        val comp = runCatching {
            context.packageManager.getLaunchIntentForPackage(target)?.component?.flattenToShortString()
        }.getOrNull()
        val cmd = VirtualDisplayProtocol.buildLaunchCommand(0, target, comp)
        return RootShell.runSu(cmd, 5000L)?.exitCode == 0
    }

    private fun stopInternal() {
        val p = port
        port = -1
        info = null
        if (p > 0) {
            runCatching {
                connect(p, 1500).use { s ->
                    s.getOutputStream().write("STOP\n".toByteArray())
                    s.getOutputStream().flush()
                }
            }
        }
    }

    private fun ping(p: Int): Boolean = runCatching {
        connect(p, 1500).use { s ->
            s.getOutputStream().write("PING\n".toByteArray())
            s.getOutputStream().flush()
            readLine(BufferedInputStream(s.getInputStream())) == "PONG"
        }
    }.getOrDefault(false)

    private fun queryInfo(p: Int): VirtualDisplayProtocol.DisplayInfo? = runCatching {
        connect(p, 1500).use { s ->
            s.getOutputStream().write("INFO\n".toByteArray())
            s.getOutputStream().flush()
            VirtualDisplayProtocol.parseInfoResponse(readLine(BufferedInputStream(s.getInputStream())))
        }
    }.getOrNull()

    private fun connect(p: Int, timeoutMs: Int): Socket = Socket().apply {
        connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), p), timeoutMs)
        soTimeout = timeoutMs
    }

    private fun readLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("UTF-8").trimEnd('\r')
            if (b == '\n'.code) return buf.toString("UTF-8").trimEnd('\r')
            buf.write(b)
        }
    }

    private fun resolveSpec(context: Context): VirtualDisplayProtocol.DisplaySpec {
        return runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dpi = context.resources.displayMetrics.densityDpi
            val (w, h) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                wm.maximumWindowMetrics.bounds.let { it.width() to it.height() }
            } else {
                context.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
            }
            VirtualDisplayProtocol.computeDisplaySpec(w, h, dpi)
        }.getOrDefault(
            VirtualDisplayProtocol.DisplaySpec(
                VirtualDisplayProtocol.DEFAULT_WIDTH,
                VirtualDisplayProtocol.DEFAULT_HEIGHT,
                VirtualDisplayProtocol.DEFAULT_DPI,
            ),
        )
    }

    private fun publish(lastError: String? = _snapshot.value.lastError) {
        val cur = info
        _snapshot.value = Snapshot(
            active = cur != null,
            displayId = cur?.displayId ?: -1,
            width = cur?.width ?: 0,
            height = cur?.height ?: 0,
            lastPackage = lastPkg,
            lastError = lastError,
        )
    }
}
