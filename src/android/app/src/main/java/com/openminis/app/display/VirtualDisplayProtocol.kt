package com.openminis.app.display

import kotlin.math.roundToInt

/**
 * Pure-Kotlin protocol, geometry, and shell-command helpers for the Root-driven
 * hidden VirtualDisplay subsystem. Kept Android-free so every calculation and
 * parser can be exercised directly by JVM unit tests.
 */
object VirtualDisplayProtocol {

    const val SOCKET_PREFIX = "minis_vdisplay_"
    const val DEFAULT_WIDTH = 720
    const val DEFAULT_HEIGHT = 1600
    const val DEFAULT_DPI = 320

    // Android DisplayManager hidden/system flags needed for a trusted virtual display
    // that can host third-party activities and receive input events.
    // Note: Intentionally OMIT FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS (1 << 9) —
    // setting it makes OEM ROMs (ColorOS/HyperOS) treat the virtual display as an
    // external desktop monitor, which triggers auto-rotation/external-screen modes
    // and adds unwanted system bars.
    const val FLAG_PUBLIC = 1 shl 0                     // VIRTUAL_DISPLAY_FLAG_PUBLIC
    const val FLAG_OWN_CONTENT_ONLY = 1 shl 3           // VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
    const val FLAG_SUPPORTS_TOUCH = 1 shl 6             // VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH
    const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8 // Prevent Android from moving tasks back to Display 0 on teardown!
    const val FLAG_TRUSTED = 1 shl 10                   // VIRTUAL_DISPLAY_FLAG_TRUSTED

    const val TRUSTED_DISPLAY_FLAGS =
        FLAG_PUBLIC or
            FLAG_OWN_CONTENT_ONLY or
            FLAG_SUPPORTS_TOUCH or
            FLAG_DESTROY_CONTENT_ON_REMOVAL or
            FLAG_TRUSTED

    data class DisplaySpec(
        val width: Int,
        val height: Int,
        val dpi: Int,
    )

    data class DisplayInfo(
        val displayId: Int,
        val width: Int,
        val height: Int,
        val dpi: Int,
    )

    /**
     * Derives a balanced virtual display geometry matching the physical screen's
     * aspect ratio, capped at [targetShortEdge] on the shorter side to keep
     * rendering fast and memory footprint low.
     */
    fun computeDisplaySpec(
        physicalW: Int,
        physicalH: Int,
        physicalDpi: Int,
        targetShortEdge: Int = 720,
    ): DisplaySpec {
        if (physicalW <= 0 || physicalH <= 0) {
            return DisplaySpec(DEFAULT_WIDTH, DEFAULT_HEIGHT, DEFAULT_DPI)
        }
        val shortEdge = minOf(physicalW, physicalH)
        val scale = if (shortEdge > targetShortEdge) {
            targetShortEdge.toFloat() / shortEdge.toFloat()
        } else {
            1f
        }
        // Round to multiples of 8 for clean GPU / ImageReader stride alignment.
        val w = (((physicalW * scale) / 8f).roundToInt() * 8).coerceAtLeast(360)
        val h = (((physicalH * scale) / 8f).roundToInt() * 8).coerceAtLeast(640)
        val dpi = if (physicalDpi > 0) {
            (physicalDpi * scale).roundToInt().coerceIn(160, 480)
        } else {
            DEFAULT_DPI
        }
        return DisplaySpec(w, h, dpi)
    }

    /** Parses `OK <displayId> <width> <height> <dpi>` returned by `INFO`. */
    fun parseInfoResponse(line: String?): DisplayInfo? {
        if (line.isNullOrBlank()) return null
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 5 || parts[0] != "OK") return null
        val id = parts[1].toIntOrNull() ?: return null
        val w = parts[2].toIntOrNull() ?: return null
        val h = parts[3].toIntOrNull() ?: return null
        val dpi = parts[4].toIntOrNull() ?: return null
        if (id <= 0 || w <= 0 || h <= 0 || dpi <= 0) return null
        return DisplayInfo(id, w, h, dpi)
    }

    /** Parses `OK <byteLength>` header returned by `CAPTURE`. */
    fun parseCaptureHeader(line: String?): Int? {
        if (line.isNullOrBlank()) return null
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 2 || parts[0] != "OK") return null
        val len = parts[1].toIntOrNull() ?: return null
        return len.takeIf { it > 0 }
    }

    /**
     * Builds the `input` shell command targeting [displayId].
     * When [displayId] <= 0 (default physical display), omits `-d` for maximum
     * compatibility with legacy devices.
     */
    fun buildInputCommand(displayId: Int, vararg args: String): String {
        val prefix = if (displayId > 0) "input -d $displayId" else "input"
        return "$prefix ${args.joinToString(" ")}"
    }

    /**
     * Builds the `am start` command to launch [componentOrPkg] on [displayId].
     * Prefers explicit `pkg/activity` component when available; falls back to
     * package-targeted MAIN/LAUNCHER intent.
     */
    fun buildLaunchCommand(displayId: Int, pkg: String, componentShortName: String?): String {
        // 0x18000000 = FLAG_ACTIVITY_NEW_TASK (0x10000000) | FLAG_ACTIVITY_MULTIPLE_TASK (0x08000000)
        // Forces a dedicated task on the virtual display instead of bouncing to an
        // existing background task on Display 0.
        val displayFlag = if (displayId > 0) "--user 0 --display $displayId -f 0x18000000 " else ""
        return if (!componentShortName.isNullOrBlank()) {
            "am start ${displayFlag}-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $componentShortName"
        } else {
            "am start ${displayFlag}-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $pkg"
        }
    }

    /**
     * Maps a tap coordinate on a preview view of size ([viewW], [viewH]) into
     * physical coordinates on the virtual display ([displayW], [displayH]).
     */
    fun mapPreviewTapToDisplay(
        tapX: Float,
        tapY: Float,
        viewW: Float,
        viewH: Float,
        displayW: Int,
        displayH: Int,
    ): Pair<Int, Int>? {
        if (viewW <= 0f || viewH <= 0f || displayW <= 0 || displayH <= 0) return null
        val nx = (tapX / viewW).coerceIn(0f, 1f)
        val ny = (tapY / viewH).coerceIn(0f, 1f)
        val rx = (nx * displayW).roundToInt().coerceIn(0, displayW - 1)
        val ry = (ny * displayH).roundToInt().coerceIn(0, displayH - 1)
        return rx to ry
    }
}
