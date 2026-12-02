package com.minis.app.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.minis.app.MinisApp
import com.minis.app.display.VirtualDisplayManager
import com.minis.app.display.VirtualDisplayPreview
import com.minis.app.root.RootShell
import com.minis.core.ProviderPresets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    app: MinisApp,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val saved by app.config.collectAsState()
    val vdSnap by VirtualDisplayManager.snapshot.collectAsState()

    var presetId by remember(saved.presetId) { mutableStateOf(saved.presetId) }
    var baseUrl by remember(saved.baseUrl) { mutableStateOf(saved.baseUrl) }
    var apiKey by remember(saved.apiKey) { mutableStateOf(saved.apiKey) }
    var model by remember(saved.model) { mutableStateOf(saved.model) }
    var fetchedModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var rootStatus by remember { mutableStateOf("点击检测") }

    Scaffold(
        topBar = {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onBack) { Text("← 返回") }
                    Text("设置", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Button(onClick = {
                        app.updateConfig {
                            it.copy(
                                presetId = presetId,
                                baseUrl = baseUrl.trim(),
                                apiKey = apiKey.trim(),
                                model = model.trim(),
                            )
                        }
                        Toast.makeText(context, "配置已保存", Toast.LENGTH_SHORT).show()
                        onBack()
                    }) { Text("保存") }
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("模型接口（OpenAI 兼容单协议）", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (p in ProviderPresets.all) {
                    val selected = p.id == presetId
                    Text(
                        text = p.name,
                        fontSize = 12.sp,
                        color = if (selected) Color(0xFF062011) else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                            .clickable {
                                presetId = p.id
                                if (p.baseUrl.isNotEmpty()) baseUrl = p.baseUrl
                                if (p.defaultModel.isNotEmpty()) model = p.defaultModel
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }

            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                label = { Text("API Base URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text("API Key") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = model,
                onValueChange = { model = it },
                label = { Text("模型 ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedButton(
                onClick = {
                    scope.launch {
                        val tmpCfg = saved.copy(baseUrl = baseUrl.trim(), apiKey = apiKey.trim())
                        val list = runCatching { app.llmClient.listModels(tmpCfg) }.getOrDefault(emptyList())
                        fetchedModels = list
                        Toast.makeText(context, if (list.isEmpty()) "拉取失败或列表为空" else "拉取到 ${list.size} 个模型", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("从 /models 拉取可用模型") }

            if (fetchedModels.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    fetchedModels.take(30).forEach { m ->
                        Text(
                            text = m,
                            fontSize = 11.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .clickable { model = m }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            HorizontalDivider()
            Text("Root 与后台虚拟副屏", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)

            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("自动显示实时副屏预览小窗", fontSize = 14.sp)
                    Text(
                        if (vdSnap.active) "运行中 · Display #${vdSnap.displayId} (${vdSnap.width}×${vdSnap.height})" else "空闲（调用 screen 时懒启动）",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = saved.autoPreviewEnabled,
                    onCheckedChange = { on -> app.updateConfig { it.copy(autoPreviewEnabled = on) } },
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            val ok = RootShell.isRootGranted(forceRefresh = true)
                            withContext(Dispatchers.Main) {
                                rootStatus = if (ok) "Root 已就绪 (UID 0)" else "未授权 Root"
                                Toast.makeText(context, rootStatus, Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("检测 Root ($rootStatus)", fontSize = 11.sp) }

                OutlinedButton(
                    onClick = {
                        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                        context.startActivity(intent)
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("悬浮窗权限", fontSize = 11.sp) }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                    modifier = Modifier.weight(1f),
                ) { Text("无障碍设置", fontSize = 11.sp) }

                OutlinedButton(
                    onClick = {
                        if (vdSnap.active) VirtualDisplayPreview.toggle(context)
                        else VirtualDisplayManager.stop()
                    },
                    modifier = Modifier.weight(1f),
                ) { Text(if (vdSnap.active) "切换预览小窗" else "释放副屏", fontSize = 11.sp) }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}
