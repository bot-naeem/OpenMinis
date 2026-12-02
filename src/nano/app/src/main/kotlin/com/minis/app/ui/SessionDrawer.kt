package com.minis.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.minis.app.MinisApp
import com.minis.core.SessionMeta

@Composable
fun SessionDrawer(
    app: MinisApp,
    onSelectSession: (String) -> Unit,
    onNewSession: () -> Unit,
) {
    val activeState by app.agentLoop.state.collectAsState()
    var sessions by remember { mutableStateOf<List<SessionMeta>>(emptyList()) }

    LaunchedEffect(activeState.sessionId, activeState.messages.size) {
        sessions = app.store.listSessions()
    }

    ModalDrawerSheet(modifier = Modifier.width(276.dp).fillMaxHeight()) {
        Column(modifier = Modifier.fillMaxHeight().padding(14.dp)) {
            Text("Minis Nano", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Button(onClick = onNewSession, modifier = Modifier.fillMaxWidth()) {
                Text("+ 新建对话")
            }
            Spacer(Modifier.height(12.dp))
            HorizontalDivider()
            Spacer(Modifier.height(8.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(sessions, key = { it.id }) { s ->
                    val selected = s.id == activeState.sessionId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectSession(s.id) }
                            .padding(vertical = 8.dp, horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = s.title,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontSize = 14.sp,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        TextButton(onClick = {
                            app.store.deleteSession(s.id)
                            sessions = app.store.listSessions()
                            if (selected) onNewSession()
                        }) {
                            Text("删", fontSize = 12.sp, color = Color(0xFFF87171))
                        }
                    }
                }
            }
        }
    }
}
