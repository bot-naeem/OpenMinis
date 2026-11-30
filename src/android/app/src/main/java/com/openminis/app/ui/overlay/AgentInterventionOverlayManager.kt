package com.openminis.app.ui.overlay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.debug.HeadlessChatRunner
import com.openminis.app.logging.AppLogger
import com.openminis.app.service.SessionActivityTracker
import com.openminis.app.ui.aurora.AuroraGlowManager
import com.openminis.app.ui.aurora.ShutterBlinkListener
import com.openminis.app.ui.aurora.AuroraState
import com.openminis.app.ui.theme.MinisTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The floating intervention bar shown while the agent is driving the screen.
 *
 * ## What changed, and why
 *
 * The first cut was assembled from raw `View`s: `LinearLayout`s nested four
 * deep, every colour a hardcoded hex string, pills built from
 * `GradientDrawable` with hand-tuned corner radii. It read as a debug HUD that
 * nobody had looked at in a year — no hierarchy, no rhythm, and a palette that
 * had drifted away from the app's own aurora colours.
 *
 * It is now Compose, on the same design vocabulary as the rest of the app:
 * [GeekFrame] corner brackets, monospace, neon cyan, and a live status line
 * that reflects what the agent is actually doing right now.
 *
 * The three actions are unchanged in meaning:
 *
 * - **接管** — the user grabs the screen; the agent's tool streams are
 *   cancelled and the aurora drops to its paused amber.
 * - **追加指令** — the user types a course correction into the running task.
 * - **放弃** — the overlay goes away and the agent keeps its own state.
 */
object AgentInterventionOverlayManager : ShutterBlinkListener {

    private const val TAG = "InterventionOverlay"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var host: ComposeOverlayHost? = null
    private var currentSessionId: String? = null
    private var isPausedByUser = false
    private val activeSessionIds = mutableSetOf<String>()

    @Volatile
    private var mode: Mode = Mode.RUNNING

    private enum class Mode { RUNNING, PAUSED, INPUT }

    init {
        // Register for screenshot shutter sync
        AuroraGlowManager.registerShutterListener(this)
    }

    /**
     * Show the floating intervention bar for the active [sessionId].
     * Reference-counted: multiple sessions can keep the overlay alive.
     */
    fun show(context: Context, sessionId: String) {
        synchronized(activeSessionIds) {
            if (activeSessionIds.add(sessionId)) {
                AppLogger.info(TAG, "intervention overlay session acquired: $sessionId count=${activeSessionIds.size}")
            } else {
                AppLogger.info(TAG, "intervention overlay session already active: $sessionId")
            }
        }
        // An already-attached overlay for the SAME session must not be reset on
        // every show() call: the caller re-invokes show() whenever it pushes a
        // new tool action, and resetting mode here used to tear the input
        // panel / take-over state back to the RUNNING pill mid-gesture.
        val isSameSession = currentSessionId == sessionId
        currentSessionId = sessionId
        if (!isSameSession) {
            isPausedByUser = false
            mode = Mode.RUNNING
        }

        if (!AuroraGlowManager.hasOverlayPermission(context)) {
            AuroraGlowManager.tryAutoGrantOverlayWithRoot(context)
        }
        if (!AuroraGlowManager.hasOverlayPermission(context)) {
            AppLogger.warning(TAG, "Cannot show intervention overlay: missing SYSTEM_ALERT_WINDOW")
            return
        }

        val app = context.applicationContext

        // The screen tools run on the agent's worker thread, but a window and
        // its lifecycle owner belong to the main thread — LifecycleRegistry
        // refuses addObserver anywhere else, and the attach failed outright
        // when this was called in place.
        mainHandler.post {
            if (host?.isAttached == true) {
                if (!isSameSession) {
                    // Session switch: drop the old surface so the new session
                    // starts on a clean RUNNING bar (no stale input panel).
                    AppLogger.info(TAG, "intervention overlay retargeted to $sessionId")
                    host?.detach()
                    host = null
                } else {
                    // Same session: keep the current mode (and any in-flight
                    // input / take-over state) untouched. Only make sure the
                    // window flags still match the non-INPUT modes.
                    restoreNotFocusableIfLost()
                    return@post
                }
            }

            val h = ComposeOverlayHost(app, TAG)
            val params = ComposeOverlayHost.defaultParams(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                y = (56 * app.resources.displayMetrics.density).toInt()
            }

            val attached = h.attach(params, focusable = false) {
                MinisTheme {
                    InterventionContent(
                        onTakeOver = { handleTakeOver(app) },
                        onResume = { handleResume(app) },
                        onAppend = { switchToInputMode(app, h) },
                        onAbandon = { hide() },
                        onSubmit = { text -> sendSteeringInstruction(app, text) },
                        onDrag = { dx, dy ->
                            h.updateLayout { p ->
                                var newX = (p.x + dx).toInt()
                                var newY = (p.y + dy).toInt()
                                // Clamp so at least 30dp of the bar stays on
                                // screen — FLAG_LAYOUT_NO_LIMITS otherwise lets
                                // it be dragged fully off and become unreachable.
                                val metrics = app.resources.displayMetrics
                                val w = h.widthPx
                                val barHeight = h.heightPx
                                if (w > 0 && barHeight > 0) {
                                    val minVisiblePx = (30 * metrics.density).toInt()
                                    val maxX = (metrics.widthPixels + w) / 2 - minVisiblePx
                                    val minY = minVisiblePx - barHeight
                                    val maxY = metrics.heightPixels - minVisiblePx
                                    newX = newX.coerceIn(-maxX, maxX)
                                    newY = newY.coerceIn(minY, maxY)
                                }
                                p.x = newX
                                p.y = newY
                            }
                        },
                    )
                }
            }
            if (!attached) return@post
            host = h
            AppLogger.info(TAG, "intervention overlay attached for session=$sessionId")
        }
    }

    /**
     * Release one session's hold on the overlay. The overlay is detached only when
     * the last active session is released.
     */
    fun release(sessionId: String) {
        var shouldDetach = false
        synchronized(activeSessionIds) {
            if (activeSessionIds.remove(sessionId)) {
                AppLogger.info(TAG, "intervention overlay session released: $sessionId count=${activeSessionIds.size}")
            }
            shouldDetach = activeSessionIds.isEmpty()
        }
        if (shouldDetach) {
            hideInternal()
        }
    }

    /**
     * Hide and dismiss the intervention overlay.
     */
    fun hide() {
        synchronized(activeSessionIds) {
            activeSessionIds.clear()
        }
        hideInternal()
    }

    private fun hideInternal() {
        val h = host
        host = null
        mode = Mode.RUNNING
        isPausedByUser = false
        mainHandler.post {
            try {
                h?.detach()
            } catch (t: Throwable) {
                AppLogger.warning(TAG, "Failed to remove overlay: ${t.message}")
            }
        }
        AppLogger.info(TAG, "intervention overlay detached")
    }

    /**
     * Defensive recovery: outside INPUT mode the window must stay
     * NOT_FOCUSABLE. If a previous INPUT panel left it focusable, outside
     * touches would be swallowed by this overlay instead of reaching the
     * agent's automation, so put the flags back and drop the IME.
     */
    private fun restoreNotFocusableIfLost() {
        if (mode == Mode.INPUT) return
        val h = host ?: return
        h.updateLayout { p ->
            if ((p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0) {
                p.flags = p.flags or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            }
        }
        h.hideKeyboard()
    }

    // ── ShutterBlinkListener (Zero-Interference Screenshot) ─────────────────

    override fun onShutterHide() {
        host?.setAlpha(0f)
        host?.setVisible(false)
    }

    override fun onShutterRestore() {
        host?.setAlpha(1f)
        host?.setVisible(true)
    }

    // ── Actions ────────────────────────────────────────────────────────────

    private fun handleTakeOver(context: Context) {
        isPausedByUser = true
        mode = Mode.PAUSED
        AppLogger.info(TAG, "User triggered TAKE OVER. Halting active agent loop...")

        // 1. Halt tool execution
        SessionActivityTracker.cancelAllActiveStreams()

        // 2. Set Aurora to calm amber PAUSED state
        AuroraGlowManager.setState(AuroraState.PAUSED)
    }

    private fun handleResume(context: Context) {
        isPausedByUser = false
        mode = Mode.RUNNING
        val sId = currentSessionId ?: return
        AppLogger.info(TAG, "User tapped RESUME task for session=$sId")

        // Switch Aurora back to EXECUTING
        AuroraGlowManager.setState(AuroraState.EXECUTING)

        // Send resume steering prompt to the agent
        scope.launch(Dispatchers.IO) {
            try {
                val resumePrompt = "我已完成屏幕上的手动接管操作，请重新通过 screen_view 观察当前屏幕状态，并继续完成剩余任务。"
                HeadlessChatRunner.prompt(
                    context = context,
                    sessionId = sId,
                    text = resumePrompt,
                    wait = false,
                    timeoutMs = 60_000L,
                )
            } catch (t: Throwable) {
                AppLogger.warning(TAG, "Failed to resume agent task: ${t.message}")
            }
        }
    }

    private fun switchToInputMode(context: Context, h: ComposeOverlayHost) {
        mode = Mode.INPUT
        // The field needs focus, and focus needs a focusable window.
        h.updateLayout { p ->
            // FLAG_NOT_TOUCH_MODAL: while the panel is focusable, touches
            // OUTSIDE it must pass through to the app underneath so the
            // agent's automated taps are not swallowed by this window.
            p.flags = (p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }
        h.showKeyboard()
    }

    private fun switchBackFromInput(h: ComposeOverlayHost) {
        mode = if (isPausedByUser) Mode.PAUSED else Mode.RUNNING
        h.hideKeyboard()
        h.updateLayout { p ->
            p.flags = (p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) and
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL.inv()
        }
    }

    private fun sendSteeringInstruction(context: Context, text: String) {
        val sId = currentSessionId ?: return
        host?.let { switchBackFromInput(it) }
        Toast.makeText(context, "已追加指令: $text", Toast.LENGTH_SHORT).show()

        scope.launch(Dispatchers.IO) {
            try {
                HeadlessChatRunner.prompt(
                    context = context,
                    sessionId = sId,
                    text = "【用户追加指令】: $text",
                    wait = false,
                    timeoutMs = 60_000L,
                )
            } catch (t: Throwable) {
                AppLogger.warning(TAG, "Failed to send steering instruction: ${t.message}")
            }
        }
        AuroraGlowManager.setState(AuroraState.EXECUTING)
    }
}

/**
 * The intervention surface itself.
 *
 * Three layouts share one frame — the bar is short in RUNNING and PAUSED, and
 * grows a text field in INPUT — so the transition between them does not read
 * as three different widgets.
 */
@Composable
private fun InterventionContent(
    onTakeOver: () -> Unit,
    onResume: () -> Unit,
    onAppend: () -> Unit,
    onAbandon: () -> Unit,
    onSubmit: (String) -> Unit,
    onDrag: (Float, Float) -> Unit,
) {
    val context = LocalContext.current
    var inputText by remember { mutableStateOf("") }
    var inputMode by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }

    // Live agent status — the reason the bar exists at all.
    val toolRunning by SessionActivityTracker.isToolRunning.collectAsState()
    val thinking by SessionActivityTracker.isThinking.collectAsState()
    val toolTitle by SessionActivityTracker.currentToolTitle.collectAsState()

    val statusText = when {
        paused -> "PAUSED"
        thinking -> "THINKING"
        toolRunning -> "RUNNING"
        else -> "IDLE"
    }
    val statusColor = when {
        paused -> Geek.Amber
        thinking -> Geek.Violet
        toolRunning -> Geek.Cyan
        else -> Geek.TextFaint
    }
    val headline = when {
        paused -> "手动接管中"
        thinking -> "思考中"
        toolRunning -> toolTitle?.takeIf { it.isNotBlank() } ?: "正在执行任务"
        else -> "Minis 就绪"
    }

    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Geek.Bg)
            .border(
                width = 1.dp,
                brush = Brush.linearGradient(listOf(statusColor.copy(alpha = 0.55f), Geek.Border)),
                shape = RoundedCornerShape(10.dp),
            )
            .pointerInput(Unit) {
                detectDragGestures { change, drag ->
                    change.consume()
                    onDrag(drag.x, drag.y)
                }
            }
    ) {
        GeekScanlines(Modifier.matchParentSize())
        GeekAuroraBloom(
            Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .height(90.dp),
            color = statusColor,
            strength = 0.14f,
        )

        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {

            // ── Status row ───────────────────────────────────────────────
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (paused) "⏸" else "◈",
                    style = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = statusColor,
                    ),
                )
                GeekGap(8)
                Text(
                    headline,
                    style = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Geek.Text,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                GeekStatusDot(statusColor, size = 6)
                GeekGap(6)
                Text(
                    statusText,
                    style = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.2.sp,
                        color = statusColor,
                    ),
                )
            }

            // ── Action row / input row ──────────────────────────────────
            if (inputMode) {
                GeekVGap(10)
                GeekRule(Geek.Border)
                GeekVGap(10)
                GeekPrompt(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = "追加指令，回车下发…",
                    modifier = Modifier.fillMaxWidth(),
                    onSubmit = {
                        val t = inputText.trim()
                        if (t.isNotEmpty()) {
                            onSubmit(t)
                            inputText = ""
                            inputMode = false
                        }
                    },
                )
                GeekVGap(8)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GeekChip("⏎ 下发", accent = Geek.Cyan) {
                        val t = inputText.trim()
                        if (t.isNotEmpty()) {
                            onSubmit(t)
                            inputText = ""
                            inputMode = false
                        }
                    }
                    GeekChip("✕ 返回", accent = Geek.TextDim) {
                        inputMode = false
                    }
                }
            } else {
                GeekVGap(8)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (paused) {
                        GeekChip("▶ 继续执行", accent = Geek.Cyan, onClick = {
                            paused = false
                            onResume()
                        })
                        GeekChip("✕ 放弃", accent = Geek.TextDim, onClick = onAbandon)
                    } else {
                        GeekChip("⏸ 接管任务", accent = Geek.Danger, onClick = {
                            paused = true
                            onTakeOver()
                        })
                        GeekChip("⌁ 追加指令", accent = Geek.Blue, onClick = {
                            inputMode = true
                            onAppend()
                        })
                    }
                }
            }
        }
    }
}
