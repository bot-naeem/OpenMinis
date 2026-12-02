package com.minis.core

import kotlinx.serialization.Serializable

@Serializable
enum class ThinkingEffort(val wireValue: String?) {
    OFF(null),
    HIGH("high"),
    MAX("high"), // Mapped to highest standard OpenAI-compatible effort
}

@Serializable
data class ProviderPreset(
    val id: String,
    val name: String,
    val baseUrl: String,
    val defaultModel: String,
    val keyHint: String,
)

object ProviderPresets {
    val all: List<ProviderPreset> = listOf(
        ProviderPreset(
            id = "nvidia_nim",
            name = "NVIDIA NIM",
            baseUrl = "https://integrate.api.nvidia.com/v1",
            defaultModel = "deepseek-ai/deepseek-v3.2",
            keyHint = "nvapi-...",
        ),
        ProviderPreset(
            id = "deepseek",
            name = "DeepSeek",
            baseUrl = "https://api.deepseek.com/v1",
            defaultModel = "deepseek-reasoner",
            keyHint = "sk-...",
        ),
        ProviderPreset(
            id = "openai",
            name = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            defaultModel = "gpt-4o",
            keyHint = "sk-...",
        ),
        ProviderPreset(
            id = "openrouter",
            name = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            defaultModel = "anthropic/claude-sonnet-4",
            keyHint = "sk-or-...",
        ),
        ProviderPreset(
            id = "glm",
            name = "智谱 GLM",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            defaultModel = "glm-4-plus",
            keyHint = "API Key...",
        ),
        ProviderPreset(
            id = "custom",
            name = "自定义 OpenAI 兼容",
            baseUrl = "",
            defaultModel = "",
            keyHint = "sk-...",
        ),
    )
}

@Serializable
data class NanoConfig(
    val presetId: String = "nvidia_nim",
    val baseUrl: String = "https://integrate.api.nvidia.com/v1",
    val apiKey: String = "",
    val model: String = "deepseek-ai/deepseek-v3.2",
    val thinking: ThinkingEffort = ThinkingEffort.MAX,
    val virtualDisplayEnabled: Boolean = true,
    val autoPreviewEnabled: Boolean = true,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
) {
    val normalizedBaseUrl: String
        get() = baseUrl.trim().trimEnd('/')

    companion object {
        const val DEFAULT_SYSTEM_PROMPT =
            "You are Minis Nano, a concise, autonomous Root Android AI assistant. " +
                "Use `shell` for files, logs, memory (/sdcard/Minis/memory.md), and system queries. " +
                "Use `screen` to launch and operate Android apps on the hidden virtual display. " +
                "Use `schedule` to set timed autonomous tasks. Be direct and verify results."
    }
}

@Serializable
data class ToolCallRecord(
    val id: String,
    val name: String,
    val argumentsJson: String,
)

@Serializable
data class ChatMessage(
    val id: String,
    val role: String, // "user" | "assistant" | "tool"
    val content: String = "",
    val reasoning: String = "",
    val toolCalls: List<ToolCallRecord> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val imageBase64: String? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

@Serializable
data class SessionMeta(
    val id: String,
    val title: String,
    val updatedAtMs: Long,
)

@Serializable
data class ScheduledJob(
    val id: String,
    val prompt: String,
    val triggerAtMs: Long,
    val dailyTime: String? = null, // "HH:mm" when recurring daily
)

sealed interface AgentPhase {
    data object Idle : AgentPhase
    data object Streaming : AgentPhase
    data class RunningTool(val toolName: String) : AgentPhase
    data class Failed(val message: String) : AgentPhase
}

data class SessionState(
    val sessionId: String,
    val title: String = "新对话",
    val messages: List<ChatMessage> = emptyList(),
    val phase: AgentPhase = AgentPhase.Idle,
    val streamingContent: String = "",
    val streamingReasoning: String = "",
)
