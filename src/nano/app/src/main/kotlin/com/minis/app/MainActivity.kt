package com.minis.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import com.minis.app.ui.ChatScreen
import com.minis.app.ui.SessionDrawer
import com.minis.app.ui.SettingsScreen
import kotlinx.coroutines.launch

private val NanoDarkColors = darkColorScheme(
    primary = Color(0xFF4ADE80),
    onPrimary = Color(0xFF062011),
    background = Color(0xFF0E1117),
    surface = Color(0xFF161B22),
    surfaceVariant = Color(0xFF1F2631),
    onBackground = Color(0xFFE6EDF3),
    onSurface = Color(0xFFE6EDF3),
    onSurfaceVariant = Color(0xFF9BA4B5),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as MinisApp
        setContent {
            MaterialTheme(colorScheme = NanoDarkColors) {
                NanoRoot(app)
            }
        }
    }
}

@Composable
private fun NanoRoot(app: MinisApp) {
    var showSettings by remember { mutableStateOf(false) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()

    if (showSettings) {
        SettingsScreen(
            app = app,
            onBack = { showSettings = false },
        )
    } else {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                SessionDrawer(
                    app = app,
                    onSelectSession = { id ->
                        app.agentLoop.openSession(id)
                        scope.launch { drawerState.close() }
                    },
                    onNewSession = {
                        app.agentLoop.newSession()
                        scope.launch { drawerState.close() }
                    },
                )
            },
        ) {
            ChatScreen(
                app = app,
                onOpenDrawer = { scope.launch { drawerState.open() } },
                onOpenSettings = { showSettings = true },
            )
        }
    }
}
