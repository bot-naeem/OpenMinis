package com.minis.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class LlmTurnResult(
    val content: String,
    val reasoning: String,
    val toolCalls: List<ToolCallRecord>,
)

interface LlmClient {
    suspend fun streamChat(
        config: NanoConfig,
        messages: List<ChatMessage>,
        tools: JsonArray,
        onDelta: (content: String, reasoning: String) -> Unit,
    ): LlmTurnResult

    suspend fun listModels(config: NanoConfig): List<String>
}

/**
 * Single-protocol OpenAI Chat Completions SSE client.
 * Works natively with NVIDIA NIM, DeepSeek, OpenAI, OpenRouter, Zhipu GLM, Ollama, and relays.
 */
class OpenAiClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build(),
) : LlmClient {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    override suspend fun streamChat(
        config: NanoConfig,
        messages: List<ChatMessage>,
        tools: JsonArray,
        onDelta: (content: String, reasoning: String) -> Unit,
    ): LlmTurnResult = withContext(Dispatchers.IO) {
        val base = config.normalizedBaseUrl
        require(base.isNotEmpty()) { "API Base URL 未配置" }
        require(config.model.isNotBlank()) { "模型名称未配置" }

        val bodyJson = buildRequestBody(config, messages, tools).toString()
        val reqBuilder = Request.Builder()
            .url("$base/chat/completions")
            .post(bodyJson.toRequestBody(jsonMedia))
            .header("Accept", "text/event-stream")
        if (config.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${config.apiKey.trim()}")
        }

        val call = http.newCall(reqBuilder.build())
        call.execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string()?.take(500).orEmpty()
                throw IllegalStateException("HTTP ${resp.code}: $errBody")
            }
            val source = resp.body?.byteStream() ?: throw IllegalStateException("Empty SSE body")
            parseSseStream(BufferedReader(InputStreamReader(source, Charsets.UTF_8)), onDelta)
        }
    }

    override suspend fun listModels(config: NanoConfig): List<String> = withContext(Dispatchers.IO) {
        val base = config.normalizedBaseUrl
        if (base.isEmpty()) return@withContext emptyList()
        val reqBuilder = Request.Builder().url("$base/models").get()
        if (config.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${config.apiKey.trim()}")
        }
        http.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) return@withContext emptyList()
            val root = SafeJson.parseObjectOrEmpty(resp.body?.string())
            val data = root["data"] as? JsonArray ?: return@withContext emptyList()
            data.mapNotNull { el ->
                (el as? JsonObject)?.let { SafeJson.string(it, "id").takeIf { id -> id.isNotBlank() } }
            }.sorted()
        }
    }

    internal fun buildRequestBody(
        config: NanoConfig,
        messages: List<ChatMessage>,
        tools: JsonArray,
    ): JsonObject = buildJsonObject {
        put("model", config.model.trim())
        put("stream", true)
        config.thinking.wireValue?.let { put("reasoning_effort", it) }
        if (tools.isNotEmpty()) {
            put("tools", tools)
            put("tool_choice", "auto")
        }
        put(
            "messages",
            buildJsonArray {
                if (config.systemPrompt.isNotBlank()) {
                    add(
                        buildJsonObject {
                            put("role", "system")
                            put("content", config.systemPrompt)
                        },
                    )
                }
                for (msg in messages) {
                    add(encodeMessage(msg))
                }
            },
        )
    }

    private fun encodeMessage(msg: ChatMessage): JsonObject = buildJsonObject {
        put("role", msg.role)
        when (msg.role) {
            "tool" -> {
                msg.toolCallId?.let { put("tool_call_id", it) }
                if (msg.imageBase64 != null) {
                    put(
                        "content",
                        buildJsonArray {
                            add(buildJsonObject { put("type", "text"); put("text", msg.content) })
                            add(
                                buildJsonObject {
                                    put("type", "image_url")
                                    put(
                                        "image_url",
                                        buildJsonObject { put("url", "data:image/jpeg;base64,${msg.imageBase64}") },
                                    )
                                },
                            )
                        },
                    )
                } else {
                    put("content", msg.content)
                }
            }
            "assistant" -> {
                put("content", msg.content)
                if (msg.toolCalls.isNotEmpty()) {
                    put(
                        "tool_calls",
                        buildJsonArray {
                            for (tc in msg.toolCalls) {
                                add(
                                    buildJsonObject {
                                        put("id", tc.id)
                                        put("type", "function")
                                        put(
                                            "function",
                                            buildJsonObject {
                                                put("name", tc.name)
                                                put("arguments", tc.argumentsJson)
                                            },
                                        )
                                    },
                                )
                            }
                        },
                    )
                }
            }
            else -> put("content", msg.content)
        }
    }

    internal suspend fun parseSseStream(
        reader: BufferedReader,
        onDelta: (content: String, reasoning: String) -> Unit,
    ): LlmTurnResult {
        val contentBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        val tcIds = LinkedHashMap<Int, StringBuilder>()
        val tcNames = LinkedHashMap<Int, StringBuilder>()
        val tcArgs = LinkedHashMap<Int, StringBuilder>()

        while (true) {
            currentCoroutineContext().ensureActive()
            val rawLine = reader.readLine() ?: break
            val line = rawLine.trim()
            if (!line.startsWith("data:")) continue
            val payload = line.removePrefix("data:").trim()
            if (payload.isEmpty() || payload == "[DONE]") continue

            val obj = SafeJson.parseObjectOrEmpty(payload)
            val choices = obj["choices"] as? JsonArray ?: continue
            val first = choices.firstOrNull() as? JsonObject ?: continue
            val delta = first["delta"] as? JsonObject ?: continue

            val c = SafeJson.string(delta, "content")
            val r = SafeJson.string(delta, "reasoning_content").ifEmpty { SafeJson.string(delta, "reasoning") }
            if (c.isNotEmpty() || r.isNotEmpty()) {
                contentBuf.append(c)
                reasoningBuf.append(r)
                onDelta(contentBuf.toString(), reasoningBuf.toString())
            }

            val tcArr = delta["tool_calls"] as? JsonArray ?: continue
            for (tcEl in tcArr) {
                val tcObj = tcEl as? JsonObject ?: continue
                val idx = SafeJson.int(tcObj, "index") ?: 0
                val id = SafeJson.string(tcObj, "id")
                if (id.isNotEmpty()) tcIds.getOrPut(idx) { StringBuilder() }.append(id)
                val fn = tcObj["function"] as? JsonObject ?: continue
                val fnName = SafeJson.string(fn, "name")
                val fnArgs = SafeJson.string(fn, "arguments")
                if (fnName.isNotEmpty()) tcNames.getOrPut(idx) { StringBuilder() }.append(fnName)
                if (fnArgs.isNotEmpty()) tcArgs.getOrPut(idx) { StringBuilder() }.append(fnArgs)
            }
        }

        val calls = tcNames.keys.sorted().mapIndexed { i, idx ->
            ToolCallRecord(
                id = tcIds[idx]?.toString()?.ifBlank { "call_$i" } ?: "call_$i",
                name = tcNames[idx]?.toString().orEmpty(),
                argumentsJson = tcArgs[idx]?.toString().orEmpty().ifBlank { "{}" },
            )
        }.filter { it.name.isNotBlank() }

        return LlmTurnResult(
            content = contentBuf.toString(),
            reasoning = reasoningBuf.toString(),
            toolCalls = calls,
        )
    }
}
