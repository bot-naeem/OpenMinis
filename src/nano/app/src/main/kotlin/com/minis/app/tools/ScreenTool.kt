package com.minis.app.tools

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import com.minis.app.a11y.MinisA11yService
import com.minis.app.display.VirtualDisplayManager
import com.minis.app.root.RootShell
import com.minis.core.NanoConfig
import com.minis.core.SafeJson
import com.minis.core.ToolResult
import com.minis.core.VirtualDisplayProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Single-path Root VirtualDisplay automation tool.
 * Zero fallback spaghetti: when VirtualDisplay mode is active, never hijacks Display 0.
 */
class ScreenTool(
    private val context: Context,
    private val configProvider: () -> NanoConfig,
) {
    private data class UiNode(val id: Int, val text: String, val bounds: Rect, val cx: Int, val cy: Int)

    private val lastNodes = ConcurrentHashMap<Int, UiNode>()

    suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val action = SafeJson.string(args, "action").trim().lowercase()
        if (action.isEmpty()) return@withContext ToolResult("Missing required field: action", success = false)

        val cfg = configProvider()
        val vInfo = VirtualDisplayManager.ensureReady(context, autoPreview = cfg.autoPreviewEnabled)
            ?: return@withContext ToolResult(
                "VirtualDisplay unavailable: ${VirtualDisplayManager.snapshot.value.lastError ?: "Root required"}",
                success = false,
            )

        val did = vInfo.displayId
        val w = vInfo.width
        val h = vInfo.height
        val captureAfter = SafeJson.bool(args, "capture_after", false)

        val result = when (action) {
            "view" -> captureView(did, w, h, SafeJson.string(args, "mode", "auto"))
            "launch" -> doLaunch(did, SafeJson.string(args, "app"))
            "tap" -> {
                val (rx, ry) = resolveCoords(args, w, h)
                    ?: return@withContext ToolResult("tap requires element, point, or x/y", success = false)
                runInput(did, "tap", rx.toString(), ry.toString())
            }
            "swipe" -> {
                val (sx, sy) = resolveCoords(args, w, h)
                    ?: return@withContext ToolResult("swipe requires start x/y", success = false)
                val tx = SafeJson.int(args, "to_x")
                val ty = SafeJson.int(args, "to_y")
                if (tx == null || ty == null) return@withContext ToolResult("swipe requires to_x and to_y", success = false)
                val (ex, ey) = norm(tx, ty, w, h)
                val dur = SafeJson.long(args, "duration_ms", 300L).coerceIn(50L, 4000L)
                runInput(did, "swipe", sx.toString(), sy.toString(), ex.toString(), ey.toString(), dur.toString())
            }
            "type" -> doType(did, args, w, h)
            "key" -> doKey(did, SafeJson.string(args, "key"))
            "wait" -> {
                val ms = SafeJson.long(args, "duration_ms", 1000L).coerceIn(100L, 10_000L)
                delay(ms)
                ToolResult("""{"ok":true,"action":"wait","ms":$ms}""")
            }
            "takeover" -> {
                val moved = VirtualDisplayManager.bringToMainScreen(context)
                ToolResult("""{"ok":true,"action":"takeover","moved_to_main":$moved}""")
            }
            else -> ToolResult("Unknown screen action: $action", success = false)
        }

        if (captureAfter && result.success && action != "view" && action != "takeover") {
            delay(450L)
            return@withContext captureView(did, w, h, SafeJson.string(args, "mode", "auto"))
        }
        result
    }

    private fun captureView(displayId: Int, w: Int, h: Int, rawMode: String): ToolResult {
        val mode = rawMode.trim().lowercase()
        val nodes = collectA11yNodes(displayId, w, h)
        lastNodes.clear()
        nodes.forEach { lastNodes[it.id] = it }

        val attachImage = when (mode) {
            "a11y" -> false
            "vision" -> true
            else -> nodes.size < 4
        }
        val b64 = if (attachImage) {
            VirtualDisplayManager.captureJpeg(maxEdge = 1080, quality = 75)
                ?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
        } else null

        val json = buildJsonObject {
            put("ok", true)
            put("display_id", displayId)
            put("width", w)
            put("height", h)
            put("image_attached", b64 != null)
            put("elements_count", nodes.size)
            put(
                "elements",
                buildJsonArray {
                    for (n in nodes) {
                        add(
                            buildJsonObject {
                                put("id", n.id)
                                if (n.text.isNotEmpty()) put("text", n.text)
                                put("center", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(n.cx)); add(kotlinx.serialization.json.JsonPrimitive(n.cy)) })
                            },
                        )
                    }
                },
            )
        }
        return ToolResult(output = json.toString(), success = true, imageBase64 = b64)
    }

    private fun doLaunch(displayId: Int, target: String): ToolResult {
        val pkg = resolvePackage(target) ?: return ToolResult("Cannot resolve app: $target", success = false)
        var comp = runCatching {
            context.packageManager.getLaunchIntentForPackage(pkg)?.component?.flattenToShortString()
        }.getOrNull()
        if (comp.isNullOrBlank()) {
            val out = RootShell.runSu(
                "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $pkg | tail -n 1",
                3000L,
            )?.stdout?.trim()
            if (!out.isNullOrBlank() && out.contains("/") && !out.contains("No activity")) comp = out
        }
        val cmd = VirtualDisplayProtocol.buildLaunchCommand(displayId, pkg, comp)
        val res = RootShell.runSu(cmd, 5000L)
        val combined = "${res?.stdout.orEmpty()} ${res?.stderr.orEmpty()}".trim()
        if (res?.exitCode == 0 && !combined.contains("Error:", ignoreCase = true)) {
            VirtualDisplayManager.recordPackage(pkg)
            return ToolResult("""{"ok":true,"action":"launch","package":"$pkg","display_id":$displayId}""")
        }
        return ToolResult("Launch failed for $pkg on display $displayId: $combined", success = false)
    }

    private suspend fun doType(displayId: Int, args: JsonObject, w: Int, h: Int): ToolResult {
        val text = SafeJson.string(args, "text")
        if (text.isEmpty()) return ToolResult("type requires text", success = false)
        val coords = resolveCoords(args, w, h)
        if (coords != null) {
            runInput(displayId, "tap", coords.first.toString(), coords.second.toString())
            delay(350L)
        }
        val a11y = MinisA11yService.get()
        if (a11y != null && a11y.setTextOnDisplay(displayId, text, coords?.first, coords?.second)) {
            return ToolResult("""{"ok":true,"action":"type","backend":"a11y"}""")
        }
        if (text.all { it.code <= 127 }) {
            val escaped = text.replace(" ", "%s").replace("'", "\\'")
            return runInput(displayId, "text", escaped)
        }
        return ToolResult("Enable Minis Nano Accessibility for non-ASCII text input on virtual display", success = false)
    }

    private fun doKey(displayId: Int, rawKey: String): ToolResult {
        val k = rawKey.trim().lowercase()
        if (k == "home" || k == "recents") {
            return ToolResult("home/recents disabled on virtual display; use action='launch' instead", success = false)
        }
        val code = k.toIntOrNull() ?: when (k) {
            "back" -> 4; "enter" -> 66; "delete", "del" -> 67; "tab" -> 61; "space" -> 62; else -> null
        } ?: return ToolResult("Unknown key: $rawKey", success = false)
        return runInput(displayId, "keyevent", code.toString())
    }

    private fun runInput(displayId: Int, vararg args: String): ToolResult {
        val cmd = VirtualDisplayProtocol.buildInputCommand(displayId, *args)
        val res = RootShell.runSu(cmd, 5000L)
        return if (res?.exitCode == 0) ToolResult("""{"ok":true,"display_id":$displayId}""")
        else ToolResult("input failed: ${res?.stderr ?: "su failed"}", success = false)
    }

    private fun resolveCoords(args: JsonObject, w: Int, h: Int): Pair<Int, Int>? {
        SafeJson.int(args, "element")?.let { id ->
            val n = lastNodes[id] ?: return null
            return n.bounds.centerX().coerceIn(0, w) to n.bounds.centerY().coerceIn(0, h)
        }
        SafeJson.point(args, "point")?.let { (px, py) -> return norm(px, py, w, h) }
        val x = SafeJson.int(args, "x")
        val y = SafeJson.int(args, "y")
        if (x != null && y != null) return norm(x, y, w, h)
        return null
    }

    private fun norm(x: Int, y: Int, w: Int, h: Int): Pair<Int, Int> {
        val rx = if (x in 0..1000) (x / 1000f * w).roundToInt() else x
        val ry = if (y in 0..1000) (y / 1000f * h).roundToInt() else y
        return rx.coerceIn(0, w) to ry.coerceIn(0, h)
    }

    private fun collectA11yNodes(displayId: Int, w: Int, h: Int): List<UiNode> {
        val a11y = MinisA11yService.get() ?: return emptyList()
        val raw = ArrayList<Pair<String, Rect>>()
        val seen = HashSet<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 18 || raw.size >= 60) return
            if (!n.isVisibleToUser) return
            val r = Rect().also { n.getBoundsInScreen(it) }
            val label = (n.text?.toString()?.trim().orEmpty()).ifEmpty { n.contentDescription?.toString()?.trim().orEmpty() }
            if (r.width() > 10 && r.height() > 10 && (n.isClickable || n.isEditable || label.isNotEmpty())) {
                val key = "${r.left},${r.top},${r.right},${r.bottom}"
                if (seen.add(key)) raw.add(label to r)
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        a11y.rootNodes(displayId).forEach { walk(it, 0) }
        raw.sortWith(compareBy({ it.second.top / 40 }, { it.second.left }))
        return raw.mapIndexed { idx, (label, r) ->
            UiNode(
                id = idx + 1,
                text = label,
                bounds = r,
                cx = (r.centerX() * 1000f / w).roundToInt().coerceIn(0, 1000),
                cy = (r.centerY() * 1000f / h).roundToInt().coerceIn(0, 1000),
            )
        }
    }

    private fun resolvePackage(target: String): String? {
        val t = target.trim()
        if (t.isEmpty()) return null
        if (t.contains(".")) return t
        val aliases = mapOf(
            "deepseek" to "com.deepseek.chat", "深度求索" to "com.deepseek.chat",
            "微信" to "com.tencent.mm", "wechat" to "com.tencent.mm",
            "支付宝" to "com.eg.android.AlipayGphone", "淘宝" to "com.taobao.taobao",
            "美团" to "com.sankuai.meituan", "小红书" to "com.xingin.xhs",
            "抖音" to "com.ss.android.ugc.aweme", "高德地图" to "com.autonavi.minimap",
            "设置" to "com.android.settings", "settings" to "com.android.settings",
        )
        aliases[t.lowercase()]?.let { return it }
        val pm = context.packageManager
        val acts = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        return acts.firstOrNull { it.loadLabel(pm).toString().contains(t, ignoreCase = true) }?.activityInfo?.packageName
    }
}
