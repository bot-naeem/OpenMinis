package com.minis.app.tools

import com.minis.app.root.RootShell
import com.minis.core.SafeJson
import com.minis.core.ShellGuard
import com.minis.core.ToolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * Controlled Root/host shell tool guarded by [ShellGuard].
 */
object ShellTool {

    suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val cmd = SafeJson.string(args, "command").trim()
        when (val decision = ShellGuard.check(cmd)) {
            is ShellGuard.Decision.Block -> return@withContext ToolResult(decision.reason, success = false)
            ShellGuard.Decision.Allow -> Unit
        }
        val timeoutMs = SafeJson.long(args, "timeout_sec", 30L).coerceIn(1L, 120L) * 1000L
        val res = if (RootShell.isRootGranted()) {
            RootShell.runSu(cmd, timeoutMs)
        } else {
            RootShell.runSh(cmd, timeoutMs)
        } ?: return@withContext ToolResult("Failed to start shell process", success = false)

        val body = buildString {
            append("exit_code=").append(res.exitCode)
            if (res.stdout.isNotBlank()) append("\nstdout:\n").append(res.stdout.trimEnd())
            if (res.stderr.isNotBlank()) append("\nstderr:\n").append(res.stderr.trimEnd())
        }
        ToolResult(output = body, success = res.exitCode == 0)
    }
}
