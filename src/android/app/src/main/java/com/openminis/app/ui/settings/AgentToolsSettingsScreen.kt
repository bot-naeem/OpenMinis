package com.openminis.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.openminis.app.R
import com.openminis.app.display.VirtualDisplayManager
import com.openminis.app.tools.AgentToolSwitch
import com.openminis.app.ui.overlay.VirtualDisplayPreviewOverlay

/**
 * [T-tools-granular-switches] Settings › Agent Runtime › Tools — port of iOS
 * `ToolsSettingsView`.
 *
 * One switch per optional capability. The switches gate the tool SCHEMA, so a
 * disabled tool is not merely refused at call time — the model never sees it
 * and cannot plan around it. The remaining tools (shell, files, memory) are
 * core to the agent and deliberately have no switch.
 *
 * The title stays "Tools" in English to sit alongside Skills and Memory in the
 * Agent Runtime section; locales whose bare "tools" reads as hardware render
 * it as "available tools" instead.
 */
@Composable
fun AgentToolsSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var browserEnabled by remember {
        mutableStateOf(AgentToolSwitch.BROWSER.isEnabled(context))
    }
    var screenEnabled by remember {
        mutableStateOf(AgentToolSwitch.SCREEN.isEnabled(context))
    }
    var virtualDisplayEnabled by remember {
        mutableStateOf(VirtualDisplayManager.isEnabled(context))
    }
    var autoPreviewEnabled by remember {
        mutableStateOf(VirtualDisplayManager.isAutoPreviewEnabled(context))
    }
    val vDisplaySnap by VirtualDisplayManager.snapshot.collectAsState()
    val previewShowing by VirtualDisplayPreviewOverlay.isShowing.collectAsState()
    // [T-skill-learning-loop] Authoring only: the skills themselves stay in the
    // prompt when this is off.
    var skillEnabled by remember {
        mutableStateOf(AgentToolSwitch.SKILL.isEnabled(context))
    }

    SettingsScaffold(title = stringResource(R.string.settings_agent_tools), onBack = onBack) {
        SettingsSection(footer = stringResource(R.string.agent_tools_screen_footer)) {
            SettingsSwitchRow(
                title = stringResource(R.string.agent_tools_screen),
                checked = screenEnabled,
                onCheckedChange = {
                    screenEnabled = it
                    AgentToolSwitch.SCREEN.setEnabled(context, it)
                },
                showDivider = screenEnabled,
            )
            if (screenEnabled) {
                SettingsSwitchRow(
                    title = stringResource(R.string.vdisplay_setting_title),
                    subtitle = stringResource(R.string.vdisplay_setting_sub),
                    checked = virtualDisplayEnabled,
                    onCheckedChange = {
                        virtualDisplayEnabled = it
                        VirtualDisplayManager.setEnabled(context, it)
                    },
                    showDivider = virtualDisplayEnabled,
                )
                if (virtualDisplayEnabled) {
                    SettingsSwitchRow(
                        title = stringResource(R.string.vdisplay_auto_preview_title),
                        subtitle = stringResource(R.string.vdisplay_auto_preview_sub),
                        checked = autoPreviewEnabled,
                        onCheckedChange = {
                            autoPreviewEnabled = it
                            VirtualDisplayManager.setAutoPreviewEnabled(context, it)
                        },
                        showDivider = vDisplaySnap.active,
                    )
                    if (vDisplaySnap.active) {
                        SettingsRow(
                            title = if (previewShowing) {
                                stringResource(R.string.vdisplay_hide_preview)
                            } else {
                                stringResource(R.string.vdisplay_show_preview)
                            },
                            subtitle = stringResource(
                                R.string.vdisplay_active_status,
                                vDisplaySnap.displayId,
                                vDisplaySnap.width,
                                vDisplaySnap.height,
                            ),
                            onClick = { VirtualDisplayPreviewOverlay.toggle(context) },
                            showChevron = false,
                            showDivider = false,
                        )
                    }
                }
            }
        }
        SettingsSection(footer = stringResource(R.string.agent_tools_browser_footer)) {
            SettingsSwitchRow(
                title = stringResource(R.string.agent_tools_browser),
                checked = browserEnabled,
                onCheckedChange = {
                    browserEnabled = it
                    AgentToolSwitch.BROWSER.setEnabled(context, it)
                },
                showDivider = false,
            )
        }
        SettingsSection(footer = stringResource(R.string.agent_tools_skill_footer)) {
            SettingsSwitchRow(
                title = stringResource(R.string.agent_tools_skill),
                checked = skillEnabled,
                onCheckedChange = {
                    skillEnabled = it
                    AgentToolSwitch.SKILL.setEnabled(context, it)
                },
                showDivider = false,
            )
        }
        // [T-android-subagent-settings-parity] The agents switch is NOT here.
        //
        // It lives on Settings > Agents > Sub Agents, which is also where the
        // roster is configured — one place to look, and no second copy of the
        // switch to drift out of sync with it. Mirrors iOS, whose
        // ToolsSettingsView likewise only migrates the legacy key and shows no
        // agents row.
    }
}
