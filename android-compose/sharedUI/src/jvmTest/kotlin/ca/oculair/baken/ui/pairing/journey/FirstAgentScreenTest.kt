@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.pairing.journey

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.isRoot
import ca.oculair.baken.data.pairing.PairingState
import ca.oculair.baken.data.pairing.journey.FirstOpenEvent
import ca.oculair.baken.data.pairing.journey.FirstOpenStep
import ca.oculair.baken.ui.pairing.PairingScan
import ca.oculair.baken.ui.pairing.PairingScanActions
import ca.oculair.baken.ui.pairing.ScanCamera
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.pairing.journey.FirstAgentJourney
import ca.oculair.baken.data.pairing.journey.FirstAgentPorts
import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.data.pairing.journey.SetUpModels
import ca.oculair.baken.data.repository.modelcontrol.ConnectableProvider
import ca.oculair.baken.data.repository.modelcontrol.ProviderAuthMethod
import ca.oculair.baken.data.repository.modelcontrol.ProviderConnectRequest
import ca.oculair.baken.data.repository.modelcontrol.ProviderField
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow

class FirstAgentScreenTest {
    private class Runtime(private val hasDownload: Boolean = true) : FirstAgentPorts, SetUpModels {
        private val local = SetUpModel("device", "Gemma", 1_500_000_000, SetUpModel.State.NotDownloaded)
        private val remote = SetUpModel("cloud/fast", "Cloud Fast", 0, SetUpModel.State.Ready)
        override val models = MutableStateFlow<List<SetUpModel>>(emptyList())
        override suspend fun refresh() {
            if (hasDownload && models.value.isEmpty()) models.value = listOf(local)
        }
        var connected = false
        var created = 0
        var opened = false
        override fun download(model: SetUpModel) {
            check(model == local)
            models.value = listOf(local.copy(state = SetUpModel.State.Ready))
        }
        override fun cancel(model: SetUpModel) = Unit
        override suspend fun providers(): List<ConnectableProvider> {
            val key = ProviderField("apiKey", "API key", secret = true, required = true)
            val method = ProviderAuthMethod("key", "Key", fields = listOf(key))
            return listOf(ConnectableProvider("cloud", "Cloud", "", "cloud", "cloud", false, true, listOf(method), emptyList()))
        }
        override suspend fun connect(request: ProviderConnectRequest) {
            check(request.fields["apiKey"] == "fixture" && request.providerId == "cloud")
            connected = true
        }
        override suspend fun models(provider: String): List<SetUpModel> {
            check(connected && provider == "cloud")
            return listOf(remote)
        }
        override suspend fun create(name: String, model: SetUpModel, onDevice: Boolean): AgentId {
            check(name == "Vega" && model.state == SetUpModel.State.Ready)
            check(if (onDevice) model == models.value.single() else connected && model == remote)
            created++
            return AgentId("agent-one")
        }
        override suspend fun openChat(id: AgentId) {
            check(id.value == "agent-one" && created == 1)
            opened = true
        }
    }

    @Test fun providerPath() = listOf(360, 1200).forEach { runPath(it, false) }
    @Test fun devicePath() = listOf(360, 1200).forEach { runPath(it, true) }

    @Test
    fun emptyCatalogDoesNotSuggestANetworkFailure() {
        for (message in listOf(FirstOpenStrings.MODEL_NONE, FirstOpenStrings.NO_MODELS)) {
            assertTrue(!message.contains("connection", ignoreCase = true))
        }
    }

    @Test
    fun providerListingDoesNotWaitForTheLocalCatalog() = runDesktopComposeUiTest {
        val runtime = Runtime()
        val slow = object : SetUpModels by runtime {
            override suspend fun refresh(): Unit = kotlinx.coroutines.awaitCancellation()
        }
        val journey = FirstAgentJourney(runtime) {}
        setContent { SharedMaterialTheme(darkTheme = false) { FirstAgentScreen(journey, runtime, slow) {} } }
        click("setup_provider")
        onNodeWithTag("setup_cloud").assertExists()
    }

    private fun runPath(width: Int, device: Boolean) = runDesktopComposeUiTest(width = width, height = 780) {
        val runtime = Runtime(hasDownload = device)
        var done = false
        val journey = FirstAgentJourney(runtime) { done = true }
        val step = mutableStateOf<FirstOpenStep>(FirstOpenStep.Welcome)
        val scan = PairingScan(PairingState.Idle, ScanCamera.Unavailable, PairingScanActions({}, {}, {}, {}, {}, {}))
        val actions = FirstOpenActions(
            send = { if (it == FirstOpenEvent.SetUpHere) step.value = FirstOpenStep.SetUpHere },
            onCodesDiffer = {}, onSetUpHere = { step.value = FirstOpenStep.BuildAgent }, onConnect = {},
        )
        setContent {
            SharedMaterialTheme(darkTheme = false) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    if (step.value == FirstOpenStep.BuildAgent) {
                        FirstAgentScreen(journey, runtime, runtime) {}
                    } else {
                        FirstOpenStepScreen(step.value, FirstOpenInputs(scan, 0L, "My device"), actions)
                    }
                }
            }
        }
        picture("welcome-$width")
        click(FirstOpenTags.SET_UP_HERE)
        picture("setup-$width")
        click(FirstOpenTags.CONTINUE)
        picture("source-$device-$width")
        if (device) {
            click("setup_local")
            picture("download-$width")
            click("first_open_model_device-download")
            picture("ready-$width")
            click("first_open_model_device-use")
        } else {
            onNodeWithTag("setup_local").assertDoesNotExist()
            onNodeWithText(FirstOpenStrings.MODEL_NONE).assertDoesNotExist()
            onNodeWithText(FirstOpenStrings.NO_MODELS).assertDoesNotExist()
            click("setup_provider")
            picture("providers-$width")
            click("setup_cloud")
            picture("login-$width")
            onNodeWithTag("provider_field_apiKey").performTextReplacement("fixture")
            click("provider_connect_submit")
            picture("catalog-$width")
            click("setup_model_cloud/fast")
        }
        picture("name-$device-$width")
        onNodeWithTag("setup_name").performTextReplacement("Vega")
        click("setup_create")
        waitForIdle()
        picture("opening-$width")
        assertTrue(done && runtime.opened)
        assertEquals(1, runtime.created)
    }

    private fun ComposeUiTest.click(tag: String) { onNodeWithTag(tag).performClick() }

    private fun ComposeUiTest.picture(label: String) {
        waitForIdle()
        val file = File("build/reports/onboarding").apply { mkdirs() }.resolve("$label.png")
        val layer = if (label.startsWith("login-")) 1 else 0
        ImageIO.write(onAllNodes(isRoot())[layer].captureToImage().toAwtImage(), "png", file)
    }
}
