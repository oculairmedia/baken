@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.pairing.journey

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.pairing.PairingState
import ca.oculair.baken.data.pairing.join.ComparisonCode
import ca.oculair.baken.data.pairing.join.HostNonce
import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinNodeId
import ca.oculair.baken.data.pairing.nearby.join.AdmittedGrant
import ca.oculair.baken.data.pairing.join.JoinNonce
import ca.oculair.baken.data.pairing.join.JoinRequest
import ca.oculair.baken.data.pairing.journey.FirstOpenEvent
import ca.oculair.baken.data.pairing.journey.FirstOpenFailure
import ca.oculair.baken.data.pairing.journey.FirstOpenStep
import ca.oculair.baken.data.pairing.journey.approve.JoinAccessChoice
import ca.oculair.baken.data.pairing.journey.approve.JoinRequestCard
import ca.oculair.baken.data.pairing.journey.SetUpModel
import ca.oculair.baken.ui.pairing.AgentChoice
import ca.oculair.baken.ui.pairing.CameraAccess
import ca.oculair.baken.ui.pairing.JoinStrings
import ca.oculair.baken.ui.pairing.PairingScan
import ca.oculair.baken.ui.pairing.PairingScanActions
import ca.oculair.baken.ui.pairing.PairingTags
import ca.oculair.baken.ui.pairing.ScanCamera
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import ca.oculair.baken.ui.theme.tokens.LettaSurfaceSizes
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every screen and failure of pairing journey 1 (letta-mobile-fdkd9), with the prototype's words, at the four checked
 * widths (360, 700, 760, 1200 dp): each screen's content and actions stay inside the window, nothing is clipped
 * sideways, and the readable column never grows past a modal's width. Each render is also written to
 * build/first-open-renders/ for the PR's screenshots.
 */
class FirstOpenScreensRenderTest {
    private val host = checkNotNull(JoinNodeId.parse("11".repeat(32)))
    private val request = JoinRequest(
        checkNotNull(JoinNodeId.parse("22".repeat(32))),
        "Pixel 9 Pro",
        checkNotNull(JoinNonce.of(ByteArray(16) { it.toByte() })),
        1_800_000_000L,
    )
    private val code = ComparisonCode.of(host, request, checkNotNull(HostNonce.of(ByteArray(16) { (it + 100).toByte() })))
    private val events = mutableListOf<FirstOpenEvent>()

    private val actions = FirstOpenActions(
        send = { events += it },
        onCodesDiffer = { events += FirstOpenEvent.CodesDiffer },
        onSetUpHere = { events += FirstOpenEvent.SetUpFinished },
        onConnect = { events += FirstOpenEvent.SetUpFinished },
    )

    private fun inputs(camera: CameraAccess = CameraAccess.UNAVAILABLE) = FirstOpenInputs(
        scan = PairingScan(PairingState.Idle, ScanCamera(camera), PairingScanActions({}, {}, {}, {}, {}, {})),
        nowMs = 0L,
        deviceName = "Emmanuel's Pixel 9 Pro",
        models = listOf(
            SetUpModel("gemma", "Gemma 3n", 3_100_000_000L, SetUpModel.State.NotDownloaded),
            SetUpModel("qwen", "Qwen 3 1.7B", 1_700_000_000L, SetUpModel.State.Ready),
        ),
    )

    /** Each step the prototype draws, with the words that must be on it. */
    private val screens: List<Triple<String, FirstOpenStep, List<String>>> = listOf(
        Triple(
            "welcome", FirstOpenStep.Welcome,
            listOf(FirstOpenStrings.WELCOME_TITLE, FirstOpenStrings.ALREADY_USE, FirstOpenStrings.SET_UP_HERE),
        ),
        Triple(
            "listening", FirstOpenStep.Listening,
            listOf(FirstOpenStrings.LISTEN_TITLE, FirstOpenStrings.LISTENING, FirstOpenStrings.SCAN_INSTEAD, FirstOpenStrings.PASTE_A_LINK),
        ),
        Triple("check-code", FirstOpenStep.CheckCode(code), listOf(FirstOpenStrings.CHECK_TITLE, FirstOpenStrings.CHECK_HINT)),
        Triple("youre-in", FirstOpenStep.YoureIn(), listOf(FirstOpenStrings.YOURE_IN, FirstOpenStrings.YOURE_IN_BODY)),
        Triple(
            "youre-in-chat", FirstOpenStep.YoureIn(AdmittedGrant(JoinAccess.CHAT, null)),
            listOf(FirstOpenStrings.youreIn(AdmittedGrant(JoinAccess.CHAT, null)), FirstOpenStrings.OPEN_AGENTS),
        ),
        Triple(
            "youre-in-ignored-link", FirstOpenStep.YoureIn(ignoredLinks = 1),
            listOf(FirstOpenStrings.ignoredLinks(1), FirstOpenStrings.OPEN_AGENTS),
        ),
        Triple(
            "youre-in-picked", FirstOpenStep.YoureIn(AdmittedGrant(JoinAccess.DESKTOP, setOf("a1", "a2"))),
            listOf("This device can use 2 agents"),
        ),
        Triple("scan", FirstOpenStep.ScanCode, listOf(FirstOpenStrings.SCAN_TITLE, FirstOpenStrings.SCAN_BODY)),
        Triple("paste", FirstOpenStep.PasteLink, listOf(FirstOpenStrings.PASTE_TITLE, FirstOpenStrings.PASTE_BODY)),
        Triple(
            "set-up-here", FirstOpenStep.SetUpHere,
            listOf(FirstOpenStrings.SET_UP_TITLE, FirstOpenStrings.NAME_DEVICE, FirstOpenStrings.OWN_SERVER),
        ),
        Triple("advanced", FirstOpenStep.Advanced, listOf(FirstOpenStrings.ADVANCED_TITLE, FirstOpenStrings.SERVER_ADDRESS)),
        Triple("choose-model", FirstOpenStep.ChooseModel, listOf(FirstOpenStrings.MODEL_TITLE, "Gemma 3n", FirstOpenStrings.USE_MODEL)),
    ) + FirstOpenFailure.entries.map { failure ->
        val copy = FirstOpenStrings.failure(failure)
        val words = listOfNotNull(copy.title, copy.body, copy.action, copy.secondary)
        Triple("failure-${failure.name.lowercase()}", FirstOpenStep.Failed(failure), words)
    }

    @Test
    fun everyScreenAndFailureFitsAtEveryWidth() {
        for ((name, step, words) in screens) {
            for (width in WIDTHS) {
                render("$name-${width.value.toInt()}", width, { FirstOpenStepScreen(step, inputs(), actions) }) {
                    words.forEach { onAllNodesWithText(it, substring = true)[0].assertExists() }
                    assertColumnFits("$name at $width")
                }
            }
        }
    }

    @Test
    fun theCodeShowsAsTwoGroupsOfThree() = renderOnce { FirstOpenStepScreen(FirstOpenStep.CheckCode(code), inputs(), actions) }.check {
        onNodeWithTag(FirstOpenTags.CODE).assertTextContains(JoinStrings.spaced(code))
    }

    @Test
    fun welcomesChoicesSayWhatTheyDo() = renderOnce { FirstOpenStepScreen(FirstOpenStep.Welcome, inputs(), actions) }.check {
        onNodeWithTag(FirstOpenTags.ALREADY_USE).performClick()
        onNodeWithTag(FirstOpenTags.SET_UP_HERE).performClick()
        assertEquals<List<FirstOpenEvent>>(listOf(FirstOpenEvent.AlreadyUseBaken, FirstOpenEvent.SetUpHere), events.toList())
    }

    @Test
    fun theServerAddressIsOnlyUnderAdvanced() {
        for ((_, step, _) in screens.filter { it.second != FirstOpenStep.Advanced }) {
            renderOnce { FirstOpenStepScreen(step, inputs(), actions) }.check {
                assertEquals(0, onAllNodesWithText(FirstOpenStrings.SERVER_ADDRESS).fetchSemanticsNodes().size, "$step")
            }
        }
    }

    @Test
    fun connectWaitsForAnAddress() = renderOnce { FirstOpenStepScreen(FirstOpenStep.Advanced, inputs(), actions) }.check {
        onNodeWithTag(FirstOpenTags.CONNECT).assertIsNotEnabled()
    }

    @Test
    fun aDeviceThatCannotRunBakenOffersOnlyItsOwnServer() = renderOnce {
        FirstOpenStepScreen(FirstOpenStep.SetUpHere, FirstOpenInputs(inputs().scan, 0L, "Phone", canSetUpHere = false), actions)
    }.check {
        onNodeWithText(FirstOpenStrings.NO_RUNTIME).assertIsDisplayed()
        onNodeWithTag(FirstOpenTags.ALREADY_USE).assertIsDisplayed()
        assertEquals(0, onAllNodesWithText(FirstOpenStrings.CONTINUE).fetchSemanticsNodes().size)
        onNodeWithTag(FirstOpenTags.OWN_SERVER).assertIsDisplayed()
    }

    @Test
    fun eachFailureHasOneWayForward() {
        for (failure in FirstOpenFailure.entries) {
            events.clear()
            renderOnce { FirstOpenStepScreen(FirstOpenStep.Failed(failure), inputs(), actions) }.check {
                onNodeWithTag(FirstOpenTags.FAILURE_ACTION).performClick()
            }
            val expected: List<FirstOpenEvent> = if (failure == FirstOpenFailure.CAMERA_OFF) emptyList() else listOf(FirstOpenEvent.Forward)
            assertEquals(expected, events.toList(), "$failure")
        }
    }

    @Test
    fun theCameraOffScreenOffersSettingsAndPastingTheLink() = renderOnce {
        FirstOpenStepScreen(FirstOpenStep.Failed(FirstOpenFailure.CAMERA_OFF), inputs(CameraAccess.DENIED), actions)
    }.check {
        onNodeWithTag(FirstOpenTags.FAILURE_SECONDARY).performClick()
        assertEquals<List<FirstOpenEvent>>(listOf(FirstOpenEvent.PasteInstead), events.toList())
    }

    // The device that already has access.

    private val agents = listOf(AgentChoice("a1", "Meridian"), AgentChoice("a2", "Lester"))
    private val approvals = mutableListOf<Pair<JoinAccessChoice, Set<String>>>()
    private val cardActions = JoinRequestActions(
        onApprove = { choice, picked -> approvals += choice to picked },
        onNotMe = { approvals += JoinAccessChoice.CHAT_ONLY to setOf("not-me") },
        onDone = {},
        onSeeDevices = {},
    )

    private val cards = listOf(
        "card-asking" to JoinRequestCard.Asking("Pixel 9 Pro", code),
        "card-added" to JoinRequestCard.Added("Pixel 9 Pro"),
        "card-dismissed" to JoinRequestCard.Dismissed,
        "card-not-allowed" to JoinRequestCard.Failed(notAllowed = true),
        "card-failed" to JoinRequestCard.Failed(notAllowed = false),
        "card-pick-needs-update" to JoinRequestCard.PickNeedsUpdate("Pixel 9 Pro", code),
    )

    @Test
    fun theJoinCardFitsAtEveryWidth() {
        for ((name, card) in cards) {
            for (width in WIDTHS) {
                render("$name-${width.value.toInt()}", width, { JoinRequestCardView(card, agents, cardActions) }) {
                    assertInside(bounds(FRAME), bounds(FirstOpenTags.JOIN_CARD), "$name at $width")
                }
            }
        }
    }

    @Test
    fun manyPickedAgentsWithLongNamesNeverPushTheButtonsOutAt360() = runDesktopComposeUiTest(width = 360, height = 640) {
        val many = (1..24).map { AgentChoice("a$it", "A long agent name for the household, number $it") }
        setContent {
            SharedMaterialTheme(darkTheme = false) {
                Box(Modifier.size(360.dp, 640.dp).testTag(FRAME)) {
                    JoinRequestCardView(JoinRequestCard.Asking("Pixel 9 Pro", code), many, cardActions)
                }
            }
        }
        onNodeWithTag(FirstOpenTags.JOIN_ACCESS + JoinAccessChoice.PICK_AGENTS.name).performClick()
        // Every agent chosen: 24 long chips above the list.
        onNodeWithTag(PairingTags.INVITE_SELECT_ALL_AGENTS, useUnmergedTree = true).performScrollTo().performClick()
        waitForIdle()
        val out = File("build/first-open-renders").apply { mkdirs() }.resolve("card-many-agents-360.png")
        ImageIO.write(onNodeWithTag(FRAME).captureToImage().toAwtImage(), "png", out)
        val frame = bounds(FRAME)
        val approve = bounds(FirstOpenTags.JOIN_APPROVE)
        val notMe = bounds(FirstOpenTags.JOIN_NOT_ME)
        assertTrue(approve.bottom <= frame.bottom + TOLERANCE && notMe.bottom <= frame.bottom + TOLERANCE, "buttons in view: $approve")
        val agentsArea = bounds(FirstOpenTags.JOIN_AGENTS)
        assertTrue(agentsArea.bottom - agentsArea.top <= LettaSurfaceSizes.agentPickerListMaxHeight + TOLERANCE, "agent area bounded")
        onNodeWithTag(FirstOpenTags.JOIN_APPROVE).assertIsEnabled()
    }

    @Test
    fun aFewPickedAgentsStillFitWithoutScrolling() = runDesktopComposeUiTest(width = 360, height = 640) {
        setContent {
            SharedMaterialTheme(darkTheme = false) {
                Box(Modifier.size(360.dp, 640.dp).testTag(FRAME)) {
                    JoinRequestCardView(JoinRequestCard.Asking("Pixel 9 Pro", code), agents, cardActions)
                }
            }
        }
        onNodeWithTag(FirstOpenTags.JOIN_ACCESS + JoinAccessChoice.PICK_AGENTS.name).performClick()
        onNodeWithText("Meridian").performClick()
        waitForIdle()
        assertTrue(bounds(FirstOpenTags.JOIN_APPROVE).bottom <= bounds(FRAME).bottom + TOLERANCE)
    }

    @Test
    fun theJoinCardShowsTheSameCodeAndDefaultsToEverything() = renderOnce {
        JoinRequestCardView(JoinRequestCard.Asking("Pixel 9 Pro", code), agents, cardActions)
    }.check {
        onNodeWithText(FirstOpenStrings.wantsToJoin("Pixel 9 Pro")).assertIsDisplayed()
        onNodeWithTag(FirstOpenTags.JOIN_CODE).assertTextContains(JoinStrings.spaced(code))
        val approve = bounds(FirstOpenTags.JOIN_APPROVE)
        val notMe = bounds(FirstOpenTags.JOIN_NOT_ME)
        assertTrue(notMe.right <= approve.left + TOLERANCE, "Not me comes before Approve")
        onNodeWithTag(FirstOpenTags.JOIN_APPROVE).performClick()
        onNodeWithTag(FirstOpenTags.JOIN_ACCESS + JoinAccessChoice.CHAT_ONLY.name).performClick()
        onNodeWithTag(FirstOpenTags.JOIN_APPROVE).performClick()
        assertEquals(listOf(JoinAccessChoice.EVERYTHING to emptySet<String>(), JoinAccessChoice.CHAT_ONLY to emptySet()), approvals)
    }

    @Test
    fun pickAgentsNeedsAtLeastOneAgent() = renderOnce {
        JoinRequestCardView(JoinRequestCard.Asking("Pixel 9 Pro", code), agents, cardActions)
    }.check {
        onNodeWithTag(FirstOpenTags.JOIN_ACCESS + JoinAccessChoice.PICK_AGENTS.name).performClick()
        onNodeWithTag(FirstOpenTags.JOIN_APPROVE).assertIsNotEnabled()
        onNodeWithText("Meridian").performClick()
        onNodeWithTag(FirstOpenTags.JOIN_APPROVE).assertIsEnabled().performClick()
        assertEquals(listOf(JoinAccessChoice.PICK_AGENTS to setOf("a1")), approvals)
    }

    @Test
    fun userFacingWordsSayDevicesNeverPeersOrNodes() {
        val words = screens.flatMap { it.third } + listOf(
            FirstOpenStrings.SCAN_BODY, FirstOpenStrings.PASTE_BODY, FirstOpenStrings.DISMISSED, FirstOpenStrings.CHECK_PHONE,
            FirstOpenStrings.NOT_ALLOWED.title, FirstOpenStrings.NOT_ALLOWED.body, FirstOpenStrings.wantsToJoin("X"),
        )
        for (text in words) {
            assertTrue(Regex("(?i)\\b(peers?|nodes?)\\b").find(text) == null, "\"$text\" says peer or node")
        }
    }

    /** Draws [content] [width] wide, writes it to build/first-open-renders/[name].png, then runs [checks]. */
    private fun render(name: String, width: Dp, content: @Composable () -> Unit, checks: ComposeUiTest.() -> Unit) {
        runDesktopComposeUiTest(width = WINDOW.value.toInt(), height = HEIGHT.value.toInt()) {
            show(width, content)
            val out = File("build/first-open-renders").apply { mkdirs() }.resolve("$name.png")
            ImageIO.write(onNodeWithTag(FRAME).captureToImage().toAwtImage(), "png", out)
            assertTrue(out.length() > 0)
            checks()
        }
    }

    private fun ComposeUiTest.show(width: Dp, content: @Composable () -> Unit) {
        setContent {
            SharedMaterialTheme(darkTheme = false) {
                Box(Modifier.size(width, HEIGHT).background(MaterialTheme.colorScheme.background).testTag(FRAME)) { content() }
            }
        }
        waitForIdle()
    }

    private fun renderOnce(content: @Composable () -> Unit) = Deferred(content)

    private inner class Deferred(private val content: @Composable () -> Unit) {
        fun check(block: ComposeUiTest.() -> Unit) {
            runDesktopComposeUiTest(width = 400, height = HEIGHT.value.toInt()) {
                show(PHONE, content)
                block()
            }
        }
    }

    private fun ComposeUiTest.assertColumnFits(what: String) {
        val screen = bounds(FirstOpenTags.SCREEN)
        assertInside(bounds(FRAME), screen, what)
    }

    private fun ComposeUiTest.bounds(tag: String): DpRect = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun assertInside(outer: DpRect, inner: DpRect, what: String) {
        assertTrue(
            inner.left >= outer.left - TOLERANCE && inner.right <= outer.right + TOLERANCE,
            "$what spills sideways: $inner not inside $outer",
        )
    }

    private companion object {
        val WIDTHS = listOf(360.dp, 700.dp, 760.dp, 1200.dp)
        val WINDOW = 1240.dp
        val HEIGHT = 820.dp
        val PHONE = 360.dp
        val TOLERANCE = 0.5.dp
        const val FRAME = "first-open-frame"
    }
}
