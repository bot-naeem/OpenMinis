package com.openminis.app.ui.overlay

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The visual language shared by Minis' floating surfaces.
 *
 * ## Why this exists
 *
 * The intervention overlay used to be built out of raw `View`s with hardcoded
 * hex values (#181B26, #00F5D4, #00BBF9, #FFB703) stitched together with
 * `GradientDrawable`. It read as a debug HUD that had been abandoned: no
 * hierarchy, no rhythm, hardcoded colours that drifted away from the app's
 * own aurora palette, and a chrome that looked nothing like the chat surface
 * it floated over.
 *
 * This is the replacement vocabulary. It is deliberately *not* the chat
 * palette — those tokens are tuned for message bubbles — but it borrows the
 * aurora's neon cyan / electric blue so the floating surfaces still belong to
 * the same product.
 *
 * The motifs, in order of how much they carry the look:
 *
 *  1. **Corner brackets** instead of a closed border. A HUD reticle reads as
 *     instrumentation, which is exactly what these surfaces are: a machine
 *     reporting what it is doing right now.
 *  2. **Monospace everywhere.** A terminal is the mental model.
 *  3. **Scanlines** as a texture, not an effect — one line every 3dp at very
 *     low alpha.
 *  4. **A blinking block cursor** wherever text is being accepted.
 *  5. **Section glyphs** (⌁ ◈ ▌ ❯) as structural punctuation.
 */
object Geek {

    // ── Surfaces ──────────────────────────────────────────────────────────
    /** Window backdrop: near-black with a blue cast, not pure black. */
    val Scrim = Color(0xE60A0E16)
    val Bg = Color(0xFF0A0E16)
    val Surface = Color(0xFF111825)
    val SurfaceHigh = Color(0xFF172032)

    // ── Accents ───────────────────────────────────────────────────────────
    val Cyan = Color(0xFF00F5D4)
    val Blue = Color(0xFF00BBF9)
    val Violet = Color(0xFFA06CD5)
    val Amber = Color(0xFFFFB703)
    val Danger = Color(0xFFFF5C5C)

    // ── Text ──────────────────────────────────────────────────────────────
    val Text = Color(0xFFE6EDF3)
    val TextDim = Color(0xFF8A94A6)
    val TextFaint = Color(0xFF4B5566)

    // ── Lines ─────────────────────────────────────────────────────────────
    val Border = Color(0xFF1E2839)
    val BorderHot = Color(0x3300F5D4)

    /** The gradient used for accent fills and the "hot" edge of a focused field. */
    val AccentGradient = listOf(Cyan, Blue)

    /** Corner-bracket length, in dp. */
    const val BracketDp = 12
}

/**
 * The HUD border: four corner brackets rather than a closed rectangle.
 *
 * A closed border around a floating surface reads as a card, and cards stack.
 * Brackets read as a viewport, and a viewport can sit on top of anything
 * without claiming to own the space underneath it.
 */
@Composable
fun GeekFrame(
    modifier: Modifier = Modifier,
    accent: Color = Geek.Border,
    bracket: Color = accent,
    corner: Int = Geek.BracketDp,
    strokeWidth: Float = 1.4f,
    content: @Composable () -> Unit,
) {
    Box(modifier = modifier) {
        Canvas(Modifier.fillMaxSize()) {
            val len = corner.dp.toPx()
            val w = strokeWidth.dp.toPx()
            val right = size.width
            val bottom = size.height
            drawLine(bracket, Offset(0f, 0f), Offset(len, 0f), w)
            drawLine(bracket, Offset(0f, 0f), Offset(0f, len), w)
            drawLine(bracket, Offset(right - len, 0f), Offset(right, 0f), w)
            drawLine(bracket, Offset(right, 0f), Offset(right, len), w)
            drawLine(bracket, Offset(0f, bottom), Offset(len, bottom), w)
            drawLine(bracket, Offset(0f, bottom), Offset(0f, bottom - len), w)
            drawLine(bracket, Offset(right - len, bottom), Offset(right, bottom), w)
            drawLine(bracket, Offset(right, bottom), Offset(right, bottom - len), w)
        }
        content()
    }
}

/**
 * Horizontal scanlines at very low alpha.
 *
 * This is texture, not an effect: 3dp pitch, ~3% alpha. Enough to break up a
 * large flat fill, not enough to read as an effect.
 */
@Composable
fun GeekScanlines(
    modifier: Modifier = Modifier,
    color: Color = Color(0x0A7DD3FC),
    pitchDp: Int = 3,
) {
    Canvas(modifier) {
        val pitch = pitchDp.dp.toPx()
        var y = 0f
        while (y < size.height) {
            drawLine(color, Offset(0f, y), Offset(size.width, y), 1f)
            y += pitch
        }
    }
}

/**
 * A soft aurora bloom behind the content, tinted with the accent.
 *
 * This is what ties the floating surfaces to the app's aurora edge glow — the
 * same neon, blurred, breathing faintly.
 */
@Composable
fun GeekAuroraBloom(
    modifier: Modifier = Modifier,
    color: Color = Geek.Cyan,
    strength: Float = 0.20f,
) {
    val transition = rememberInfiniteTransition(label = "aurora")
    val pulse by transition.animateFloat(
        initialValue = 0.72f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2600),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "auroraPulse",
    )
    val radiusPx = with(androidx.compose.ui.platform.LocalDensity.current) { 420.dp.toPx() }
    Box(
        modifier = modifier.background(
            Brush.radialGradient(
                colors = listOf(
                    color.copy(alpha = strength * pulse),
                    Color.Transparent,
                ),
                radius = radiusPx,
            )
        )
    )
}

/**
 * A blinking block cursor.
 *
 * Square, not a bar: a bar belongs to a text editor, a block belongs to a
 * terminal.
 */
@Composable
fun GeekCursor(
    modifier: Modifier = Modifier,
    color: Color = Geek.Cyan,
    size: Int = 9,
) {
    val transition = rememberInfiniteTransition(label = "cursor")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(560),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "cursorAlpha",
    )
    Box(
        modifier
            .size(size.dp, (size * 1.15).dp)
            .background(color.copy(alpha = alpha))
    )
}

/**
 * The prompt row: a `❯` glyph, the accept field, and a live cursor.
 *
 * The glyph is the whole point — it is the single strongest signal that this
 * surface is a command line and not a chat box.
 */
@Composable
fun GeekPrompt(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    accent: Color = Geek.Cyan,
    onSubmit: (() -> Unit)? = null,
    singleLine: Boolean = true,
    textStyle: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 14.sp,
        color = Geek.Text,
    ),
) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = "❯",
            style = textStyle.copy(
                color = accent,
                fontWeight = FontWeight.Bold,
            ),
            modifier = Modifier.padding(end = 8.dp),
        )
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = textStyle.copy(color = Geek.TextFaint),
                    maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                textStyle = textStyle,
                singleLine = singleLine,
                cursorBrush = SolidColor(Color.Transparent),
                interactionSource = interaction,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    imeAction = if (onSubmit != null) {
                        androidx.compose.ui.text.input.ImeAction.Send
                    } else {
                        androidx.compose.ui.text.input.ImeAction.Done
                    },
                ),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                    onSend = { onSubmit?.invoke() },
                    onDone = { onSubmit?.invoke() },
                ),
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { inner ->
                    Row(verticalAlignment = Alignment.Top) {
                        Box(Modifier.weight(1f)) { inner() }
                        if (value.isNotEmpty()) GeekCursor(Modifier.padding(top = 3.dp), accent)
                    }
                },
            )
        }
    }
}

/**
 * A small action chip.
 *
 * Chips are the only interactive element besides the prompt, so they carry
 * their own affordance: a hairline border, a monospace label, and a tinted
 * press state.
 */
@Composable
fun GeekChip(
    label: String,
    modifier: Modifier = Modifier,
    accent: Color = Geek.Cyan,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val alpha = if (enabled) 1f else 0.35f
    Box(
        modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Geek.SurfaceHigh.copy(alpha = 0.55f * alpha))
            .border(1.dp, accent.copy(alpha = 0.32f * alpha), RoundedCornerShape(4.dp))
            .then(if (onClick != null && enabled) Modifier.clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
            ) else Modifier)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.6.sp,
                color = accent.copy(alpha = 0.92f * alpha),
            ),
            maxLines = 1,
        )
    }
}

/**
 * A pulsing status dot — the "this thing is alive" signal.
 */
@Composable
fun GeekStatusDot(
    color: Color = Geek.Cyan,
    size: Int = 7,
    pulse: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "dot")
    val scale by transition.animateFloat(
        initialValue = 0.72f,
        targetValue = 1.18f,
        animationSpec = infiniteRepeatable(
            animation = tween(1100),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "dotScale",
    )
    Box(
        modifier
            .size((size * scale).dp)
            .background(color, RoundedCornerShape(percent = 50))
    )
}

/**
 * A letter-spaced micro label. Section headings only.
 */
@Composable
fun GeekLabel(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Geek.TextDim,
    size: Int = 10,
) {
    Text(
        text = text.uppercase(),
        style = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = size.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.4.sp,
            color = color,
        ),
        maxLines = 1,
    )
}

/** A one-pixel hairline in the accent, used to separate stacked regions. */
@Composable
fun GeekRule(
    color: Color = Geek.Border,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(color)
    )
}

/** Fixed-width gap used between a label and its value. */
@Composable
fun GeekGap(width: Int = 8) {
    Spacer(Modifier.width(width.dp))
}

/** Vertical gap. */
@Composable
fun GeekVGap(height: Int = 8) {
    Spacer(Modifier.height(height.dp))
}
