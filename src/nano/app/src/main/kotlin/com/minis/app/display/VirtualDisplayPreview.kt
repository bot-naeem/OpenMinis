package com.minis.app.display

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.minis.core.VirtualDisplayProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Lightweight native-View floating PiP preview for the hidden VirtualDisplay.
 * Zero Compose-in-WindowManager lifecycle overhead, draggable header, direct
 * tap-through onto the virtual screen, expand/collapse, and bring-to-main button.
 */
object VirtualDisplayPreview {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _showing = MutableStateFlow(false)
    val showing: StateFlow<Boolean> = _showing.asStateFlow()

    @Volatile private var wm: WindowManager? = null
    @Volatile private var rootView: LinearLayout? = null
    @Volatile private var imageView: ImageView? = null
    @Volatile private var titleView: TextView? = null
    @Volatile private var params: WindowManager.LayoutParams? = null
    @Volatile private var pollJob: Job? = null
    @Volatile private var expanded: Boolean = false

    fun toggle(context: Context) {
        if (_showing.value) hide() else show(context)
    }

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    fun show(context: Context) {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(appCtx)) return
        mainHandler.post {
            if (rootView != null) {
                startPolling()
                return@post
            }
            val windowManager = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            val density = appCtx.resources.displayMetrics.density
            fun dp(v: Int) = (v * density).roundToInt()

            val card = LinearLayout(appCtx).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#EE14171F"))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.parseColor("#44FFFFFF"))
                }
                clipToOutline = true
            }

            val header = LinearLayout(appCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#FF1C202B"))
                setPadding(dp(8), dp(6), dp(8), dp(6))
            }

            val title = TextView(appCtx).apply {
                text = "副屏"
                setTextColor(Color.parseColor("#E5E7EB"))
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            titleView = title
            header.addView(title)

            fun chip(label: String, onClick: () -> Unit): TextView = TextView(appCtx).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 11f
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#26FFFFFF"))
                    cornerRadius = dp(5).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(4) }
                setOnClickListener { onClick() }
            }

            header.addView(chip("±") {
                expanded = !expanded
                resizeImage(appCtx)
            })
            header.addView(chip("↗") {
                scope.launch { VirtualDisplayManager.bringToMainScreen(appCtx) }
            })
            header.addView(chip("×") { hide() })

            val img = ImageView(appCtx).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                setBackgroundColor(Color.parseColor("#0E1016"))
                setOnTouchListener { v, ev ->
                    if (ev.action == MotionEvent.ACTION_UP) {
                        val snap = VirtualDisplayManager.snapshot.value
                        val pt = VirtualDisplayProtocol.mapPreviewTapToDisplay(
                            ev.x, ev.y, v.width.toFloat(), v.height.toFloat(), snap.width, snap.height,
                        )
                        if (pt != null) scope.launch { VirtualDisplayManager.injectTap(pt.first, pt.second) }
                    }
                    true
                }
            }
            imageView = img

            card.addView(header)
            card.addView(img)

            val dm = appCtx.resources.displayMetrics
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (dm.widthPixels - dp(168)).coerceAtLeast(16)
                y = (dm.heightPixels * 0.16f).roundToInt()
            }

            var startRawX = 0f
            var startRawY = 0f
            var startX = 0
            var startY = 0
            header.setOnTouchListener { _, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startRawX = ev.rawX; startRawY = ev.rawY
                        startX = lp.x; startY = lp.y
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val maxX = (dm.widthPixels - card.width.coerceAtLeast(dp(120))).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - card.height.coerceAtLeast(dp(120))).coerceAtLeast(0)
                        lp.x = (startX + (ev.rawX - startRawX).roundToInt()).coerceIn(0, maxX)
                        lp.y = (startY + (ev.rawY - startRawY).roundToInt()).coerceIn(0, maxY)
                        runCatching { windowManager.updateViewLayout(card, lp) }
                        true
                    }
                    else -> false
                }
            }

            wm = windowManager
            rootView = card
            params = lp
            resizeImage(appCtx)
            if (runCatching { windowManager.addView(card, lp) }.isSuccess) {
                _showing.value = true
                startPolling()
            } else {
                hide()
            }
        }
    }

    fun hide() {
        pollJob?.cancel()
        pollJob = null
        mainHandler.post {
            val view = rootView
            if (view != null) runCatching { wm?.removeView(view) }
            rootView = null
            imageView = null
            titleView = null
            params = null
            _showing.value = false
        }
    }

    private fun resizeImage(context: Context) {
        val img = imageView ?: return
        val snap = VirtualDisplayManager.snapshot.value
        val density = context.resources.displayMetrics.density
        val wPx = ((if (expanded) 236 else 148) * density).roundToInt()
        val ratio = if (snap.width > 0 && snap.height > 0) snap.height.toFloat() / snap.width else 20f / 9f
        val hPx = (wPx * ratio).roundToInt().coerceIn(wPx, (wPx * 2.4f).roundToInt())
        img.layoutParams = LinearLayout.LayoutParams(wPx, hPx)
        val view = rootView
        val lp = params
        if (view != null && lp != null) runCatching { wm?.updateViewLayout(view, lp) }
    }

    @SuppressLint("SetTextI18n")
    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                val snap = VirtualDisplayManager.snapshot.value
                val bmp = if (snap.active) VirtualDisplayManager.captureBitmap(if (expanded) 720 else 480, 65) else null
                mainHandler.post {
                    titleView?.text = if (snap.displayId > 0) "● 副屏 #${snap.displayId}" else "● 副屏"
                    if (bmp != null) imageView?.setImageBitmap(bmp)
                }
                delay(400L)
            }
        }
    }
}
