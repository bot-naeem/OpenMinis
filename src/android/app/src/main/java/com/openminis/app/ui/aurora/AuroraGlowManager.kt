package com.openminis.app.ui.aurora

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import com.openminis.app.logging.AppLogger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class AuroraState {
    IDLE,
    THINKING,
    EXECUTING,
    PAUSED,
    COMPLETED,
    LISTENING,
    INTERVENTION
}

/**
 * Interface for components that must synchronize with the screenshot shutter blink.
 */
interface ShutterBlinkListener {
    fun onShutterHide()
    fun onShutterRestore()
}

/**
 * Singleton manager for the non-intrusive full-screen Aurora Edge Glow overlay.
 *
 * Implements:
 * 1. Reference-counted session leases for concurrent tasks.
 * 2. Complete touch pass-through (FLAG_NOT_TOUCHABLE).
 * 3. Shutter Blink: instantaneous 0-alpha hide during physical screen capture to ensure
 *    the vision model perceives 100% pure, uncolored native screenshots.
 * 4. Crash recovery detection on cold boot.
 */
object AuroraGlowManager {

    private const val TAG = "AuroraGlowManager"
    const val PREF_NAME = "minis_interference_prefs"
    const val KEY_AURORA_ACTIVE = "aurora_glow_active"

    private val activeSessions = ConcurrentHashMap.newKeySet<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isAttached = AtomicBoolean(false)
    private val shutterListeners = CopyOnWriteArrayList<ShutterBlinkListener>()

    @Volatile
    private var glowView: AuroraGlowView? = null

    @Volatile
    private var windowManager: WindowManager? = null

    @Volatile
    private var layoutParams: WindowManager.LayoutParams? = null

    private var displayListener: DisplayManager.DisplayListener? = null

    private var displayManager: DisplayManager? = null

    fun registerShutterListener(listener: ShutterBlinkListener) {
        if (!shutterListeners.contains(listener)) {
            shutterListeners.add(listener)
        }
    }

    fun unregisterShutterListener(listener: ShutterBlinkListener) {
        shutterListeners.remove(listener)
    }

    val activeSessionCount: Int get() = activeSessions.size
    val isShowing: Boolean get() = isAttached.get()

    /**
     * Acquire Aurora Edge Glow for [sessionId].
     * Adds session to active set and attaches the edge glow overlay if permissions allow.
     */
    @Synchronized
    fun acquire(
        context: Context,
        sessionId: String,
        state: AuroraState = AuroraState.EXECUTING
    ): Boolean {
        activeSessions.add(sessionId)
        AppLogger.info(TAG, "acquire session=$sessionId activeCount=${activeSessions.size} state=$state")

        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (shouldSaveActive(sp.contains(KEY_AURORA_ACTIVE))) {
            sp.edit().putBoolean(KEY_AURORA_ACTIVE, true).commit()
        }

        return showInternal(context, state)
    }

    /**
     * Update the visual animation state (THINKING, EXECUTING, PAUSED, COMPLETED).
     */
    fun setState(state: AuroraState) {
        mainHandler.post {
            glowView?.setState(state)
        }
    }

    /**
     * Release Aurora Edge Glow for [sessionId].
     * When all active sessions have finished, automatically hides the overlay.
     */
    @Synchronized
    fun release(context: Context, sessionId: String): Boolean {
        activeSessions.remove(sessionId)
        AppLogger.info(TAG, "release session=$sessionId remaining=${activeSessions.size}")

        if (activeSessions.isEmpty()) {
            val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            sp.edit().remove(KEY_AURORA_ACTIVE).commit()
            return hideInternal(context)
        }
        return true
    }

    /**
     * Force-hide and detach the glow view immediately.
     */
    @Synchronized
    fun forceRestore(context: Context, reason: String = "forced"): Boolean {
        activeSessions.clear()
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        sp.edit().remove(KEY_AURORA_ACTIVE).commit()
        AppLogger.info(TAG, "forceRestore (reason=$reason)")
        return hideInternal(context)
    }

    /**
     * Cold-start crash recovery check. Called during Application.onCreate().
     */
    fun checkCrashRecovery(context: Context) {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (sp.contains(KEY_AURORA_ACTIVE)) {
            AppLogger.warning(TAG, "Crash recovery detected lingering aurora glow state. Cleaning up...")
            forceRestore(context, reason = "crash_recovery")
        }
    }

    /**
     * Shutter Blink: instantly hide overlay and all registered intervention overlays before physical screen capture.
     * Blocks up to [timeoutMs] to ensure main thread has applied alpha = 0.
     */
    fun hideForShutter(timeoutMs: Long = 40L) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            glowView?.setShutterHidden(true)
            for (listener in shutterListeners) {
                try { listener.onShutterHide() } catch (_: Throwable) {}
            }
        } else {
            val latch = CountDownLatch(1)
            mainHandler.post {
                try {
                    glowView?.setShutterHidden(true)
                    for (listener in shutterListeners) {
                        try { listener.onShutterHide() } catch (_: Throwable) {}
                    }
                } finally {
                    latch.countDown()
                }
            }
            try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {}
        }
    }

    /**
     * Shutter Blink: restore overlay alpha and intervention overlays after physical screen capture completes.
     */
    fun restoreAfterShutter() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            glowView?.setShutterHidden(false)
            for (listener in shutterListeners) {
                try { listener.onShutterRestore() } catch (_: Throwable) {}
            }
        } else {
            mainHandler.post {
                glowView?.setShutterHidden(false)
                for (listener in shutterListeners) {
                    try { listener.onShutterRestore() } catch (_: Throwable) {}
                }
            }
        }
    }

    internal fun shouldSaveActive(alreadySaved: Boolean): Boolean {
        return !alreadySaved
    }

    private fun showInternal(context: Context, state: AuroraState): Boolean {
        if (!hasOverlayPermission(context)) {
            // Attempt root auto-grant if host root privilege is active
            tryAutoGrantOverlayWithRoot(context)
        }
        if (!hasOverlayPermission(context)) {
            AppLogger.warning(TAG, "Cannot show Aurora glow: SYSTEM_ALERT_WINDOW permission not granted")
            return false
        }

        mainHandler.post {
            try {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
                windowManager = wm

                if (!isAttached.get()) {
                    val view = AuroraGlowView(context.applicationContext)
                    view.setState(state)

                    val (screenW, screenH) = getPhysicalScreenBounds(context)

                    val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    } else {
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.TYPE_PHONE
                    }

                    val params = WindowManager.LayoutParams(
                        screenW,
                        screenH,
                        type,
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                        x = 0
                        y = 0
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            @Suppress("DEPRECATION")
                            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                        }
                    }

                    wm.addView(view, params)
                    glowView = view
                    layoutParams = params
                    isAttached.set(true)
                    registerDisplayListener(context)
                    AppLogger.info(TAG, "Aurora glow attached successfully")
                } else {
                    glowView?.setState(state)
                }
            } catch (e: Exception) {
                AppLogger.warning(TAG, "Failed to attach Aurora glow: ${e.message}")
            }
        }
        return true
    }

    private fun hideInternal(context: Context): Boolean {
        mainHandler.post {
            try {
                val wm = windowManager ?: context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                val view = glowView
                if (wm != null && view != null && isAttached.get()) {
                    wm.removeView(view)
                    AppLogger.info(TAG, "Aurora glow detached successfully")
                }
            } catch (e: Exception) {
                AppLogger.warning(TAG, "Error removing Aurora glow view: ${e.message}")
            } finally {
                glowView = null
                layoutParams = null
                isAttached.set(false)
                unregisterDisplayListener()
            }
        }
        return true
    }

    /**
     * Re-layout the attached overlay window after a configuration change
     * (orientation flip, display size change). The overlay is a WindowManager
     * view — it is NOT recreated on rotation — so its fixed width/height must be
     * re-measured and pushed again to keep covering the four screen edges.
     * Idempotent: a no-op when the physical bounds did not change or nothing
     * is attached. Safe to call from any thread.
     */
    fun onConfigurationChanged() {
        mainHandler.post { refreshWindowBounds() }
    }

    /**
     * Registers a display listener while the glow window is attached so the
     * window follows physical screen dimension changes (e.g. portrait <-> landscape
     * rotation) even when no component forwards configuration changes.
     */
    private fun registerDisplayListener(context: Context) {
        if (displayListener != null) return
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                refreshWindowBounds()
            }
        }
        displayManager = dm
        displayListener = listener
        dm.registerDisplayListener(listener, mainHandler)
    }

    private fun unregisterDisplayListener() {
        val listener = displayListener ?: return
        displayListener = null
        val dm = displayManager
        displayManager = null
        try {
            dm?.unregisterDisplayListener(listener)
        } catch (_: Throwable) {}
    }

    /**
     * Re-measures the physical screen bounds and resizes the attached overlay
     * window when the display changed since the last layout (rotation swaps
     * width and height). Runs on the main thread.
     */
    private fun refreshWindowBounds() {
        val view = glowView ?: return
        val params = layoutParams ?: return
        val wm = windowManager ?: return
        if (!isAttached.get()) return

        val (screenW, screenH) = getPhysicalScreenBounds(view.context)
        if (screenW == params.width && screenH == params.height) return

        try {
            params.width = screenW
            params.height = screenH
            wm.updateViewLayout(view, params)
            AppLogger.info(TAG, "Aurora glow bounds updated to ${params.width}x${params.height}")
        } catch (e: Exception) {
            AppLogger.warning(TAG, "Failed to update Aurora glow bounds: ${e.message}")
        }
    }

    fun hasOverlayPermission(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }

    /**
     * Attempts to silently grant SYSTEM_ALERT_WINDOW via root (appops) if host root
     * execution is currently granted.
     */
    fun tryAutoGrantOverlayWithRoot(context: Context): Boolean {
        if (hasOverlayPermission(context)) return true
        if (com.openminis.app.sandbox.RootAccess.isRootGranted()) {
            val pkg = context.packageName
            val res = com.openminis.app.sandbox.RootAccess.runSu("appops set $pkg SYSTEM_ALERT_WINDOW allow")
            if (res != null && res.exitCode == 0) {
                AppLogger.info(TAG, "Successfully auto-granted SYSTEM_ALERT_WINDOW via root for $pkg")
                return hasOverlayPermission(context)
            }
        }
        return false
    }

    /**
     * Direct deep-link navigation to Android system "Display over other apps" settings.
     */
    fun openOverlaySettings(context: Context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val intent = android.content.Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
        } catch (e: Exception) {
            AppLogger.warning(TAG, "Could not open overlay settings: ${e.message}")
        }
    }

    /**
     * Obtains the 100% physical display pixel dimensions (including status bar,
     * camera punch hole/cutout, and bottom full-screen gesture white bar).
     */
    fun getPhysicalScreenBounds(context: Context): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (wm != null) {
                val bounds = wm.maximumWindowMetrics.bounds
                if (bounds.width() > 0 && bounds.height() > 0) {
                    return Pair(bounds.width(), bounds.height())
                }
            }
        }
        if (wm != null) {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                return Pair(dm.widthPixels, dm.heightPixels)
            }
        }
        val dm = context.resources.displayMetrics
        return Pair(dm.widthPixels, dm.heightPixels)
    }
}
