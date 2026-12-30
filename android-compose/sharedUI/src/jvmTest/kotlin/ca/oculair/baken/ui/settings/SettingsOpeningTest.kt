package ca.oculair.baken.ui.settings

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.pairing.PairingFlow
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.shell.ShellSettingsSection
import ca.oculair.baken.ui.pairing.InstallAndPairBindings
import ca.oculair.baken.data.pairing.PairLink
import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.RedeemOutcome
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.runBlocking
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.ui.host.LettaHost
import ca.oculair.baken.ui.host.ProvideLettaHost
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SettingsOpeningTest {
    private val config = LettaConfig(id = "test", mode = LettaConfig.Mode.SELF_HOSTED, serverUrl = "", accessToken = null)
    private lateinit var flow: PairingFlow
    private var starts = 0
    private val services = SettingsPageServices(
        backend = BackendSettingsActions(onConfigSaved = {}),
        onOpenProviders = {},
        pairing = InstallAndPairBindings(
            joinFlow = {
                starts++
                PairingFlow(
                    { invite, _ -> RedeemOutcome.Paired(PairedHost(invite.nodeId, "${invite.nodeId}@h:1"), alreadyPaired = false) },
                    {}, "test", { 0L },
                ).also { flow = it }
            },
            qrEncoder = QrEncoder { null }, rpc = null, agents = emptyList(), onOpenChat = {}, nowMs = { 0L },
        ),
    )

    private fun ComposeUiTest.nodes(prefix: String) = onAllNodes(
        SemanticsMatcher(prefix) { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true },
        useUnmergedTree = true,
    ).fetchSemanticsNodes()

    private fun ComposeUiTest.bounds() = nodes(SettingsPageTags.GROUP_PREFIX).associate {
        it.config[SemanticsProperties.TestTag].removePrefix(SettingsPageTags.GROUP_PREFIX) to (it.positionInRoot to it.size)
    }

    @Test
    fun pairingNotEarly() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent { Frame { SettingsPage(SettingsPageState(config), services) } }
        onNodeWithTag(SettingsPageTags.PAIRING).assertExists()
        assertEquals(0, starts)
        repeat(3) { mainClock.advanceTimeByFrame() }
        waitForIdle()
        assertEquals(1, starts)
    }

    @Test
    fun sectionNoJump() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent {
            Frame {
                SettingsPage(SettingsPageState(config, section = ShellSettingsSection.Providers), services,
                    Modifier.requiredSize(400.dp, 400.dp))
            }
        }
        val first = bounds()
        onNodeWithTag(SettingsPageTags.GROUP_PREFIX + "Providers").assertIsDisplayed()
        repeat(12) {
            mainClock.advanceTimeByFrame()
            assertEquals(first, bounds())
        }
    }

    @Test
    fun completeGroupsAndStableBoundsOnFirstFrame() {
        for (width in listOf(400, 750, 1300)) {
            for (scale in listOf(1f, 1.6f)) {
                verifyOpening(width, scale, null)
                verifyOpening(width, scale, "test")
            }
        }
    }

    private fun verifyOpening(width: Int, scale: Float, token: String?) = runComposeUiTest {
        mainClock.autoAdvance = false
        val state = SettingsPageState(config.copy(accessToken = token))
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, scale)) {
                Frame { SettingsPage(state, services, Modifier.requiredSize(width.dp, 600.dp)) }
            }
        }
        val first = bounds()
        val expected = listOfNotNull("Backend", "Appearance", "Providers", token?.let { "Danger" })
        assertEquals(expected.take(first.size), first.keys.toList())
        assertTrue(first.isNotEmpty())
        assertTrue(nodes(SettingsSectionTags.ROW_PREFIX).isNotEmpty())
        repeat(10) { frame ->
            when (frame) {
                3 -> flow.submit("invalid")
                5 -> flow.submit(link())
                7 -> runBlocking { flow.confirm() }
            }
            mainClock.advanceTimeByFrame()
            val current = bounds()
            if (frame >= 2) assertEquals(expected, current.keys.toList())
            // Explicit trust and failure prompts expand the card in the page flow.
            if (frame < 3) assertEquals(first, current.filterKeys { it in first })
            assertEquals(first.getValue("Backend").first, current.getValue("Backend").first)
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun link(): String {
        val nodeId = "ab".repeat(32)
        val json = """{"version":1,"node_id":"$nodeId","signed_secret":"invite:${"5".repeat(64)}","expires_at_ms":900000,"signature":"s"}"""
        val envelope = "letta-qr-v1." + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(json.encodeToByteArray())
        return PairLink(envelope, "h:1").encode()
    }

    @Test
    fun thirtyOpenings() = runComposeUiTest {
        mainClock.autoAdvance = false
        val opening = mutableStateOf(0)
        setContent {
            Frame {
                key(opening.value) {
                    if (opening.value > 0) SettingsPage(SettingsPageState(config), services, Modifier.requiredSize(400.dp, 600.dp))
                }
            }
        }
        repeat(30) {
            val start = System.nanoTime()
            opening.value++
            mainClock.advanceTimeByFrame()
            val first = bounds()
            val visible = System.nanoTime() - start
            var complete = first
            repeat(3) {
                if (complete.size < 3) {
                    mainClock.advanceTimeByFrame()
                    complete = bounds()
                }
            }
            val nanos = System.nanoTime() - start
            assertEquals(3, complete.size)
            val rows = nodes(SettingsSectionTags.ROW_PREFIX).size
            println("OPEN $visible $nanos $rows $first $complete")
        }
    }

    @Test
    fun firstAndSettledPictures() {
        for (width in listOf(400, 1280)) {
            for (theme in listOf("light", "dark")) {
                picture(width, theme, "paired")
                picture(width, theme, "unpaired")
            }
        }
    }

    private fun picture(width: Int, theme: String, host: String) = runDesktopComposeUiTest(width = width, height = 850) {
        mainClock.autoAdvance = false
        val paired = host == "paired"
        val connection = if (paired) BackendConnectionStatus.Connected("Iroh") else BackendConnectionStatus.Unconfigured
        val state = SettingsPageState(config.copy(serverUrl = if (paired) "ws://host.example.invalid:4500" else ""), connection)
        setContent {
            ProvideLettaHost(LettaHost.Pointer) {
                SharedMaterialTheme(darkTheme = theme == "dark") { SettingsPage(state, services) }
            }
        }
        val out = File("build/settings-look").apply { mkdirs() }
        val first = bounds()
        for (frame in listOf("first", "settled")) {
            if (frame == "settled") repeat(5) { mainClock.advanceTimeByFrame() }
            val image = onAllNodes(isRoot())[0].captureToImage().toAwtImage()
            ImageIO.write(image, "png", out.resolve("$width-$theme-$host-$frame.png"))
            assertEquals(first, bounds().filterKeys { it in first })
        }
    }
}
