package com.minis.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.minis.app.MinisApp
import com.minis.app.display.VirtualDisplayManager
import com.minis.app.display.VirtualDisplayPreview
import com.minis.core.AgentPhase
import com.minis.core.ChatMessage
import com.minis.core.ThinkingEffort

@Composable
fun ChatScreen(
    app: MinisApp,
    onOpenDrawer: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val state by app.agentLoop.state.collectAsState()
    val config by app.config.collectAsState()
    val vdSnap by VirtualDisplayManager.snapshot.collectAsState()
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }

    val isBusy = state.phase is AgentPhase.Streaming || state.phase is AgentPhase.RunningTool

    LaunchedEffect(state.messages.size, state.streamingContent.length) {
        val total = state.messages.size + if (isBusy) 1 else 0
        if (total > 0) listState.animateScrollToItem(total - 1)
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onOpenDrawer) { Text("☰", fontSize = 18.sp) }
                    Column(modifier = Modifier.weight(1f).padding(horizontal = 4.dp)) {
                        Text(
                            text = state.title,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = config.model.ifBlank { "未配置模型" },
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (vdSnap.active) {
                        TextButton(onClick = { VirtualDisplayPreview.toggle(context) }) {
                            Text("副屏#${vdSnap.displayId}", fontSize = 12.sp, color = Color(0xFF4ADE80))
                        }
                    }
                    TextButton(onClick = onOpenSettings) { Text("设置", fontSize = 13.sp) }
                }
            }
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        val thinkOn = config.thinking != ThinkingEffort.OFF
                        Text(
                            text = if (thinkOn) "思考: 最高" else "思考: 关",
                            fontSize = 12.sp,
                            color = if (thinkOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .clickable {
                                    val next = if (thinkOn) ThinkingEffort.OFF else ThinkingEffort.MAX
                                    app.updateConfig { it.copy(thinking = next) }
                                }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                        when (val p = state.phase) {
                            is AgentPhase.RunningTool -> Text("执行工具: ${p.toolName}...", fontSize = 12.sp, color = Color(0xFFFBBF24))
                            is AgentPhase.Streaming -> Text("思考与生成中...", fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                            is AgentPhase.Failed -> Text("错误: ${p.message}", fontSize = 11.sp, color = Color(0xFFF87171), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 8.dp))
                            AgentPhase.Idle -> Unit
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it },
                            placeholder = { Text("输入指令…", fontSize = 14.sp) },
                            modifier = Modifier.weight(1f),
                            maxLines = 4,
                        )
                        Spacer(Modifier.width(8.dp))
                        if (isBusy) {
                            Button(
                                onClick = { app.agentLoop.cancel() },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444)),
                            ) { Text("停止") }
                        } else {
                            Button(
                                onClick = {
                                    val text = input.trim()
                                    if (text.isNotEmpty()) {
                                        input = ""
                                        app.agentLoop.send(text, config)
                                    }
                                },
                                enabled = input.isNotBlank(),
                            ) { Text("发送") }
                        }
                    }
                }
            }
        },
    ) { padding ->
        SelectionContainer {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item { Spacer(Modifier.height(4.dp)) }
                items(state.messages, key = { it.id }) { msg -> MessageBubble(msg) }
                if (isBusy && (state.streamingContent.isNotEmpty() || state.streamingReasoning.isNotEmpty())) {
                    item(key = "streaming") {
                        MessageBubble(
                            ChatMessage(
                                id = "streaming",
                                role = "assistant",
                                content = state.streamingContent,
                                reasoning = state.streamingReasoning,
                            ),
                        )
                    }
                }
                item { Spacer(Modifier.height(8.dp)) }
            }
        }
    }
}

@Composable
private fun MessageBubble(msg: ChatMessage) {
    val isUser = msg.role == "user"
    val isTool = msg.role == "tool"
    var showReasoning by remember(msg.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
    ) {
        val bg = when {
            isUser -> Color(0xFF1E3A5F)
            isTool -> Color(0xFF1A222D)
            else -> MaterialTheme.colorScheme.surface
        }
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(bg)
                .padding(10.dp),
        ) {
            if (isTool) {
                Text("⚙ ${msg.toolName ?: "tool"}", fontSize = 11.sp, color = Color(0xFF60A5FA), fontWeight = FontWeight.SemiBold)
                Text(msg.content.take(400), fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color(0xFFCBD5E1))
                return@Column
            }
            if (msg.reasoning.isNotBlank()) {
                Text(
                    text = if (showReasoning) "▼ 收起思考过程" else "▶ 展开思考过程 (${msg.reasoning.length} 字)",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.clickable { showReasoning = !showReasoning }.padding(bottom = 4.dp),
                )
                if (showReasoning) {
                    Text(msg.reasoning, fontSize = 12.sp, color = Color(0xFF94A3B8), modifier = Modifier.padding(bottom = 6.dp))
                }
            }
            if (msg.content.isNotBlank()) {
                Text(msg.content, fontSize = 14.sp, lineHeight = 20.sp)
            }
            if (msg.toolCalls.isNotEmpty()) {
                Text(
                    text = msg.toolCalls.joinToString(" · ") { "调用 ${it.name}" },
                    fontSize = 11.sp,
                    color = Color(0xFFFBBF24),
                )
            }
        }
    }
}
