package com.minis.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Deterministic finite-state-machine Agent Loop.
 * Single source of truth: UI observes [state] exclusively.
 */
class AgentLoop(
    private val store: SessionStore,
    private val llm: LlmClient,
    private val tools: ToolExecutor,
    private val scope: CoroutineScope,
    private val maxStepsPerTurn: Int = 20,
) {
    private val _state = MutableStateFlow(SessionState(sessionId = newId()))
    val state: StateFlow<SessionState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    fun newSession() {
        cancel()
        _state.value = SessionState(sessionId = newId())
    }

    fun openSession(sessionId: String) {
        cancel()
        val msgs = store.loadMessages(sessionId)
        val title = msgs.firstOrNull { it.role == "user" && it.content.isNotBlank() }
            ?.content?.lineSequence()?.firstOrNull()?.trim()?.take(28) ?: "新对话"
        _state.value = SessionState(
            sessionId = sessionId,
            title = title,
            messages = msgs,
            phase = AgentPhase.Idle,
        )
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        _state.update {
            if (it.phase == AgentPhase.Idle) it
            else it.copy(phase = AgentPhase.Idle, streamingContent = "", streamingReasoning = "")
        }
    }

    fun send(userText: String, config: NanoConfig = store.loadConfig()): Job? {
        val trimmed = userText.trim()
        if (trimmed.isEmpty()) return null
        if (_state.value.phase is AgentPhase.Streaming || _state.value.phase is AgentPhase.RunningTool) {
            return null
        }

        val sid = _state.value.sessionId
        val userMsg = ChatMessage(id = newId(), role = "user", content = trimmed)
        store.appendMessage(sid, userMsg)

        _state.update { cur ->
            val newTitle = if (cur.messages.isEmpty()) trimmed.lineSequence().first().take(28) else cur.title
            cur.copy(
                title = newTitle,
                messages = cur.messages + userMsg,
                phase = AgentPhase.Streaming,
                streamingContent = "",
                streamingReasoning = "",
            )
        }

        val job = scope.launch {
            runLoop(sid, config)
        }
        activeJob = job
        return job
    }

    /** Blocking/suspending headless turn used by scheduled AlarmManager wakeups. */
    suspend fun runHeadless(sessionId: String, prompt: String, config: NanoConfig): String {
        val userMsg = ChatMessage(id = newId(), role = "user", content = prompt.trim())
        store.appendMessage(sessionId, userMsg)
        val history = store.loadMessages(sessionId).toMutableList()
        var lastAssistantText = ""

        for (step in 0 until maxStepsPerTurn) {
            val turn = llm.streamChat(config, history, ToolRegistry.schemas) { _, _ -> }
            val assistantMsg = ChatMessage(
                id = newId(),
                role = "assistant",
                content = turn.content,
                reasoning = turn.reasoning,
                toolCalls = turn.toolCalls,
            )
            store.appendMessage(sessionId, assistantMsg)
            history.add(assistantMsg)
            if (turn.content.isNotBlank()) lastAssistantText = turn.content

            if (turn.toolCalls.isEmpty()) break

            for (tc in turn.toolCalls) {
                val args = SafeJson.parseObjectOrEmpty(tc.argumentsJson)
                val res = runCatching { tools.execute(tc.name, args, sessionId) }
                    .getOrElse { ToolResult("Tool error: ${it.message}", success = false) }
                val toolMsg = ChatMessage(
                    id = newId(),
                    role = "tool",
                    content = res.output,
                    toolCallId = tc.id,
                    toolName = tc.name,
                    imageBase64 = res.imageBase64,
                )
                store.appendMessage(sessionId, toolMsg)
                history.add(toolMsg)
            }
        }
        return lastAssistantText.ifBlank { "定时任务执行完成" }
    }

    private suspend fun runLoop(sessionId: String, config: NanoConfig) {
        try {
            for (step in 0 until maxStepsPerTurn) {
                _state.update { it.copy(phase = AgentPhase.Streaming, streamingContent = "", streamingReasoning = "") }
                val turn = llm.streamChat(
                    config = config,
                    messages = _state.value.messages,
                    tools = ToolRegistry.schemas,
                ) { content, reasoning ->
                    _state.update { it.copy(streamingContent = content, streamingReasoning = reasoning) }
                }

                val assistantMsg = ChatMessage(
                    id = newId(),
                    role = "assistant",
                    content = turn.content,
                    reasoning = turn.reasoning,
                    toolCalls = turn.toolCalls,
                )
                store.appendMessage(sessionId, assistantMsg)
                _state.update {
                    it.copy(
                        messages = it.messages + assistantMsg,
                        streamingContent = "",
                        streamingReasoning = "",
                    )
                }

                if (turn.toolCalls.isEmpty()) {
                    _state.update { it.copy(phase = AgentPhase.Idle) }
                    return
                }

                for (tc in turn.toolCalls) {
                    _state.update { it.copy(phase = AgentPhase.RunningTool(tc.name)) }
                    val args = SafeJson.parseObjectOrEmpty(tc.argumentsJson)
                    val res = runCatching { tools.execute(tc.name, args, sessionId) }
                        .getOrElse { e ->
                            if (e is CancellationException) throw e
                            ToolResult("Tool '${tc.name}' error: ${e.message}", success = false)
                        }
                    val toolMsg = ChatMessage(
                        id = newId(),
                        role = "tool",
                        content = res.output,
                        toolCallId = tc.id,
                        toolName = tc.name,
                        imageBase64 = res.imageBase64,
                    )
                    store.appendMessage(sessionId, toolMsg)
                    _state.update { it.copy(messages = it.messages + toolMsg) }
                }
            }
            _state.update { it.copy(phase = AgentPhase.Failed("已达到单轮最大工具调用步数 ($maxStepsPerTurn)")) }
        } catch (ce: CancellationException) {
            _state.update { it.copy(phase = AgentPhase.Idle, streamingContent = "", streamingReasoning = "") }
            throw ce
        } catch (t: Throwable) {
            _state.update {
                it.copy(
                    phase = AgentPhase.Failed(t.message ?: t.javaClass.simpleName),
                    streamingContent = "",
                    streamingReasoning = "",
                )
            }
        }
    }

    private fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(12)
}
