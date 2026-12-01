package com.openminis.app.tools

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin 3-tier perception scheduler and A11y + OCR fusion logic:
 *   L1: Accessibility Tree (fast, zero-image)
 *   L2: On-device OCR (fills missing labels on custom-drawn UIs, zero-image)
 *   L3: VLM Vision (attaches JPEG screenshot when explicitly requested or auto-escalated)
 */
object ScreenPerceptionFusion {

    enum class PerceptionMode(val wireName: String) {
        AUTO("auto"),
        A11Y("a11y"),
        OCR("ocr"),
        VISION("vision");

        companion object {
            fun parse(raw: String?): PerceptionMode {
                return when (raw?.trim()?.lowercase()) {
                    "a11y", "l1", "tree" -> A11Y
                    "ocr", "l2", "text", "text_only" -> OCR
                    "vision", "l3", "image", "always" -> VISION
                    else -> AUTO
                }
            }
        }
    }

    data class Box(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val area: Long get() = width.toLong() * height.toLong()
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2

        fun contains(x: Int, y: Int): Boolean = x in left..right && y in top..bottom
    }

    data class RawNode(
        val text: String,
        val contentDesc: String,
        val className: String,
        val bounds: Box,
        val clickable: Boolean,
        val source: String = "a11y",
    )

    data class FusedNode(
        val id: Int,
        val text: String,
        val contentDesc: String,
        val className: String,
        val bounds: Box,
        val centerNormalized: Pair<Int, Int>,
        val clickable: Boolean,
        val source: String,
    )

    /**
     * Decides whether L2 (on-device OCR) should run given the requested [mode]
     * and the L1 [a11yNodes] already collected.
     */
    fun shouldRunOcr(mode: PerceptionMode, a11yNodes: List<RawNode>): Boolean {
        return when (mode) {
            PerceptionMode.A11Y -> false
            PerceptionMode.OCR -> true
            PerceptionMode.VISION -> isA11yInsufficient(a11yNodes)
            PerceptionMode.AUTO -> isA11yInsufficient(a11yNodes)
        }
    }

    /**
     * Heuristic for whether the L1 accessibility tree alone looks sparse or
     * contains mostly unlabelled clickable icons (common in custom-drawn apps,
     * WebViews, mini-programs, and games).
     */
    fun isA11yInsufficient(a11yNodes: List<RawNode>): Boolean {
        if (a11yNodes.size < 6) return true
        val labelledCount = a11yNodes.count { it.text.isNotBlank() || it.contentDesc.isNotBlank() }
        if (labelledCount < 3) return true
        val unlabelledClickable = a11yNodes.count {
            it.clickable && it.text.isBlank() && it.contentDesc.isBlank()
        }
        return unlabelledClickable >= 4 && unlabelledClickable * 2 >= a11yNodes.size
    }

    /**
     * Decides whether L3 (attaching the screenshot image to the model) should
     * fire. Pure-text modes (`A11Y`, `OCR`) never attach images; `VISION`
     * always attaches; `AUTO` escalates only when text perception is sparse or
     * the screen did not change since the previous step.
     */
    fun shouldAttachImage(
        mode: PerceptionMode,
        fusedNodes: List<FusedNode>,
        screenChanged: Boolean,
    ): Boolean {
        return when (mode) {
            PerceptionMode.A11Y, PerceptionMode.OCR -> false
            PerceptionMode.VISION -> true
            PerceptionMode.AUTO -> {
                if (!screenChanged) return true
                if (fusedNodes.size < 4) return true
                val labelled = fusedNodes.count { it.text.isNotBlank() || it.contentDesc.isNotBlank() }
                labelled < 2
            }
        }
    }

    fun iou(a: Box, b: Box): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        if (interRight <= interLeft || interBottom <= interTop) return 0f
        val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
        val unionArea = a.area + b.area - interArea
        if (unionArea <= 0L) return 0f
        return interArea.toFloat() / unionArea.toFloat()
    }

    /**
     * Merges L1 [a11yNodes] with L2 [ocrNodes] (mapped from [bitmapW]x[bitmapH]
     * into [screenW]x[screenH]).
     *
     * Rules:
     * 1. If an OCR text block lands inside an unlabelled A11y node, enrich that
     *    A11y node's text while keeping its exact clickable bounds.
     * 2. If an OCR block substantially overlaps an already-labelled A11y node
     *    (IoU >= 0.4 or same text inside the node), suppress the duplicate.
     * 3. Otherwise append it as a new `source="ocr"` element so the model can
     *    still target it via `screen_touch(element=id)`.
     */
    fun fuseElements(
        a11yNodes: List<RawNode>,
        ocrNodes: List<Pair<String, Box>>,
        bitmapW: Int,
        bitmapH: Int,
        screenW: Int,
        screenH: Int,
        maxElements: Int = 80,
    ): List<FusedNode> {
        val safeW = screenW.coerceAtLeast(1)
        val safeH = screenH.coerceAtLeast(1)
        val scaleX = if (bitmapW > 0) safeW.toFloat() / bitmapW.toFloat() else 1f
        val scaleY = if (bitmapH > 0) safeH.toFloat() / bitmapH.toFloat() else 1f

        val merged = a11yNodes.map { it.copy() }.toMutableList()

        for ((rawText, rawBox) in ocrNodes) {
            val text = rawText.trim()
            if (text.isEmpty()) continue
            val mappedBox = Box(
                left = (rawBox.left * scaleX).roundToInt().coerceIn(0, safeW),
                top = (rawBox.top * scaleY).roundToInt().coerceIn(0, safeH),
                right = (rawBox.right * scaleX).roundToInt().coerceIn(0, safeW),
                bottom = (rawBox.bottom * scaleY).roundToInt().coerceIn(0, safeH),
            )
            if (mappedBox.width < 6 || mappedBox.height < 6) continue

            // Check for an unlabelled A11y node that encloses this OCR center.
            val unlabelledIdx = merged.indexOfFirst { node ->
                node.source == "a11y" &&
                    node.text.isBlank() &&
                    node.contentDesc.isBlank() &&
                    node.bounds.contains(mappedBox.centerX, mappedBox.centerY) &&
                    node.bounds.area <= mappedBox.area * 16L
            }
            if (unlabelledIdx >= 0) {
                val target = merged[unlabelledIdx]
                merged[unlabelledIdx] = target.copy(text = text, source = "a11y+ocr")
                continue
            }

            // Skip if already covered by an overlapping or containing labelled node.
            val duplicate = merged.any { node ->
                val sameOrContainedText = node.text.contains(text, ignoreCase = true) ||
                    node.contentDesc.contains(text, ignoreCase = true)
                val overlap = iou(node.bounds, mappedBox)
                overlap >= 0.4f || (sameOrContainedText && node.bounds.contains(mappedBox.centerX, mappedBox.centerY))
            }
            if (duplicate) continue

            if (merged.size < maxElements) {
                merged.add(
                    RawNode(
                        text = text,
                        contentDesc = "",
                        className = "OcrText",
                        bounds = mappedBox,
                        clickable = true,
                        source = "ocr",
                    )
                )
            }
        }

        merged.sortWith(compareBy({ it.bounds.top / 40 }, { it.bounds.left }))

        return merged.take(maxElements).mapIndexed { idx, node ->
            val normX = (node.bounds.centerX.toFloat() / safeW * 1000f).roundToInt().coerceIn(0, 1000)
            val normY = (node.bounds.centerY.toFloat() / safeH * 1000f).roundToInt().coerceIn(0, 1000)
            FusedNode(
                id = idx + 1,
                text = node.text,
                contentDesc = node.contentDesc,
                className = node.className,
                bounds = node.bounds,
                centerNormalized = normX to normY,
                clickable = node.clickable,
                source = node.source,
            )
        }
    }
}
