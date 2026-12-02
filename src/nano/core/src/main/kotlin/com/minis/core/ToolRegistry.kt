package com.minis.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class ToolResult(
    val output: String,
    val success: Boolean = true,
    val imageBase64: String? = null,
)

fun interface ToolExecutor {
    suspend fun execute(name: String, args: JsonObject, sessionId: String): ToolResult
}

/**
 * Minimal 3-tool orthogonal surface:
 *   1. `shell`    — Root/host shell with ShellGuard circuit breaker
 *   2. `screen`   — Root hidden VirtualDisplay automation (view/launch/tap/swipe/type/key/wait/takeover)
 *   3. `schedule` — AlarmManager autonomous wakeup scheduler
 */
object ToolRegistry {

    const val TOOL_SHELL = "shell"
    const val TOOL_SCREEN = "screen"
    const val TOOL_SCHEDULE = "schedule"

    val schemas: JsonArray = buildJsonArray {
        add(
            functionTool(
                name = TOOL_SHELL,
                description = "Execute a shell command on Android (with Root when available). " +
                    "Use for file read/write, logs, package queries, and persistent memory (/sdcard/Minis/memory.md).",
                properties = buildJsonObject {
                    put("command", prop("string", "Shell command to execute."))
                    put("timeout_sec", prop("integer", "Timeout in seconds (default 30, max 120)."))
                },
                required = listOf("command"),
            )
        )
        add(
            functionTool(
                name = TOOL_SCREEN,
                description = "Operate Android apps on the hidden Root virtual display without disturbing the main screen. " +
                    "Actions: view (perceive screen via A11y or vision), launch (open app by name/package), " +
                    "tap, swipe, type, key (back/enter/delete), wait, takeover (move app to main display for human input).",
                properties = buildJsonObject {
                    put(
                        "action",
                        prop(
                            "string",
                            "Screen action to execute.",
                            enum = listOf("view", "launch", "tap", "swipe", "type", "key", "wait", "takeover"),
                        ),
                    )
                    put("mode", prop("string", "For view: 'auto' (default), 'a11y' (fast text only), or 'vision' (attach screenshot).", enum = listOf("auto", "a11y", "vision")))
                    put("app", prop("string", "App display name (e.g. 'DeepSeek', '设置') or package name for launch."))
                    put("element", prop("integer", "Element ID from the last screen view."))
                    put("x", prop("integer", "Normalized X (0..1000) for tap or swipe start."))
                    put("y", prop("integer", "Normalized Y (0..1000) for tap or swipe start."))
                    put("to_x", prop("integer", "Normalized target X (0..1000) for swipe."))
                    put("to_y", prop("integer", "Normalized target Y (0..1000) for swipe."))
                    put("text", prop("string", "Text to type for type action."))
                    put("clear", prop("boolean", "Clear field before typing."))
                    put("key", prop("string", "Key name: back, enter, delete, tab, space."))
                    put("duration_ms", prop("integer", "Duration in ms for swipe or wait."))
                    put("capture_after", prop("boolean", "Perceive the updated screen immediately after action."))
                },
                required = listOf("action"),
            )
        )
        add(
            functionTool(
                name = TOOL_SCHEDULE,
                description = "Manage autonomous scheduled agent wakeups via AlarmManager.",
                properties = buildJsonObject {
                    put("action", prop("string", "Schedule operation.", enum = listOf("list", "add", "remove")))
                    put("id", prop("string", "Job ID (required for remove)."))
                    put("delay_minutes", prop("integer", "One-shot delay in minutes from now."))
                    put("daily_time", prop("string", "Daily recurrence time in HH:mm (24h)."))
                    put("prompt", prop("string", "Instruction the agent will execute when woken up."))
                },
                required = listOf("action"),
            )
        )
    }

    private fun functionTool(
        name: String,
        description: String,
        properties: JsonObject,
        required: List<String>,
    ): JsonObject = buildJsonObject {
        put("type", "function")
        put(
            "function",
            buildJsonObject {
                put("name", name)
                put("description", description)
                put(
                    "parameters",
                    buildJsonObject {
                        put("type", "object")
                        put("properties", properties)
                        put("required", JsonArray(required.map { JsonPrimitive(it) }))
                    },
                )
            },
        )
    }

    private fun prop(type: String, description: String, enum: List<String>? = null): JsonObject = buildJsonObject {
        put("type", type)
        put("description", description)
        if (enum != null) {
            put("enum", JsonArray(enum.map { JsonPrimitive(it) }))
        }
    }
}
