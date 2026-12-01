package com.openminis.app.ui.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.R
import com.openminis.app.display.VirtualDisplayManager
import com.openminis.app.display.VirtualDisplayProtocol
import com.openminis.app.logging.AppLogger
import com.openminis.app.ui.aurora.AuroraGlowManager
import com.openminis.app.ui.aurora.ShutterBlinkListener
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
 * Floating Picture-in-Picture live preview for the hidden Root VirtualDisplay.
 *
 * Features:
 * - Draggable header bar with live display ID indicator.
 * - Compact / expanded size toggle.
 * - Direct tap-through on the preview canvas to interact with the virtual display.
 * - One-tap "Bring to main screen" action to hand the running app over to display 0.
 * - Closing the preview hides only the window; the background virtual display keeps running.
 */
object VirtualDisplayPreviewOverlay : ShutterBlinkListener {

    private const val TAG = "VDisplayPreview"
    private const val POLL_INTERVAL_MS = 400L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var host: ComposeOverlayHost? = null

    @Volatile
    private var pollJob: Job? = null

    private val _isShowing = MutableStateFlow(false)
    val isShowing: StateFlow<Boolean> = _isShowing.asStateFlow()

    private val _currentFrame = MutableStateFlow<ImageBitmap?>(null)
    private var expanded by mutableStateOf(false)

    init {
        AuroraGlowManager.registerShutterListener(this)
    }

    fun show(context: Context) {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(appCtx)) {
            AppLogger.info(TAG, "Overlay permission not granted; skipping virtual display preview")
            return
        }
        mainHandler.post {
            if (host?.isAttached == true) {
                startPolling()
                return@post
            }
            val dm = appCtx.resources.displayMetrics
            val initialX = (dm.widthPixels - (170 * dm.density).roundToInt()).coerceAtLeast(16)
            val initialY = (dm.heightPixels * 0.16f).roundToInt()

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                },
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = initialX
                y = initialY
            }

            val newHost = ComposeOverlayHost(appCtx, "vdisplay_preview")
            val attached = newHost.attach(params = params, focusable = false) {
                PreviewCard(
                    context = appCtx,
                    onDrag = { dx, dy -> dragBy(appCtx, dx, dy) },
                    onBringToMain = {
                        scope.launch { VirtualDisplayManager.bringAppToPhysicalDisplay(appCtx) }
                    },
                    onClose = { hide() },
                )
            }
            if (attached) {
                host = newHost
                _isShowing.value = true
                startPolling()
            }
        }
    }

    fun hide() {
        pollJob?.cancel()
        pollJob = null
        mainHandler.post {
            host?.detach()
            host = null
            _isShowing.value = false
            _currentFrame.value = null
        }
    }

    fun toggle(context: Context) {
        if (_isShowing.value) hide() else show(context)
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                if (VirtualDisplayManager.activeDisplayId() > 0) {
                    val maxEdge = if (expanded) 720 else 480
                    val bmp = VirtualDisplayManager.captureBitmap(maxEdge = maxEdge, quality = 65)
                    if (bmp != null) {
                        _currentFrame.value = bmp.asImageBitmap()
                    }
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun dragBy(context: Context, dx: Float, dy: Float) {
        val h = host ?: return
        val dm = context.resources.displayMetrics
        h.updateLayout { p ->
            val maxX = (dm.widthPixels - h.widthPx.coerceAtLeast(120)).coerceAtLeast(0)
            val maxY = (dm.heightPixels - h.heightPx.coerceAtLeast(120)).coerceAtLeast(0)
            p.x = (p.x + dx.roundToInt()).coerceIn(0, maxX)
            p.y = (p.y + dy.roundToInt()).coerceIn(0, maxY)
        }
    }

    override fun onShutterHide() {
        mainHandler.post { host?.setAlpha(0f) }
    }

    override fun onShutterRestore() {
        mainHandler.post { host?.setAlpha(1f) }
    }

    @Composable
    private fun PreviewCard(
        context: Context,
        onDrag: (Float, Float) -> Unit,
        onBringToMain: () -> Unit,
        onClose: () -> Unit,
    ) {
        val snap by VirtualDisplayManager.snapshot.collectAsState()
        val frame by _currentFrame.collectAsState()
        val cardWidth = if (expanded) 236.dp else 148.dp
        val aspect = if (snap.width > 0 && snap.height > 0) {
            (snap.width.toFloat() / snap.height.toFloat()).coerceIn(0.35f, 1.8f)
        } else {
            9f / 20f
        }

        val shape = RoundedCornerShape(14.dp)
        Column(
            modifier = Modifier
                .width(cardWidth)
                .shadow(12.dp, shape)
                .clip(shape)
                .background(Color(0xEE14171F))
                .border(1.dp, Color(0x44FFFFFF), shape),
        ) {
            // Draggable header bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1C202B))
                    .pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            onDrag(dragAmount.x, dragAmount.y)
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (snap.active) Color(0xFF34D399) else Color(0xFFF59E0B)),
                    )
                    Text(
                        text = if (snap.displayId > 0) {
                            stringResource(R.string.vdisplay_preview_title_id, snap.displayId)
                        } else {
                            stringResource(R.string.vdisplay_preview_title)
                        },
                        color = Color(0xFFE5E7EB),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    HeaderChip(
                        label = if (expanded) "−" else "+",
                        onClick = { expanded = !expanded },
                    )
                    if (!snap.lastLaunchedPackage.isNullOrBlank()) {
                        HeaderChip(
                            label = "↗",
                            onClick = onBringToMain,
                        )
                    }
                    HeaderChip(
                        label = "×",
                        onClick = onClose,
                    )
                }
            }

            // Live interactive preview surface
            var canvasSize by remember { mutableStateOf(IntSize.Zero) }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(aspect)
                    .background(Color(0xFF0E1016))
                    .onSizeChanged { canvasSize = it }
                    .pointerInput(snap.width, snap.height) {
                        detectTapGestures { offset ->
                            val sz = canvasSize
                            val mapped = VirtualDisplayProtocol.mapPreviewTapToDisplay(
                                tapX = offset.x,
                                tapY = offset.y,
                                viewW = sz.width.toFloat(),
                                viewH = sz.height.toFloat(),
                                displayW = snap.width,
                                displayH = snap.height,
                            ) ?: return@detectTapGestures
                            scope.launch {
                                VirtualDisplayManager.injectTap(mapped.first, mapped.second)
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                val img = frame
                if (img != null) {
                    Image(
                        bitmap = img,
                        contentDescription = stringResource(R.string.vdisplay_preview_title),
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.FillBounds,
                    )
                } else {
                    Text(
                        text = stringResource(R.string.vdisplay_preview_waiting),
                        color = Color(0xFF9CA3AF),
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }

    @Composable
    private fun HeaderChip(label: String, onClick: () -> Unit) {
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(Color(0x26FFFFFF))
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}
