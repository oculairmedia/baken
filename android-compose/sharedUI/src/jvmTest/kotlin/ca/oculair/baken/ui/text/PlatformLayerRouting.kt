@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, androidx.compose.ui.InternalComposeUiApi::class)

package ca.oculair.baken.ui.text

import androidx.compose.ui.scene.ComposeSceneLayer
import androidx.compose.ui.test.DesktopComposeUiTest

/**
 * Routes presses the way the desktop app's window does. The app's scene draws every popup, menu and
 * tooltip as a window of its own (a platform-layers scene), so a press on the main window always
 * reaches the main window's layout, even while a focusable menu is open over it. The test scene draws
 * popups as layers of one canvas instead, and a focusable popup there swallows a press outside it.
 * Clearing that on the layers now open makes a press land where it does in the app.
 *
 * The public test API cannot reach a layer's routing, so this opts in here, for this helper only:
 * the scene (experimental test API) and its layers (internal to compose-ui).
 */
internal fun DesktopComposeUiTest.routePressesLikeTheDesktopWindow() {
    val field = scene.javaClass.getDeclaredField("layers").apply { isAccessible = true }
    val layers = field.get(scene) as List<*>
    check(layers.isNotEmpty()) { "no popup layer is open" }
    layers.forEach { (it as ComposeSceneLayer).consumePointerInputOutside = false }
}
