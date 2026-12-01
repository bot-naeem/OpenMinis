package com.openminis.app.tools

import com.openminis.app.tools.ScreenPerceptionFusion.Box
import com.openminis.app.tools.ScreenPerceptionFusion.PerceptionMode
import com.openminis.app.tools.ScreenPerceptionFusion.RawNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenPerceptionFusionTest {

    private fun richA11yNodes(): List<RawNode> = (1..8).map { i ->
        RawNode(
            text = "Button $i",
            contentDesc = "",
            className = "android.widget.Button",
            bounds = Box(50, i * 100, 300, i * 100 + 80),
            clickable = true,
        )
    }

    @Test
    fun `parse maps mode aliases accurately`() {
        assertEquals(PerceptionMode.AUTO, PerceptionMode.parse(null))
        assertEquals(PerceptionMode.AUTO, PerceptionMode.parse("auto"))
        assertEquals(PerceptionMode.A11Y, PerceptionMode.parse("a11y"))
        assertEquals(PerceptionMode.A11Y, PerceptionMode.parse("L1"))
        assertEquals(PerceptionMode.OCR, PerceptionMode.parse("ocr"))
        assertEquals(PerceptionMode.OCR, PerceptionMode.parse("l2"))
        assertEquals(PerceptionMode.VISION, PerceptionMode.parse("vision"))
        assertEquals(PerceptionMode.VISION, PerceptionMode.parse("L3"))
    }

    @Test
    fun `shouldRunOcr skips OCR for rich L1 in auto mode and runs when sparse or explicit`() {
        val rich = richA11yNodes()
        val sparse = rich.take(2)

        assertFalse(ScreenPerceptionFusion.shouldRunOcr(PerceptionMode.A11Y, sparse))
        assertFalse(ScreenPerceptionFusion.shouldRunOcr(PerceptionMode.AUTO, rich))
        assertTrue(ScreenPerceptionFusion.shouldRunOcr(PerceptionMode.AUTO, sparse))
        assertTrue(ScreenPerceptionFusion.shouldRunOcr(PerceptionMode.OCR, rich))
    }

    @Test
    fun `shouldAttachImage enforces explicit modes and escalates auto on stall or sparsity`() {
        val richFused = ScreenPerceptionFusion.fuseElements(richA11yNodes(), emptyList(), 720, 1600, 720, 1600)
        val sparseFused = richFused.take(2)

        assertFalse(ScreenPerceptionFusion.shouldAttachImage(PerceptionMode.A11Y, sparseFused, false))
        assertFalse(ScreenPerceptionFusion.shouldAttachImage(PerceptionMode.OCR, sparseFused, false))
        assertTrue(ScreenPerceptionFusion.shouldAttachImage(PerceptionMode.VISION, richFused, true))

        assertFalse(ScreenPerceptionFusion.shouldAttachImage(PerceptionMode.AUTO, richFused, screenChanged = true))
        assertTrue(ScreenPerceptionFusion.shouldAttachImage(PerceptionMode.AUTO, richFused, screenChanged = false))
        assertTrue(ScreenPerceptionFusion.shouldAttachImage(PerceptionMode.AUTO, sparseFused, screenChanged = true))
    }

    @Test
    fun `fuseElements enriches unlabelled A11y node and deduplicates overlapping OCR`() {
        val a11y = listOf(
            // Unlabelled clickable button — should be enriched by OCR
            RawNode("", "", "android.widget.FrameLayout", Box(100, 200, 400, 300), clickable = true),
            // Already labelled button — overlapping OCR should be suppressed
            RawNode("确认支付", "", "android.widget.Button", Box(100, 500, 400, 600), clickable = true),
        )
        val ocr = listOf(
            "立即下单" to Box(150, 220, 350, 280),
            "确认支付" to Box(120, 510, 380, 590),
            "自定义浮层按钮" to Box(100, 800, 360, 860),
        )

        val fused = ScreenPerceptionFusion.fuseElements(
            a11yNodes = a11y,
            ocrNodes = ocr,
            bitmapW = 720,
            bitmapH = 1600,
            screenW = 720,
            screenH = 1600,
        )

        assertEquals(3, fused.size)
        assertEquals("立即下单", fused[0].text)
        assertEquals("a11y+ocr", fused[0].source)
        assertEquals("确认支付", fused[1].text)
        assertEquals("a11y", fused[1].source)
        assertEquals("自定义浮层按钮", fused[2].text)
        assertEquals("ocr", fused[2].source)
    }

    @Test
    fun `ScreenTool parseIntValue handles bracketed strings, numbers, and decimals`() {
        assertEquals(500, ScreenTool.parseIntValue("[500]"))
        assertEquals(500, ScreenTool.parseIntValue("500"))
        assertEquals(500, ScreenTool.parseIntValue(500))
        assertEquals(500, ScreenTool.parseIntValue(499.6))
        assertEquals(null, ScreenTool.parseIntValue("abc"))
        assertEquals(Pair(500, 300), ScreenTool.parsePoint("[500, 300]"))
    }
}
