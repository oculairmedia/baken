@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.pairing.journey

import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.isRoot
import ca.oculair.baken.data.pairing.PairingState
import ca.oculair.baken.data.pairing.journey.DeviceCapacity
import ca.oculair.baken.data.pairing.journey.FirstOpenEvent
import ca.oculair.baken.data.pairing.journey.FirstOpenStep
import ca.oculair.baken.ui.pairing.PairingScan
import ca.oculair.baken.ui.pairing.PairingScanActions
import ca.oculair.baken.ui.pairing.ScanCamera
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield

class FirstAgentScreenTest {
    private class Runtime(val hasDownload: Boolean = true, val failOpen: Boolean = false) : FirstAgentPorts, SetUpModels {
        private val local = SetUpModel("device", "Gemma 4 E2B", 2_500_000_000, SetUpModel.State.NotDownloaded)
        private val remote = SetUpModel("cloud/fast", "Cloud Fast", 0, SetUpModel.State.Ready)
        override val models = MutableStateFlow<List<SetUpModel>>(emptyList())
        override suspend fun refresh() {
            suspendRequest()
            if (hasDownload && models.value.isEmpty()) models.value = listOf(local)
        }
        var connected = false
        var created = 0
        var opened = false
        var home = false
        override fun download(model: SetUpModel) {
            check(model == local)
            models.value = listOf(local.copy(state = SetUpModel.State.Ready))
        }
        override fun cancel(model: SetUpModel) = Unit
        override suspend fun providers(): List<ConnectableProvider> {
            suspendRequest()
            val key = ProviderField("apiKey", "API key", secret = true, required = true)
            val method = ProviderAuthMethod("key", "Key", fields = listOf(key))
            val cloud = ConnectableProvider("cloud", "Cloud", "", "cloud", "cloud", false, true, listOf(method), emptyList())
            val others = List(50) { cloud.copy(id = "other$it", displayName = "A provider $it") }
            return others + listOf(cloud, cloud.copy(id = "terminal", isOauth = true), cloud.copy(id = "openai", displayName = "OpenAI"))
        }
        override suspend fun connect(request: ProviderConnectRequest) {
            suspendRequest()
            check(request.fields["apiKey"] == "fixture" && request.providerId == "cloud")
            connected = true
        }
        override suspend fun models(provider: String): List<SetUpModel> {
            suspendRequest()
            check(connected && provider == "cloud")
            return List(299) { remote.copy(id = "cloud/$it", name = "Model $it") } + remote
        }
        override suspend fun create(name: String, model: SetUpModel, onDevice: Boolean, committing: () -> Unit): AgentId {
            suspendRequest()
            check(name == "Vega" && model.state == SetUpModel.State.Ready)
            check(if (onDevice) model == models.value.single() else connected && model == remote)
            committing()
            created++
            return AgentId("agent-one")
        }
        override suspend fun openChat(id: AgentId) {
            suspendRequest()
            check(id.value == "agent-one" && created == 1)
            check(!failOpen)
            opened = true
        }
        override suspend fun goHome(id: AgentId) {
            suspendRequest()
            check(id.value == "agent-one" && created == 1)
            home = true
        }
        private suspend fun suspendRequest() {
            yield()
            delay(20)
        }
    }

    @Test
    fun systemAndVisibleBackUseTheSameSetupAction() {
        for (system in listOf(true, false)) runDesktopComposeUiTest(width = 360, height = 780) {
            val runtime = Runtime(hasDownload = false)
            val journey = FirstAgentJourney(runtime) {}
            val active = mutableStateOf(true)
            var handler: (() -> Unit)? = null
            setContent {
                SharedMaterialTheme(darkTheme = false) {
                    if (active.value) {
                        FirstAgentScreen(journey, runtime, null, registerBack = { handler = it }) { active.value = false }
                    } else {
                        PrimaryAction(Action(FirstOpenStrings.CONTINUE, FirstOpenTags.CONTINUE) { active.value = true })
                    }
                }
            }
            waitForIdle()
            // Deliberately retain the callback registered on SOURCE throughout every page change.
            val initial = checkNotNull(handler)
            fun back() {
                if (system) runOnIdle { initial() } else click(FirstOpenTags.BACK)
                waitForIdle()
            }
            click("setup_provider")
            awaitTag("setup_openai")
            back()
            awaitTag("setup_provider")
            chooseProviderModel(360)
            awaitTag("setup_name")
            back()
            awaitTag("setup_search")
            back()
            awaitTag("setup_openai")
            back()
            awaitTag("setup_provider")
            back()
            click(FirstOpenTags.CONTINUE)
            awaitTag("setup_provider")
        }
    }

    @Test
    fun deviceStates() = listOf(360, 1200).forEach { width ->
        runDesktopComposeUiTest(width = width, height = 780) {
            val runtime = Runtime()
            val journey = FirstAgentJourney(runtime) {}
            val gemma = SetUpModel("s", "Gemma 4 E2B", 2_500_000_000, SetUpModel.State.NotDownloaded)
            val phone = DeviceCapacity(16L, 6_000_000_000, mapOf("s" to 8L, "l" to 12L))
            val limits = mutableStateOf(phone)
            // Like the phone: freed space is not announced, only read again.
            var freed = 0L
            val catalog = object : SetUpModels by runtime {
                override val capacity get() = limits.value.run { copy(free = free + freed) }
                override fun metered() = true
                override suspend fun awaitWifi(): Unit = kotlinx.coroutines.awaitCancellation()
                override fun download(model: SetUpModel) {
                    runtime.models.value = listOf(gemma.copy(state = SetUpModel.State.Downloading(0.35f)))
                }
            }
            runtime.models.value = listOf(gemma, gemma.copy(id = "l", name = "Gemma 4 E4B", sizeBytes = 3_486_040_064))
            journey.local()
            setContent {
                SharedMaterialTheme(darkTheme = false) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        FirstAgentScreen(journey, runtime, catalog) {}
                    }
                }
            }
            picture("offer-$width")
            limits.value = phone.copy(memory = 1L)
            picture("memory-$width")
            limits.value = phone.copy(free = 0L)
            onNodeWithText("Gemma 4 E2B needs 5.6 GB in total. Free up 5.6 GB, or connect a provider.").assertExists()
            awaitTag("device_provider")
            picture("space-$width")
            freed = 6_000_000_000
            click("device_recheck")
            awaitTag("first_open_model_s-download")
            freed = 0L
            limits.value = phone
            click("device_choose")
            picture("choices-$width")
            click("s")
            picture("data-$width")
            click("device_wait")
            onNodeWithText("Waiting for Wi-Fi…").assertExists()
            awaitTag("device_cancel")
            picture("waiting-$width")
            leavesTheWifiWaitWhereItBegan()
            click("first_open_model_s-download")
            click("device_mobile")
            picture("progress-0.35-$width")
            transferStates(width) { runtime.models.value = listOf(gemma.copy(state = it)) }
            click("device_retry")
            awaitTag("device_wait")
            picture("lost-$width")
        }
    }

    /** Cancel and Back return to the page the model was chosen on: the list, then the recommendation. */
    private fun ComposeUiTest.leavesTheWifiWaitWhereItBegan() {
        click("device_cancel")
        awaitTag("s")
        onNodeWithText("Waiting for Wi-Fi…").assertDoesNotExist()
        click("s")
        click(FirstOpenTags.BACK)
        awaitTag("s")
        click(FirstOpenTags.BACK)
        for (leave in listOf("device_cancel", FirstOpenTags.BACK)) {
            click("first_open_model_s-download")
            click("device_wait")
            awaitTag("device_cancel")
            click(leave)
            awaitTag("device_choose")
        }
    }

    private fun ComposeUiTest.transferStates(width: Int, show: (SetUpModel.State) -> Unit) {
        fun picture(label: String, state: SetUpModel.State) {
            show(state)
            picture("$label-$width")
        }
        picture("progress-1.0", SetUpModel.State.Downloading(1f))
        picture("failed", SetUpModel.State.Failed("checksum"))
        picture("offline", SetUpModel.State.Failed("no network"))
        picture("oom", SetUpModel.State.Failed("out of memory"))
        onNodeWithText("The download ran out of memory. Close other apps and try again.").assertExists()
        picture("lost", SetUpModel.State.Failed("wifi_lost"))
        awaitTag("device_retry")
    }

    /** The page with the button is gone while the providers still load; one Back then returns to the start. */
    @Test
    fun aPhoneWithoutRoomStillReachesTheProviders() = runDesktopComposeUiTest(width = 360, height = 780) {
        val runtime = Runtime()
        val journey = FirstAgentJourney(runtime) {}
        val gemma = SetUpModel("s", "Gemma 4 E2B", 2_500_000_000, SetUpModel.State.NotDownloaded)
        val limits = mutableStateOf(DeviceCapacity(16L, 6_000_000_000, mapOf("s" to 8L, "l" to 12L)))
        val catalog = object : SetUpModels by runtime {
            override val capacity get() = limits.value
        }
        runtime.models.value = listOf(gemma, gemma.copy(id = "l", name = "Gemma 4 E4B"))
        journey.local()
        setContent { SharedMaterialTheme(darkTheme = false) { FirstAgentScreen(journey, runtime, catalog) {} } }
        click("device_choose")
        awaitTag("s")
        limits.value = limits.value.copy(free = 0L)
        awaitTag("device_provider")
        click("device_provider")
        waitUntil(timeoutMillis = 5_000L) { journey.providers.value.isNotEmpty() && !journey.busy.value }
        assertEquals(null, journey.draft.value.failure)
        click(FirstOpenTags.BACK)
        awaitTag("setup_provider")
    }

    /** A restart that fails at once shows no new state; the way out must already be there. */
    @Test
    fun losingWifiTwiceKeepsAWayOut() = runDesktopComposeUiTest(width = 360, height = 780) {
        val runtime = Runtime()
        val journey = FirstAgentJourney(runtime) {}
        val gemma = SetUpModel("s", "Gemma 4 E2B", 2_500_000_000, SetUpModel.State.NotDownloaded)
        val catalog = object : SetUpModels by runtime {
            override fun metered() = false
            override fun downloadOnWifi(model: SetUpModel) {
                runtime.models.value = listOf(gemma.copy(state = SetUpModel.State.Downloading(0.1f)))
                runtime.models.value = listOf(gemma.copy(state = SetUpModel.State.Failed("wifi_lost")))
            }
        }
        runtime.models.value = listOf(gemma)
        journey.local()
        setContent { SharedMaterialTheme(darkTheme = false) { FirstAgentScreen(journey, runtime, catalog) {} } }
        click("first_open_model_s-download")
        awaitTag("device_cancel")
        waitForIdle()
        click("device_cancel")
        awaitTag("first_open_model_s-download")
    }

    /** The size of a common phone: every sign-in is on the screen, and so is the way back. */
    @Test
    fun allProvidersShowOnAPhone() = runDesktopComposeUiTest(width = 411, height = 823) {
        val names = listOf("Anthropic", "Google Gemini", "OpenAI", "OpenRouter", "Anthropic (Claude Pro/Max)", "OpenAI (ChatGPT Plus/Pro)")
        val method = ProviderAuthMethod("key", "Key", fields = listOf(ProviderField("apiKey", "API key", secret = true, required = true)))
        val runtime = Runtime()
        val ports = object : FirstAgentPorts by runtime {
            override suspend fun providers() = names.mapIndexed { index, name ->
                ConnectableProvider("p$index", name, "", "p$index", "p$index", false, true, listOf(method), emptyList())
            }
        }
        val journey = FirstAgentJourney(ports) {}
        setContent { SharedMaterialTheme(darkTheme = false) { FirstAgentScreen(journey, ports, null) {} } }
        click("setup_provider")
        awaitTag("setup_p5")
        val list = onNodeWithTag("setup_providers").getUnclippedBoundsInRoot()
        val last = onNodeWithTag("setup_p5").getUnclippedBoundsInRoot()
        assertTrue(last.bottom <= list.bottom, "last $last in $list")
        assertTrue(onNodeWithTag(FirstOpenTags.BACK).getUnclippedBoundsInRoot().bottom <= 823.dp)
        picture("providers-phone")
    }

    @Test fun providerPath() = listOf(360, 1200).forEach { runPath(it, Runtime(hasDownload = false)) }
    @Test fun devicePath() = listOf(360, 1200).forEach { runPath(it, Runtime()) }
    @Test fun failedOpenPath() = listOf(360, 1200).forEach { runPath(it, Runtime(hasDownload = false, failOpen = true)) }

    @Test
    fun setupErrorsDoNotRequireKnowingHowTheAppWorks() {
        for (message in listOf(FirstOpenStrings.NO_PROVIDERS, FirstOpenStrings.NOT_CREATED)) {
            assertTrue(!message.contains("runtime", ignoreCase = true))
            assertTrue(message.contains("Try again"))
        }
    }

    @Test
    fun initialPreparationIsExplainedAndCancellable() {
        for (width in listOf(360, 1200)) runDesktopComposeUiTest(width = width, height = 780) {
            val ports = object : FirstAgentPorts by Runtime() {
                override suspend fun providers(): List<ConnectableProvider> = kotlinx.coroutines.awaitCancellation()
            }
            val journey = FirstAgentJourney(ports) {}
            var handler: (() -> Unit)? = null
            setContent {
                SharedMaterialTheme(darkTheme = false) {
                    FirstAgentScreen(journey, ports, null, registerBack = { handler = it }) { error("left while busy") }
                }
            }
            click("setup_provider")
            onNodeWithText(FirstOpenStrings.PREPARING).assertExists()
            picture("preparing-$width")
            if (width == 360) runOnIdle { checkNotNull(handler).invoke() } else click(FirstOpenTags.BACK)
            awaitTag("setup_provider")
        }
    }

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
        awaitTag("setup_openai")
    }

    private fun runPath(width: Int, runtime: Runtime) = runDesktopComposeUiTest(width = width, height = 780) {
        val device = runtime.hasDownload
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
        if (device) awaitTag("setup_local")
        picture("source-$device-$width")
        if (device) {
            click("setup_local")
            picture("download-$width")
            click("first_open_model_device-download")
            awaitTag("setup_name")
        } else {
            chooseProviderModel(width)
        }
        picture("name-$device-$width")
        onNodeWithTag("setup_name").performTextReplacement("Vega")
        click("setup_create")
        waitUntil(timeoutMillis = 5_000L) { done || journey.draft.value.failure != null }
        if (runtime.failOpen) {
            picture("failed-open-$width")
            onNodeWithText(FirstOpenStrings.RETRY).assertExists()
            click("setup_home")
            waitUntil(timeoutMillis = 5_000L) { done }
            assertTrue(done && runtime.home)
        } else {
            picture("opening-$width")
            assertTrue(done && runtime.opened)
        }
        assertEquals(1, runtime.created)
    }

    private fun ComposeUiTest.chooseProviderModel(width: Int) {
        onNodeWithTag("setup_local").assertDoesNotExist()
        onNodeWithText(FirstOpenStrings.MODEL_NONE).assertDoesNotExist()
        onNodeWithText(FirstOpenStrings.NO_MODELS).assertDoesNotExist()
        click("setup_provider")
        awaitTag("setup_openai")
        onNodeWithText(FirstOpenStrings.MORE_PROVIDERS).assertExists()
        onNodeWithTag("setup_terminal").assertDoesNotExist()
        onNodeWithTag("setup_openai").assertExists()
        picture("providers-$width")
        onNodeWithTag("setup_provider_search").performTextReplacement("cloud")
        onNodeWithTag("setup_openai").assertDoesNotExist()
        click("setup_cloud")
        picture("login-$width")
        onNodeWithTag("provider_field_apiKey").performTextReplacement("fixture")
        click("provider_connect_submit")
        awaitTag("setup_search")
        onNodeWithTag("setup_provider_search").assertDoesNotExist()
        picture("catalog-$width")
        onNodeWithTag("setup_models").performScrollToIndex(299)
        onNodeWithTag("setup_model_cloud/fast").assertExists()
        onNodeWithTag("setup_search").performTextReplacement("Cloud Fast")
        onNodeWithText("cloud/fast", useUnmergedTree = true).assertExists()
        onNodeWithTag("setup_search").performTextReplacement("cloud/fast")
        onNodeWithText("Cloud Fast", useUnmergedTree = true).assertExists()
        picture("filtered-$width")
        click("setup_model_cloud/fast")
    }

    private fun ComposeUiTest.awaitTag(tag: String) = waitUntil(timeoutMillis = 5_000L) {
        onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    private fun ComposeUiTest.click(tag: String) { onNodeWithTag(tag).performClick() }

    private fun ComposeUiTest.picture(label: String) {
        waitForIdle()
        val file = File("build/reports/onboarding").apply { mkdirs() }.resolve("$label.png")
        val layer = if (label.startsWith("login-")) 1 else 0
        ImageIO.write(onAllNodes(isRoot())[layer].captureToImage().toAwtImage(), "png", file)
    }
}
