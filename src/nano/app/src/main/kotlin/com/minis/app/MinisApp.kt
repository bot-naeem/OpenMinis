package com.minis.app

import android.app.Application
import com.minis.app.tools.ScheduleTool
import com.minis.app.tools.ScreenTool
import com.minis.app.tools.ShellTool
import com.minis.core.AgentLoop
import com.minis.core.NanoConfig
import com.minis.core.OpenAiClient
import com.minis.core.SessionStore
import com.minis.core.ToolExecutor
import com.minis.core.ToolRegistry
import com.minis.core.ToolResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Manual DI root — zero Hilt/Dagger/KSP overhead.
 */
class MinisApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var store: SessionStore
        private set
    lateinit var llmClient: OpenAiClient
        private set
    lateinit var screenTool: ScreenTool
        private set
    lateinit var scheduleTool: ScheduleTool
        private set
    lateinit var agentLoop: AgentLoop
        private set

    private val _config = MutableStateFlow(NanoConfig())
    val config: StateFlow<NanoConfig> = _config.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        store = SessionStore(File(filesDir, "minis_nano"))
        _config.value = store.loadConfig()
        llmClient = OpenAiClient()
        screenTool = ScreenTool(this) { _config.value }
        scheduleTool = ScheduleTool(this, store)

        val executor = ToolExecutor { name, args, _ ->
            when (name) {
                ToolRegistry.TOOL_SHELL -> ShellTool.execute(args)
                ToolRegistry.TOOL_SCREEN -> screenTool.execute(args)
                ToolRegistry.TOOL_SCHEDULE -> scheduleTool.execute(args)
                else -> ToolResult("Unknown tool: $name", success = false)
            }
        }
        agentLoop = AgentLoop(store, llmClient, executor, appScope)
    }

    fun updateConfig(transform: (NanoConfig) -> NanoConfig) {
        val updated = transform(_config.value)
        _config.value = updated
        store.saveConfig(updated)
    }
}
