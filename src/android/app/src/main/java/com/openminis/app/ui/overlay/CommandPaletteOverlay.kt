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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.debug.HeadlessChatRunner
import com.openminis.app.service.SessionActivityTracker
import com.openminis.app.ui.theme.MinisTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The command palette the hardware power key opens.
 *
 * ## Why a palette and not a voice session
 *
 * Voice was tried and abandoned: the recogniser would not bind against the
 * ONNX Runtime the app ships, the VAD endpoint was unreliable, and the whole
 * path was too fragile to be the primary way to talk to the agent. Typing is
 * the interface now, so the power key should open a keyboard, not a microphone.
 *
 * The surface is a command palette rather than a chat window on purpose. It
 * appears over whatever the agent is doing, it is dismissed the moment the
 * instruction is sent, and it is styled as instrumentation rather than as
 * chat — it is a remote control for the agent, not a conversation with it.
 */
object CommandPaletteOverlay {

    private const val TAG = "CommandPalette"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var host: ComposeOverlayHost? = null

    @Volatile
    private var isVisible = false

    /** True while the palette is on screen. */
    val isShowing: Boolean get() = isVisible

    /**
     * Show the palette. Safe to call repeatedly — an already-visible palette
     * is left alone rather than rebuilt.
     */
    fun show(context: Context) {
        if (isVisible) return
        val app = context.applicationContext

        // Window + lifecycle owner work belongs on the main thread; the power
        // key path reaches us from a socket reader, which is not it.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { show(app) }
            return
        }

        val h = ComposeOverlayHost(app, TAG)
        val params = ComposeOverlayHost.defaultParams(Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        }

        val attached = h.attach(params, focusable = true) {
            MinisTheme {
                PaletteContent(onDismiss = { hide() })
            }
        }
        if (!attached) {
            Log.w(TAG, "palette could not attach")
            return
        }
        host = h
        isVisible = true
        h.showKeyboard()
        Log.i(TAG, "palette shown")
    }

    fun hide() {
        val h = host ?: return
        host = null
        isVisible = false
        h.hideKeyboard()
        h.detach()
        Log.i(TAG, "palette hidden")
    }

    /**
     * Send [text] to the agent and close the palette.
     *
     * Runs headlessly so the instruction lands in the real chat session rather
     * than in a bubble of its own.
     */
    internal fun dispatch(context: Context, text: String) {
        val app = context.applicationContext
        hide()
        Toast.makeText(app, "已下发: $text", Toast.LENGTH_SHORT).show()
        scope.launch {
            val sessionId = SessionActivityTracker.currentSessionId.value
                ?: HeadlessChatRunner.ensureSession(app)
            runCatching {
                HeadlessChatRunner.prompt(
                    context = app,
                    sessionId = sessionId,
                    text = text,
                    wait = true,
                    timeoutMs = 120_000L,
                )
            }.onFailure {
                Log.w(TAG, "dispatch failed: ${it.message}")
            }
        }
    }
}

/**
 * The palette surface.
 *
 * Laid out as a centred card over a dimmed backdrop: the backdrop catches
 * outside taps (which dismiss) and the card holds the prompt.
 */
@Composable
private fun PaletteContent(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }

    // Live agent status, so the palette reads as an instrument panel rather
    // than an empty box: it says what the agent is doing right now.
    val toolRunning by SessionActivityTracker.isToolRunning.collectAsState()
    val thinking by SessionActivityTracker.isThinking.collectAsState()
    val toolTitle by SessionActivityTracker.currentToolTitle.collectAsState()

    val status = when {
        thinking -> "THINKING"
        toolRunning -> toolTitle?.takeIf { it.isNotBlank() }?.uppercase() ?: "RUNNING"
        else -> "READY"
    }
    val statusColor = when {
        thinking -> Geek.Violet
        toolRunning -> Geek.Amber
        else -> Geek.Cyan
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Geek.Scrim)
    ) {
        // Backdrop dismiss.
        Box(
            Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                )
        )

        Column(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = 96.dp, start = 16.dp, end = 16.dp),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Geek.Bg)
                    .border(
                        width = 1.dp,
                        brush = Brush.linearGradient(Geek.AccentGradient),
                        shape = RoundedCornerShape(10.dp),
                    )
            ) {
                // Scanline texture + aurora bloom sit behind the content.
                GeekScanlines(Modifier.matchParentSize())
                GeekAuroraBloom(
                    Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .height(140.dp)
                )

                Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                    // ── Header ──────────────────────────────────────────────
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "⬢",
                            style = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp,
                                color = Geek.Cyan,
                            ),
                        )
                        GeekGap(8)
                        Text(
                            "MINIS",
                            style = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 2.4.sp,
                                color = Geek.Text,
                            ),
                        )
                        GeekGap(10)
                        Text(
                            "⌁ COMMAND",
                            style = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                letterSpacing = 1.4.sp,
                                color = Geek.TextFaint,
                            ),
                        )
                        Spacer(Modifier.weight(1f))
                        GeekStatusDot(statusColor)
                        GeekGap(6)
                        Text(
                            status,
                            style = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                letterSpacing = 1.2.sp,
                                color = statusColor,
                            ),
                        )
                    }

                    GeekVGap(12)
                    GeekRule(Geek.Border)
                    GeekVGap(12)

                    // ── Prompt ──────────────────────────────────────────────
                    GeekPrompt(
                        value = text,
                        onValueChange = { text = it },
                        placeholder = "输入指令，回车下发…",
                        modifier = Modifier.fillMaxWidth(),
                    )

                    // ── Quick chips ─────────────────────────────────────────
                    GeekVGap(14)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GeekChip("⏎ 下发") {
                            if (text.isNotBlank()) {
                                CommandPaletteOverlay.dispatch(context, text.trim())
                            }
                        }
                        GeekChip("✕ 关闭", onClick = onDismiss, accent = Geek.TextDim)
                    }
                }
            }
        }
    }
}
