package ca.oculair.baken.desktop.phone

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import ca.oculair.baken.data.model.DisplayNames
import ca.oculair.baken.desktop.CrashReportingExceptionHandlerFactory
import ca.oculair.baken.desktop.DESKTOP_APP_NAME
import ca.oculair.baken.desktop.DesktopAppShellBindings
import ca.oculair.baken.desktop.DesktopDeepLinkRequest
import ca.oculair.baken.desktop.DesktopJewelTheme
import ca.oculair.baken.desktop.DesktopQuickQueryCoordinator
import ca.oculair.baken.desktop.DesktopThemeOverride
import ca.oculair.baken.desktop.LettaDesktopApp
import ca.oculair.baken.desktop.LocalDesktopThemeOverride
import ca.oculair.baken.ui.mascot.MascotCursorCapture
import ca.oculair.baken.desktop.avatar.rive.DesktopMascotHost
import ca.oculair.baken.desktop.markdown.DesktopMermaidDiagramRenderer
import ca.oculair.baken.ui.mascot.LocalMascotHost
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import ca.oculair.baken.ui.mascot.LocalMascotTransport
import ca.oculair.baken.ui.mascot.MascotIdentityRegistry
import ca.oculair.baken.ui.mascot.MascotTransport
import ca.oculair.baken.ui.markdown.LocalMermaidDiagramRenderer
import ca.oculair.baken.ui.window.desktop.rememberPresenceTrackedWindow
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
internal fun runDesktopPhoneApplication(args: Array<String>, platform: ca.oculair.baken.data.node.core.DesktopPlatformSignals) {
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
