package com.letta.mobile.desktop.phone

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import com.letta.mobile.data.desktop.lifecycle.DesktopNodeLaunch
import com.letta.mobile.data.model.DisplayNames
import com.letta.mobile.desktop.CrashReportingExceptionHandlerFactory
import com.letta.mobile.desktop.DESKTOP_APP_NAME
import com.letta.mobile.desktop.DesktopAppShellBindings
import com.letta.mobile.desktop.DesktopDeepLinkRequest
import com.letta.mobile.desktop.DesktopJewelTheme
import com.letta.mobile.desktop.DesktopQuickQueryCoordinator
import com.letta.mobile.desktop.DesktopThemeOverride
import com.letta.mobile.desktop.LettaDesktopApp
import com.letta.mobile.desktop.LocalDesktopThemeOverride
import com.letta.mobile.desktop.activateDesktopWindow
import com.letta.mobile.ui.mascot.MascotCursorCapture
import com.letta.mobile.desktop.avatar.rive.DesktopMascotHost
import com.letta.mobile.desktop.markdown.DesktopMermaidDiagramRenderer
import com.letta.mobile.ui.mascot.LocalMascotHost
import com.letta.mobile.ui.mascot.LocalMascotRegistry
import com.letta.mobile.ui.mascot.LocalMascotTransport
import com.letta.mobile.ui.mascot.MascotIdentityRegistry
import com.letta.mobile.ui.mascot.MascotTransport
import com.letta.mobile.ui.markdown.LocalMermaidDiagramRenderer
import com.letta.mobile.ui.window.desktop.rememberPresenceTrackedWindow
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.darkmodedetector.isSystemInDarkMode
import dev.nucleusframework.window.tao.LocalWindowExceptionHandlerFactory
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * `:desktop:runPhone` (LETTA_DESKTOP_PHONE=1): the real desktop app - its agents, conversations and
 * boards over the configured transport - in a phone-sized window, with the shared chat page in the
 * Touch idiom and the desktop shell folded into a phone's (see LettaDesktopApp's [LocalDesktopPhone]
 * branches). No tray, quick-query window or jump list: it is a preview. It still holds the launch's backend claim,
 * so a later launch on that backend brings this window forward. Its window is the one [platform]'s foreground follows.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal fun runDesktopPhoneApplication(args: Array<String>, platform: com.letta.mobile.data.node.core.DesktopPlatformSignals) {
    println("PHONE: launching $DESKTOP_APP_NAME as a phone ($PHONE_ENV_VARIABLE). Press F1 in the window for the shortcuts.")
    val deepLinks = MutableStateFlow<DesktopDeepLinkRequest?>(null)
    val quickQuery = DesktopQuickQueryCoordinator()
    nucleusApplication(args = args, enableSingleInstance = false) {
        val nucleusScope = this
        val systemDark = isSystemInDarkMode()
        val state = remember { DesktopPhoneState(initialDark = systemDark, initialZoom = phoneZoomFor(PhoneDevice.Pixel9Pro)) }
        val chrome = remember(state) { DesktopPhoneChrome(state) }
        val mascots = remember { MascotIdentityRegistry() }
        val mascotTransport = remember { MascotTransport() }
        CompositionLocalProvider(LocalWindowExceptionHandlerFactory provides CrashReportingExceptionHandlerFactory) {
            val titlePrefix = "${DisplayNames.PRODUCT} Phone"
            DesktopPhoneWindow(state, titlePrefix = titlePrefix, onCloseRequest = nucleusScope::exitApplication) { nativeWindow ->
                val window = rememberPresenceTrackedWindow(nativeWindow, visible = true, platform)
                LaunchedEffect(nativeWindow) { DesktopNodeLaunch.collectRestores { activateDesktopWindow(nativeWindow) } }
                CompositionLocalProvider(
                    LocalMermaidDiagramRenderer provides DesktopMermaidDiagramRenderer,
                    LocalMascotHost provides DesktopMascotHost,
                    LocalMascotRegistry provides mascots,
                    LocalMascotTransport provides mascotTransport,
                    LocalDesktopPhone provides chrome,
                    LocalDesktopThemeOverride provides DesktopThemeOverride(dark = state.dark, phoneMetrics = true),
                ) {
                    // Jewel styles the desktop panes the phone's drawer reuses (rail, sidebar).
                    DesktopJewelTheme {
                        MascotCursorCapture(mascots) {
                            LettaDesktopApp(
                                shell = DesktopAppShellBindings(
                                    nucleusApplicationScope = nucleusScope,
                                    window = window,
                                    deepLinks = deepLinks,
                                    quickQuery = quickQuery,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}
