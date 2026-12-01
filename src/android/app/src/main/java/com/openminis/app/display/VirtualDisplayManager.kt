package com.openminis.app.display

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Process
import android.view.WindowManager
import com.openminis.app.logging.AppLogger
import com.openminis.app.sandbox.RootAccess
import com.openminis.app.ui.overlay.VirtualDisplayPreviewOverlay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Host-side manager for the Root-driven hidden VirtualDisplay.
 *
 * Lifecycle:
 * - Lazy-started on the first [acquire] when enabled + Root is granted.
 * - Reference-counted per agent sessionId; destroyed automatically once the
 *   last session releases or [forceStop] is invoked.
 * - Tracks the last package launched onto the virtual display so Takeover or
 *   the preview window's "Bring to main screen" action can hand the task back
 *   to the physical display seamlessly.
 */
object VirtualDisplayManager {

    private const val TAG = "VirtualDisplayMgr"
    private const val PREF_NAME = "minis_virtual_display_prefs"
    private const val KEY_ENABLED = "virtual_display_enabled"
    private const val KEY_AUTO_PREVIEW = "virtual_display_auto_preview"

    data class Snapshot(
        val active: Boolean = false,
        val displayId: Int = -1,
        val width: Int = 0,
        val height: Int = 0,
        val dpi: Int = 0,
        val activeSessions: Set<String> = emptySet(),
        val lastLaunchedPackage: String? = null,
        val lastError: String? = null,
    )

    private val activeSessions = ConcurrentHashMap.newKeySet<String>()
    private val _snapshot = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()

    @Volatile
    private var currentPort: Int = -1

    @Volatile
    private var currentInfo: VirtualDisplayProtocol.DisplayInfo? = null

    @Volatile
    private var lastLaunchedPackage: String? = null

    fun isEnabled(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (!enabled) {
            forceStop()
        }
    }

    fun isAutoPreviewEnabled(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_PREVIEW, true)
    }

    fun setAutoPreviewEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_PREVIEW, enabled)
            .apply()
    }

    /** True when the user enabled virtual display mode and Root is currently granted. */
    fun shouldUseVirtualDisplay(context: Context): Boolean {
        if (!isEnabled(context)) return false
        if (currentInfo != null && currentPort > 0) return true
        return RootAccess.isRootGranted()
    }

    /** Returns the active displayId if running, or -1 if inactive. */
    fun activeDisplayId(): Int = currentInfo?.displayId ?: -1

    fun activeDisplayInfo(): VirtualDisplayProtocol.DisplayInfo? = currentInfo

    fun recordLaunchedPackage(pkg: String?) {
        if (pkg.isNullOrBlank()) return
        lastLaunchedPackage = pkg
        publishSnapshot()
    }

    /**
     * Acquire the virtual display for [sessionId]. Starts the Root
     * [VirtualDisplayServer] if not yet running. Returns null on failure so
     * callers can gracefully fall back to the physical display.
     */
    @Synchronized
    fun acquire(context: Context, sessionId: String): VirtualDisplayProtocol.DisplayInfo? {
        val appCtx = context.applicationContext
        if (!shouldUseVirtualDisplay(appCtx)) return null

        activeSessions.add(sessionId)

        // Reuse existing server if still responsive (retry once on transient socket hiccup).
        val existing = currentInfo
        val port = currentPort
        if (existing != null && port > 0 && (pingServer(port) || pingServer(port))) {
            publishSnapshot()
            if (isAutoPreviewEnabled(appCtx)) {
                VirtualDisplayPreviewOverlay.show(appCtx)
            }
            return existing
        }

        // Clean up any stale state before launching a fresh server.
        stopServerInternal()

        val spec = resolvePhysicalSpec(appCtx)
        val freePort = pickFreeLoopbackPort()
        if (freePort <= 0) {
            val err = "Failed to allocate loopback port for VirtualDisplayServer"
            AppLogger.warning(TAG, err)
            publishSnapshot(lastError = err)
            activeSessions.remove(sessionId)
            return null
        }
        val apkPath = appCtx.applicationInfo.sourceDir
        if (apkPath.isNullOrBlank()) {
            val err = "Cannot resolve APK path for app_process CLASSPATH"
            AppLogger.warning(TAG, err)
            publishSnapshot(lastError = err)
            activeSessions.remove(sessionId)
            return null
        }

        val logFile = "/data/local/tmp/minis_vd.log"
        val cmd = buildString {
            append("rm -f ").append(logFile).append("; ")
            append("CLASSPATH='").append(apkPath.replace("'", "'\\''")).append("' ")
            append("setsid app_process /system/bin ")
            append("com.openminis.app.display.VirtualDisplayServer ")
            append(freePort).append(' ')
            append(spec.width).append(' ')
            append(spec.height).append(' ')
            append(spec.dpi).append(' ')
            append(Process.myPid())
            append(" </dev/null >").append(logFile).append(" 2>&1 &")
        }

        AppLogger.info(TAG, "Launching VirtualDisplayServer on 127.0.0.1:$freePort (${spec.width}x${spec.height}@${spec.dpi}dpi)")
        val launchRes = RootAccess.runSu(cmd, timeoutMs = 5_000L)
        if (launchRes == null || launchRes.exitCode != 0) {
            val err = "Root app_process launch failed: exit=${launchRes?.exitCode} ${launchRes?.stderr}"
            AppLogger.warning(TAG, err)
            publishSnapshot(lastError = err)
            activeSessions.remove(sessionId)
            return null
        }

        // Poll for socket readiness (up to ~4.5s).
        var info: VirtualDisplayProtocol.DisplayInfo? = null
        val deadline = System.currentTimeMillis() + 4500L
        while (System.currentTimeMillis() < deadline) {
            info = queryInfo(freePort)
            if (info != null) break
            try {
                Thread.sleep(120L)
            } catch (_: InterruptedException) {
                break
            }
        }

        if (info == null) {
            val serverLog = RootAccess.runSu("cat $logFile 2>/dev/null | tail -n 10", 2000L)?.stdout?.trim().orEmpty()
            val err = "VirtualDisplayServer did not become ready (port=$freePort)" +
                if (serverLog.isNotEmpty()) ": $serverLog" else ""
            AppLogger.warning(TAG, err)
            publishSnapshot(lastError = err)
            activeSessions.remove(sessionId)
            return null
        }

        currentPort = freePort
        currentInfo = info
        AppLogger.info(TAG, "VirtualDisplay ready: displayId=${info.displayId} (${info.width}x${info.height}@${info.dpi}dpi)")
        publishSnapshot(lastError = null)

        if (isAutoPreviewEnabled(appCtx)) {
            VirtualDisplayPreviewOverlay.show(appCtx)
        }
        return info
    }

    /**
     * Release the active session lease for [sessionId].
     *
     * Note: We intentionally keep the virtual display alive across consecutive
     * turns (reclaimed automatically by the server's 5-minute idle watchdog or
     * when the user disables the feature / stops the service). Tearing down the
     * VirtualDisplay on every turn end used to cause Android to bounce running
     * tasks back onto the physical display and forced cold restarts every turn.
     */
    @Synchronized
    fun release(sessionId: String) {
        if (!activeSessions.remove(sessionId)) return
        AppLogger.info(TAG, "release session=$sessionId remaining=${activeSessions.size}")
        if (activeSessions.isEmpty()) {
            VirtualDisplayPreviewOverlay.hide()
        }
        publishSnapshot()
    }

    /** Immediately tear down the virtual display and hide its preview window. */
    @Synchronized
    fun forceStop() {
        activeSessions.clear()
        VirtualDisplayPreviewOverlay.hide()
        stopServerInternal()
        lastLaunchedPackage = null
        publishSnapshot()
    }

    /** Capture the latest JPEG frame from the virtual display's ImageReader. */
    fun captureJpeg(maxEdge: Int = 1280, quality: Int = 80): ByteArray? {
        val port = currentPort
        if (port <= 0) return null
        return try {
            connectLoopback(port, timeoutMs = 4000).use { client ->
                val out = client.getOutputStream()
                out.write("CAPTURE $maxEdge $quality\n".toByteArray(Charsets.UTF_8))
                out.flush()

                val input = BufferedInputStream(client.getInputStream())
                val header = readAsciiLine(input) ?: return null
                val len = VirtualDisplayProtocol.parseCaptureHeader(header) ?: return null
                val bytes = ByteArray(len)
                var offset = 0
                while (offset < len) {
                    val read = input.read(bytes, offset, len - offset)
                    if (read <= 0) return null
                    offset += read
                }
                bytes
            }
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "captureJpeg failed: ${t.message}")
            null
        }
    }

    /** Capture the latest frame decoded as a [Bitmap]. */
    fun captureBitmap(maxEdge: Int = 1280, quality: Int = 90): Bitmap? {
        val bytes = captureJpeg(maxEdge, quality) ?: return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    /** Inject a tap directly onto the virtual display (used by interactive preview). */
    fun injectTap(realX: Int, realY: Int): Boolean {
        val displayId = activeDisplayId()
        if (displayId <= 0) return false
        val cmd = VirtualDisplayProtocol.buildInputCommand(displayId, "tap", realX.toString(), realY.toString())
        val res = RootAccess.runSu(cmd, 3000L)
        return res?.exitCode == 0
    }

    /**
     * Move the last launched app (or [packageName]) from the virtual display
     * onto the physical main display (display 0) for human takeover.
     */
    fun bringAppToPhysicalDisplay(context: Context, packageName: String? = lastLaunchedPackage): Boolean {
        val pkg = packageName?.takeIf { it.isNotBlank() } ?: return false
        val component = runCatching {
            context.packageManager.getLaunchIntentForPackage(pkg)?.component?.flattenToShortString()
        }.getOrNull()
        val cmd = if (!component.isNullOrBlank()) {
            "am start --display 0 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $component"
        } else {
            "am start --display 0 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $pkg"
        }
        val res = RootAccess.runSu(cmd, 5000L)
        return res?.exitCode == 0
    }

    private fun stopServerInternal() {
        val port = currentPort
        currentPort = -1
        currentInfo = null
        if (port > 0) {
            runCatching {
                connectLoopback(port, timeoutMs = 1500).use { client ->
                    client.getOutputStream().write("STOP\n".toByteArray(Charsets.UTF_8))
                    client.getOutputStream().flush()
                }
            }
        }
    }

    private fun pingServer(port: Int): Boolean {
        return try {
            connectLoopback(port, timeoutMs = 1500).use { client ->
                client.getOutputStream().write("PING\n".toByteArray(Charsets.UTF_8))
                client.getOutputStream().flush()
                val line = readAsciiLine(BufferedInputStream(client.getInputStream()))
                line == "PONG"
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun queryInfo(port: Int): VirtualDisplayProtocol.DisplayInfo? {
        return try {
            connectLoopback(port, timeoutMs = 1500).use { client ->
                client.getOutputStream().write("INFO\n".toByteArray(Charsets.UTF_8))
                client.getOutputStream().flush()
                val line = readAsciiLine(BufferedInputStream(client.getInputStream()))
                VirtualDisplayProtocol.parseInfoResponse(line)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun pickFreeLoopbackPort(): Int {
        return try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        } catch (_: Throwable) {
            -1
        }
    }

    private fun connectLoopback(port: Int, timeoutMs: Int): Socket {
        return Socket().apply {
            connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), timeoutMs)
            soTimeout = timeoutMs
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString("UTF-8").trimEnd('\r')
            }
            if (b == '\n'.code) {
                return buf.toString("UTF-8").trimEnd('\r')
            }
            buf.write(b)
        }
    }

    private fun resolvePhysicalSpec(context: Context): VirtualDisplayProtocol.DisplaySpec {
        return try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val dpi = context.resources.displayMetrics.densityDpi
            val (w, h) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.maximumWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val dm = context.resources.displayMetrics
                dm.widthPixels to dm.heightPixels
            }
            VirtualDisplayProtocol.computeDisplaySpec(w, h, dpi)
        } catch (_: Throwable) {
            VirtualDisplayProtocol.DisplaySpec(
                VirtualDisplayProtocol.DEFAULT_WIDTH,
                VirtualDisplayProtocol.DEFAULT_HEIGHT,
                VirtualDisplayProtocol.DEFAULT_DPI,
            )
        }
    }

    private fun publishSnapshot(lastError: String? = _snapshot.value.lastError) {
        val info = currentInfo
        _snapshot.value = Snapshot(
            active = info != null,
            displayId = info?.displayId ?: -1,
            width = info?.width ?: 0,
            height = info?.height ?: 0,
            dpi = info?.dpi ?: 0,
            activeSessions = activeSessions.toSet(),
            lastLaunchedPackage = lastLaunchedPackage,
            lastError = lastError,
        )
    }
}
