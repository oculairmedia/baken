@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.runtime.CompositionLocalProvider
import ca.oculair.baken.ui.chat.voice.LocalTestVoiceNetwork
import ca.oculair.baken.data.voice.local.LocalSpeechAvailability
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.storage.InMemorySecureSettingsStore
import ca.oculair.baken.data.voice.VoiceErrorCode
import ca.oculair.baken.data.voice.catalog.SpeechCatalog
import ca.oculair.baken.data.voice.catalog.SpeechCatalogException
import ca.oculair.baken.data.voice.session.VoiceSetupDraft
import ca.oculair.baken.data.voice.session.VoiceSetupStore
import ca.oculair.baken.ui.chat.voice.VoiceSetupAccess
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.LettaInput
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The Voice section's model and voice pickers at every checked width (360, 700, 760 and 1200 dp), in
 * dark and light, listed, with the voice list open, and after a failed listing. Fake server and names
 * only; images land in build/voice-picker-snapshots for review.
 */
class VoiceNamePickersSnapshotTest {
    @Test
    fun phoneSelectionAndNetworkDisclosure() {
        for (dark in listOf(true, false)) {
            phonePage(server = false, online = false, platform = false, dark = dark)
            for (width in listOf(360, 1200)) phonePage(true, true, false, dark, width)
        }
        phonePage(server = true, online = false, platform = true)
    }

    private fun phonePage(server: Boolean, online: Boolean, platform: Boolean, dark: Boolean = false, width: Int = 360) =
        runDesktopComposeUiTest(width = width, height = 2200) {
        val store = VoiceSetupStore(InMemorySecureSettingsStore(), null)
        if (server) store.save(VoiceSetupDraft("https://speech.example.invalid", consent = true))
        val ear = if (platform) LocalSpeechAvailability.PLATFORM_SERVICE else LocalSpeechAvailability.ON_DEVICE
        val access = VoiceSetupAccess(store, localListening = ear) { null }
        setContent {
            CompositionLocalProvider(LocalTestVoiceNetwork provides online) {
                ProvideLettaHost(LettaHost(input = LettaInput.Touch)) {
                    SharedMaterialTheme(darkTheme = dark) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                            Box(Modifier.padding(LettaDimens.Space.lg).verticalScroll(rememberScrollState())) {
                                VoiceSettingsSection(access)
                            }
                        }
                    }
                }
            }
        }
        waitForIdle()
        val name = "settings-$width-$server-${if (dark) "dark" else "light"}.png"
        val file = File("build/voice-card-render").apply { mkdirs() }.resolve(name)
        ImageIO.write(onAllNodes(isRoot())[0].captureToImage().toAwtImage(), "png", file)
        val choice = onNodeWithText("This device")
        if (server) choice.assertIsOff() else choice.assertIsOn()
        val note = onNodeWithText("Your phone may use the internet for this.", substring = true)
        if (online || platform) note.assertExists() else note.assertDoesNotExist()
    }

    private val listed = SpeechCatalog(
        listOf("whisper-1", "gpt-4o-transcribe", "tts-1", "tts-model-b"),
        listOf("voice-a", "voice-b", "voice-c", "voice-d"),
    )

    private enum class Scene { LISTED, OPEN, FAILED }

    private fun snapshot(scene: Scene, width: Dp, dark: Boolean) = runDesktopComposeUiTest(width = width.value.toInt(), height = HEIGHT) {
        val store = VoiceSetupStore(InMemorySecureSettingsStore(), InMemorySecureSettingsStore())
        store.save(VoiceSetupDraft("https://speech.example.invalid", consent = true, voice = "voice-b"))
        val access = VoiceSetupAccess(store, catalog = {
            if (scene == Scene.FAILED) throw SpeechCatalogException(VoiceErrorCode.UNREACHABLE) else listed
        }) { null }
        val host = if (width < TOUCH_BELOW) LettaHost(input = LettaInput.Touch) else LettaHost.Pointer
        setContent {
            ProvideLettaHost(host) {
                SharedMaterialTheme(darkTheme = dark) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        Box(Modifier.width(width).padding(LettaDimens.Space.lg).verticalScroll(rememberScrollState())) {
                            VoiceSettingsSection(access)
                        }
                    }
                }
            }
        }
        waitForIdle()
        if (scene == Scene.OPEN) {
            onNodeWithTag(SettingsSectionTags.ROW_PREFIX + VoiceSettingsKeys.VOICE).performClick()
            waitForIdle()
        }
        // An open list is a popup with a root of its own: draw each root over the window in order.
        val nodes = onAllNodes(isRoot()).fetchSemanticsNodes()
        val window = onAllNodes(isRoot())[0].captureToImage().toAwtImage()
        val image = BufferedImage(window.width, window.height, BufferedImage.TYPE_INT_ARGB)
        val canvas = image.createGraphics()
        canvas.drawImage(window, 0, 0, null)
        nodes.indices.drop(1).forEach { index ->
            val bounds = nodes[index].boundsInWindow
            canvas.drawImage(onAllNodes(isRoot())[index].captureToImage().toAwtImage(), bounds.left.toInt(), bounds.top.toInt(), null)
        }
        canvas.dispose()
        val name = "${scene.name.lowercase()}-${width.value.toInt()}dp-${if (dark) "dark" else "light"}.png"
        val out = File("build/voice-picker-snapshots").apply { mkdirs() }.resolve(name)
        ImageIO.write(image, "png", out)
        assertTrue(out.length() > 0)
    }

    private fun everyWidthAndTheme(scene: Scene) = WIDTHS.forEach { width -> listOf(true, false).forEach { snapshot(scene, width, it) } }

    @Test
    fun listedAtEveryWidth() = everyWidthAndTheme(Scene.LISTED)

    @Test
    fun voiceListOpenAtEveryWidth() = everyWidthAndTheme(Scene.OPEN)

    @Test
    fun failedListingAtEveryWidth() = everyWidthAndTheme(Scene.FAILED)

    private companion object {
        val WIDTHS = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
        val TOUCH_BELOW = 760.dp
        const val HEIGHT = 1100
    }
}
