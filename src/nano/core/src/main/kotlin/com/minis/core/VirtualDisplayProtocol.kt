package com.minis.core

import kotlin.math.roundToInt

/**
 * Pure-Kotlin geometry, protocol, and command helpers for the Root-driven
 * hidden VirtualDisplay subsystem.
 */
object VirtualDisplayProtocol {

    const val DEFAULT_WIDTH = 720
    const val DEFAULT_HEIGHT = 1600
    const val DEFAULT_DPI = 320

    // Omit FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS (1 << 9) so OEM ROMs (ColorOS/HyperOS)
    // do not treat the virtual display as an external desktop monitor.
    const val FLAG_PUBLIC = 1 shl 0
    const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
    const val FLAG_SUPPORTS_TOUCH = 1 shl 6
    const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    const val FLAG_TRUSTED = 1 shl 10

    const val TRUSTED_DISPLAY_FLAGS =
        FLAG_PUBLIC or
            FLAG_OWN_CONTENT_ONLY or
            FLAG_SUPPORTS_TOUCH or
            FLAG_DESTROY_CONTENT_ON_REMOVAL or
            FLAG_TRUSTED

    data class DisplaySpec(val width: Int, val height: Int, val dpi: Int)
    data class DisplayInfo(val displayId: Int, val width: Int, val height: Int, val dpi: Int)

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
        val scale = if (shortEdge > targetShortEdge) targetShortEdge.toFloat() / shortEdge else 1f
        val w = (((physicalW * scale) / 8f).roundToInt() * 8).coerceAtLeast(360)
        val h = (((physicalH * scale) / 8f).roundToInt() * 8).coerceAtLeast(640)
        val dpi = if (physicalDpi > 0) (physicalDpi * scale).roundToInt().coerceIn(160, 480) else DEFAULT_DPI
        return DisplaySpec(w, h, dpi)
    }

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

    fun parseCaptureHeader(line: String?): Int? {
        if (line.isNullOrBlank()) return null
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 2 || parts[0] != "OK") return null
        return parts[1].toIntOrNull()?.takeIf { it > 0 }
    }

    fun buildInputCommand(displayId: Int, vararg args: String): String {
        val prefix = if (displayId > 0) "input -d $displayId" else "input"
        return "$prefix ${args.joinToString(" ")}"
    }

    fun buildLaunchCommand(displayId: Int, pkg: String, componentShortName: String?): String {
        val displayFlag = if (displayId > 0) "--user 0 --display $displayId -f 0x18000000 " else ""
        return if (!componentShortName.isNullOrBlank()) {
            "am start ${displayFlag}-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $componentShortName"
        } else {
            "am start ${displayFlag}-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $pkg"
        }
    }

    fun mapPreviewTapToDisplay(
        tapX: Float,
        tapY: Float,
        viewW: Float,
        viewH: Float,
        displayW: Int,
        displayH: Int,
    ): Pair<Int, Int>? {
        if (viewW <= 0f || viewH <= 0f || displayW <= 0 || displayH <= 0) return null
        val rx = ((tapX / viewW).coerceIn(0f, 1f) * displayW).roundToInt().coerceIn(0, displayW - 1)
        val ry = ((tapY / viewH).coerceIn(0f, 1f) * displayH).roundToInt().coerceIn(0, displayH - 1)
        return rx to ry
    }
}
