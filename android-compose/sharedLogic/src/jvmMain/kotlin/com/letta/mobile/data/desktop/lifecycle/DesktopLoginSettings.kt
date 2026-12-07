package com.letta.mobile.data.desktop.lifecycle

import com.letta.mobile.data.model.DisplayNames
import com.letta.mobile.data.settings.SettingsAction
import com.letta.mobile.data.settings.SettingsRow
import com.letta.mobile.data.settings.SettingsSectionModel
import dev.nucleusframework.autolaunch.AutoLaunch
import dev.nucleusframework.autolaunch.AutoLaunchState

/** Actions exposed by the desktop login preferences section. */
class DesktopLoginActions(
    val setEnabled: (Boolean) -> Unit,
    val setHidden: (Boolean) -> Unit,
    val openSettings: () -> Unit,
)

/** The OS login policy rendered by the desktop Settings model. */
class DesktopLoginStatus private constructor(private val autoLaunch: AutoLaunchState) {
    companion object {
        val unavailable = DesktopLoginStatus(AutoLaunchState.UNSUPPORTED)
        fun current(): DesktopLoginStatus = DesktopLoginStatus(AutoLaunch.state())
    }

    fun settings(startHidden: Boolean, actions: DesktopLoginActions): SettingsSectionModel {
        val enabled = autoLaunch == AutoLaunchState.ENABLED || autoLaunch == AutoLaunchState.ENABLED_BY_POLICY
        val externallyLocked = autoLaunch in setOf(
            AutoLaunchState.DISABLED_BY_USER,
            AutoLaunchState.DISABLED_BY_POLICY,
            AutoLaunchState.ENABLED_BY_POLICY,
        )
        return SettingsSectionModel(
            key = "desktop-auto-launch",
            title = "Start at login",
            rows = buildList {
                add(
                    SettingsRow.Toggle(
                        key = "auto-launch",
                        title = "Launch ${DisplayNames.PRODUCT} when I sign in",
                        checked = enabled,
                        supporting = "Nucleus backend: ${autoLaunch.name.lowercase().replace('_', ' ')}",
                        enabled = autoLaunch != AutoLaunchState.UNSUPPORTED && !externallyLocked,
                        onChange = actions.setEnabled,
                    ),
                )
                add(
                    SettingsRow.Toggle(
                        key = "start-hidden-at-login",
                        title = "Start minimized to tray",
                        checked = startHidden,
                        enabled = enabled,
                        onChange = actions.setHidden,
                    ),
                )
                if (externallyLocked) {
                    add(
                        SettingsRow.Actions(
                            "auto-launch-actions",
                            listOf(SettingsAction("auto-launch-open", "Open system startup settings") { actions.openSettings() }),
                        ),
                    )
                }
            },
        )
    }
}
