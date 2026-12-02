package com.minis.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.StringReader

class CoreTests {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `SafeJson tolerates malformed coordinates and never throws`() {
        val obj = SafeJson.parseObjectOrEmpty("""{"to_x":"[500]","to_y":300.6,"point":["420","880"],"flag":"true","bad":null}""")
        assertEquals(500, SafeJson.int(obj, "to_x"))
        assertEquals(301, SafeJson.int(obj, "to_y"))
        assertEquals(420 to 880, SafeJson.point(obj, "point"))
        assertEquals(true, SafeJson.bool(obj, "flag"))
        assertNull(SafeJson.int(obj, "bad"))
        assertTrue(SafeJson.parseObjectOrEmpty("{broken json").isEmpty())
    }

    @Test
    fun `ShellGuard blocks destructive commands and allows normal ones`() {
        assertTrue(ShellGuard.check("ls -la /sdcard") is ShellGuard.Decision.Allow)
        assertTrue(ShellGuard.check("cat /sdcard/Minis/memory.md") is ShellGuard.Decision.Allow)
        assertTrue(ShellGuard.check("rm -rf /") is ShellGuard.Decision.Block)
        assertTrue(ShellGuard.check("dd if=/dev/zero of=/dev/block/sda") is ShellGuard.Decision.Block)
        assertTrue(ShellGuard.check("mount -o remount,rw /system") is ShellGuard.Decision.Block)
        assertTrue(ShellGuard.check("reboot") is ShellGuard.Decision.Block)
        assertTrue(ShellGuard.check("") is ShellGuard.Decision.Block)
    }

    @Test
    fun `VirtualDisplayProtocol builds flags, commands, and coordinates cleanly`() {
        assertTrue((VirtualDisplayProtocol.TRUSTED_DISPLAY_FLAGS and VirtualDisplayProtocol.FLAG_DESTROY_CONTENT_ON_REMOVAL) != 0)
        assertEquals(0, VirtualDisplayProtocol.TRUSTED_DISPLAY_FLAGS and (1 shl 9)) // No system decorations
        assertEquals(
            "am start --user 0 --display 7 -f 0x18000000 -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n com.deepseek.chat/.MainActivity",
            VirtualDisplayProtocol.buildLaunchCommand(7, "com.deepseek.chat", "com.deepseek.chat/.MainActivity"),
        )
        assertEquals("input -d 7 tap 100 200", VirtualDisplayProtocol.buildInputCommand(7, "tap", "100", "200"))
        assertEquals(360 to 800, VirtualDisplayProtocol.mapPreviewTapToDisplay(100f, 200f, 200f, 400f, 720, 1600))
    }

    @Test
    fun `SessionStore persists config, schedules, and JSONL messages atomically`() {
        val store = SessionStore(tmp.newFolder("store"))
        val cfg = NanoConfig(apiKey = "nvapi-test", model = "deepseek-ai/deepseek-v3.2", thinking = ThinkingEffort.MAX)
        store.saveConfig(cfg)
        assertEquals(cfg, store.loadConfig())

        store.appendMessage("s1", ChatMessage(id = "m1", role = "user", content = "你好"))
        store.appendMessage("s1", ChatMessage(id = "m2", role = "assistant", content = "在的"))
        assertEquals(2, store.loadMessages("s1").size)
        assertEquals("你好", store.listSessions().single().title)
        assertTrue(store.deleteSession("s1"))
        assertTrue(store.listSessions().isEmpty())
    }

    @Test
    fun `OpenAiClient parses chunked SSE content, reasoning, and tool calls`() = runTest {
        val sse = """
            data: {"choices":[{"delta":{"reasoning_content":"先想一下"}}]}
            data: {"choices":[{"delta":{"content":"好的"}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"tc_1","function":{"name":"shell","arguments":"{\"command\":"}}]}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"echo hi\"}"}}]}}]}
            data: [DONE]
        """.trimIndent()
        val client = OpenAiClient()
        var lastContent = ""
        val turn = client.parseSseStream(BufferedReader(StringReader(sse))) { c, _ -> lastContent = c }
        assertEquals("好的", turn.content)
        assertEquals("好的", lastContent)
        assertEquals("先想一下", turn.reasoning)
        assertEquals(1, turn.toolCalls.size)
        assertEquals("shell", turn.toolCalls[0].name)
        assertEquals("""{"command":"echo hi"}""", turn.toolCalls[0].argumentsJson)
    }

    @Test
    fun `AgentLoop runs multi-step tool loop and returns to Idle`() = runTest {
        val store = SessionStore(tmp.newFolder("loop"))
        var step = 0
        val fakeLlm = object : LlmClient {
            override suspend fun streamChat(
                config: NanoConfig,
                messages: List<ChatMessage>,
                tools: JsonArray,
                onDelta: (String, String) -> Unit,
            ): LlmTurnResult {
                step++
                return if (step == 1) {
                    LlmTurnResult(
                        content = "",
                        reasoning = "需要查一下目录",
                        toolCalls = listOf(ToolCallRecord("call_1", "shell", """{"command":"echo ok"}""")),
                    )
                } else {
                    onDelta("执行成功：ok", "")
                    LlmTurnResult(content = "执行成功：ok", reasoning = "", toolCalls = emptyList())
                }
            }

            override suspend fun listModels(config: NanoConfig): List<String> = emptyList()
        }
        val fakeTools = ToolExecutor { name, args, _ ->
            assertEquals("shell", name)
            assertEquals("echo ok", SafeJson.string(args, "command"))
            ToolResult("ok", success = true)
        }

        val loop = AgentLoop(store, fakeLlm, fakeTools, backgroundScope)
        val job = loop.send("帮我测一下", NanoConfig(apiKey = "k", model = "m"))!!
        job.join()

        val finalState = loop.state.value
        assertEquals(AgentPhase.Idle, finalState.phase)
        assertEquals(4, finalState.messages.size) // user -> assistant(tool) -> tool -> assistant(final)
        assertEquals("执行成功：ok", finalState.messages.last().content)
    }

    @Test
    fun `AgentLoop cancel resets phase cleanly to Idle`() = runTest {
        val store = SessionStore(tmp.newFolder("cancel"))
        val slowLlm = object : LlmClient {
            override suspend fun streamChat(
                config: NanoConfig,
                messages: List<ChatMessage>,
                tools: JsonArray,
                onDelta: (String, String) -> Unit,
            ): LlmTurnResult {
                delay(10_000)
                return LlmTurnResult("late", "", emptyList())
            }

            override suspend fun listModels(config: NanoConfig): List<String> = emptyList()
        }
        val loop = AgentLoop(store, slowLlm, ToolExecutor { _, _, _ -> ToolResult("") }, backgroundScope)
        loop.send("slow", NanoConfig(apiKey = "k", model = "m"))
        loop.cancel()
        assertEquals(AgentPhase.Idle, loop.state.value.phase)
    }
}
