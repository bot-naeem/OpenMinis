package com.minis.app.a11y

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Minimal AccessibilityService dedicated to multi-display UI tree extraction
 * and non-intrusive ACTION_SET_TEXT input (never touches the physical IME).
 */
class MinisA11yService : AccessibilityService() {

    companion object {
        @Volatile
        private var instance: MinisA11yService? = null

        fun get(): MinisA11yService? = instance
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun rootNodes(displayId: Int = Display.DEFAULT_DISPLAY): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        if (displayId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                windowsOnAllDisplays.get(displayId)?.forEach { w -> w.root?.let(out::add) }
            }
            return out
        }
        runCatching { windows?.forEach { w -> w.root?.let(out::add) } }
        if (out.isEmpty()) runCatching { rootInActiveWindow?.let(out::add) }
        return out
    }

    fun setTextOnDisplay(displayId: Int, text: String, targetX: Int? = null, targetY: Int? = null): Boolean {
        val roots = rootNodes(displayId)
        val editable = findEditable(roots, targetX, targetY) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findEditable(
        roots: List<AccessibilityNodeInfo>,
        x: Int?,
        y: Int?,
    ): AccessibilityNodeInfo? {
        if (x != null && y != null) {
            for (r in roots) {
                val hit = findEditableAt(r, x, y)
                if (hit != null) return hit
            }
        }
        for (r in roots) {
            val f = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (f != null && f.isEditable) return f
        }
        for (r in roots) {
            val any = findFirst(r) { it.isEditable && it.isFocused }
                ?: findFirst(r) { it.isEditable }
            if (any != null) return any
        }
        return null
    }

    private fun findEditableAt(node: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.contains(x, y)) return null
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val hit = findEditableAt(c, x, y)
            if (hit != null) return hit
        }
        return if (node.isEditable) node else null
    }

    private fun findFirst(
        node: AccessibilityNodeInfo,
        pred: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (pred(node)) return node
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            val hit = findFirst(c, pred)
            if (hit != null) return hit
        }
        return null
    }
}
