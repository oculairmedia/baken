@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.chat.surface.status

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.runtime.CommandActivity
import ca.oculair.baken.data.runtime.CommandState
import ca.oculair.baken.data.runtime.LiveCompaction
import ca.oculair.baken.data.runtime.LiveNotice
import ca.oculair.baken.data.runtime.LiveRetry
import ca.oculair.baken.data.runtime.LoopPhase
import ca.oculair.baken.data.runtime.NoticeLevel
import ca.oculair.baken.data.runtime.RuntimeLiveStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** letta-mobile-bzvro.7 / .8 (F07, F08): the status line above the composer. */
class RunStatusLineUiTest {
    @Test
    fun unrecognizedStatusStillShowsWorking() = runComposeUiTest {
        val status = RuntimeLiveStatus(phase = LoopPhase.fromWire("NEW_PHASE"))
        setContent { MaterialTheme { RunStatusLine(status) } }
        onNodeWithTag(RunStatusTestTags.PHASE).assertTextEquals("Working…")
        onNodeWithTag(RunStatusTestTags.SPINNER).assertExists()
    }

    @Test
    fun nothingToSayDrawsNothing() = runComposeUiTest {
        setContent { MaterialTheme { RunStatusLine(RuntimeLiveStatus.Idle) } }
        onNodeWithTag(RunStatusTestTags.LINE).assertDoesNotExist()
    }

    @Test
    fun aRunningCompactionSaysSo() = runComposeUiTest {
        setContent { MaterialTheme { RunStatusLine(RuntimeLiveStatus(compaction = LiveCompaction(running = true))) } }
        onNodeWithText("Compacting the conversation…").assertExists()
    }

    @Test
    fun aFinishedCompactionGivesItsMessageCounts() = runComposeUiTest {
        val stats = ca.oculair.baken.runtime.CompactionStats(messagesCountBefore = 48, messagesCountAfter = 12)
        setContent {
            MaterialTheme { RunStatusLine(RuntimeLiveStatus(compaction = LiveCompaction(running = false, stats = stats))) }
        }
        onNodeWithText("Conversation compacted · 48 → 12 messages").assertExists()
    }

    @Test
    fun theLoopPhaseIsNamed() = runComposeUiTest {
        setContent { MaterialTheme { RunStatusLine(RuntimeLiveStatus(phase = LoopPhase.WaitingForResponse)) } }
        onNodeWithTag(RunStatusTestTags.PHASE).assertTextEquals("Waiting for the model…")
    }

    @Test
    fun waitingForTheModelSetsTheExpectationThatNothingMayArrive() = runComposeUiTest {
        setContent { MaterialTheme { RunStatusLine(RuntimeLiveStatus(phase = LoopPhase.WaitingForResponse)) } }
        mainClock.advanceTimeBy(HINT_AFTER_MILLIS + 100)
        onNodeWithTag(RunStatusTestTags.HINT).assertTextEquals("There may be no new messages while it generates.")
    }

    @Test
    fun theSpinnerSaysItIsTheLatestReportedPhaseNotProgress() = runComposeUiTest {
        setContent { MaterialTheme { RunStatusLine(RuntimeLiveStatus(phase = LoopPhase.ExecutingClientTool)) } }
        onNodeWithTag(RunStatusTestTags.SPINNER)
            .assertContentDescriptionEquals("This is the latest reported phase, not a live progress indicator.")
        mainClock.advanceTimeBy(HINT_AFTER_MILLIS + 100)
        onNodeWithTag(RunStatusTestTags.HINT).assertDoesNotExist()
    }

    @Test
    fun theHintStaysWhileTheCompanionShowsThePhase() = runComposeUiTest {
        setContent {
            MaterialTheme {
                RunStatusLine(RuntimeLiveStatus(phase = LoopPhase.WaitingForResponse), companionShowing = true)
            }
        }
        onNodeWithTag(RunStatusTestTags.PHASE).assertDoesNotExist()
        mainClock.advanceTimeBy(HINT_AFTER_MILLIS + 100)
        onNodeWithTag(RunStatusTestTags.HINT).assertTextEquals("There may be no new messages while it generates.")
    }

    @Test
    fun briefPhasesToolsCommandsAndRetriesCarryNoHint() {
        val retry = LiveRetry(attempt = 2, maxAttempts = 5, delayMs = 4_000L, atEpochMs = 0L)
        assertNull(phaseHint(RuntimeLiveStatus(phase = LoopPhase.SendingRequest)))
        assertNull(phaseHint(RuntimeLiveStatus(phase = LoopPhase.ProcessingResponse)))
        assertNull(phaseHint(RuntimeLiveStatus(phase = LoopPhase.ExecutingClientTool)))
        assertNull(phaseHint(RuntimeLiveStatus(phase = LoopPhase.ExecutingCommand)))
        assertNull(phaseHint(RuntimeLiveStatus(phase = LoopPhase.WaitingForResponse, retry = retry)))
        assertNull(phaseHint(RuntimeLiveStatus.Idle))
        assertNotNull(phaseHint(RuntimeLiveStatus(phase = LoopPhase.WaitingOnApproval)))
        assertNotNull(phaseHint(RuntimeLiveStatus(phase = LoopPhase.fromWire("NEW_PHASE"))))
    }

    @Test
    fun aRetryCountsDownAndNamesTheProvider() = runComposeUiTest {
        val retry = LiveRetry(attempt = 2, maxAttempts = 5, delayMs = 4_000L, provider = "anthropic", atEpochMs = 10_000L)
        setContent {
            MaterialTheme { RunStatusLine(RuntimeLiveStatus(phase = LoopPhase.Retrying, retry = retry), now = { 10_000L }) }
        }
        onNodeWithTag(RunStatusTestTags.PHASE).assertTextEquals("Retrying (2/5) in 4 s · anthropic")
    }

    @Test
    fun thePhaseIsHiddenWhileTheCompanionShowsIt() = runComposeUiTest {
        setContent {
            MaterialTheme {
                RunStatusLine(RuntimeLiveStatus(phase = LoopPhase.ProcessingResponse), companionShowing = true)
            }
        }
        onNodeWithTag(RunStatusTestTags.LINE).assertDoesNotExist()
        onNodeWithTag(RunStatusTestTags.PHASE).assertDoesNotExist()
    }

    /** Runs the line through [steps] of phase and companion, and says after each whether the phase row is drawn. */
    private fun phaseRows(vararg steps: Pair<LoopPhase?, Boolean>): List<Boolean> {
        val seen = mutableListOf<Boolean>()
        runComposeUiTest {
            var step by mutableStateOf(steps.first())
            setContent {
                MaterialTheme { RunStatusLine(RuntimeLiveStatus(phase = step.first), companionShowing = step.second) }
            }
            for (next in steps) {
                step = next
                waitForIdle()
                seen += onAllNodesWithTag(RunStatusTestTags.PHASE).fetchSemanticsNodes().isNotEmpty()
            }
        }
        return seen
    }

    /** As logged on a phone: a wait for the model that lasts a tenth of a second must not push the messages up and back. */
    @Test
    fun aHintForAFleetingPhaseTakesNoSpace() = runComposeUiTest {
        var phase by mutableStateOf<LoopPhase?>(LoopPhase.SendingRequest)
        mainClock.autoAdvance = false
        setContent { MaterialTheme { RunStatusLine(RuntimeLiveStatus(phase = phase), companionShowing = true) } }
        for (next in listOf(LoopPhase.WaitingForResponse, LoopPhase.ProcessingResponse, null)) {
            phase = next
            repeat(6) {
                mainClock.advanceTimeByFrame()
                onNodeWithTag(RunStatusTestTags.LINE).assertDoesNotExist()
            }
        }
    }

    @Test
    fun theApprovalHintDoesNotWait() = runComposeUiTest {
        setContent { MaterialTheme { RunStatusLine(RuntimeLiveStatus(phase = LoopPhase.WaitingOnApproval)) } }
        onNodeWithTag(RunStatusTestTags.HINT).assertExists()
    }

    /** As logged on a phone: the phase moves on in the very frame in which the companion leaves, before the turn ends. */
    @Test
    fun aPhaseArrivingAsTheCompanionLeavesDrawsNoLine() {
        val rows = phaseRows(
            LoopPhase.SendingRequest to true,
            LoopPhase.ProcessingResponse to false,
            null to false,
        )
        assertEquals(listOf(false, false, false), rows)
    }

    @Test
    fun waitingForApprovalIsSaidOnceTheCompanionLeaves() {
        val rows = phaseRows(LoopPhase.ExecutingClientTool to true, LoopPhase.WaitingOnApproval to false)
        assertEquals(listOf(false, true), rows)
    }

    /** The server can report a retry without its details; then the plain label is all there is to say. */
    @Test
    fun aRetryWithoutDetailsIsSaidOnceTheCompanionLeaves() {
        val rows = phaseRows(LoopPhase.ProcessingResponse to true, LoopPhase.Retrying to false)
        assertEquals(listOf(false, true), rows)
    }

    /** The line stays composed while the chat page moves to another conversation, whose turn is running too. */
    @Test
    fun anotherConversationsRunningTurnDecidesAnew() = runComposeUiTest {
        var conversation by mutableStateOf("one")
        var companion by mutableStateOf(true)
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalRunStatusConversation provides conversation) {
                    RunStatusLine(RuntimeLiveStatus(phase = LoopPhase.ProcessingResponse), companionShowing = companion)
                }
            }
        }
        waitForIdle()
        onNodeWithTag(RunStatusTestTags.PHASE).assertDoesNotExist()
        companion = false
        waitForIdle()
        onNodeWithTag(RunStatusTestTags.PHASE).assertDoesNotExist()
        conversation = "two"
        waitForIdle()
        onNodeWithTag(RunStatusTestTags.PHASE).assertExists()
    }

    @Test
    fun theNextTurnDecidesAnew() {
        val rows = phaseRows(LoopPhase.ProcessingResponse to true, null to false, LoopPhase.ProcessingResponse to false)
        assertEquals(listOf(false, false, true), rows)
    }

    @Test
    fun aRetryCountdownStaysWhileTheCompanionShows() = runComposeUiTest {
        val retry = LiveRetry(attempt = 2, maxAttempts = 5, delayMs = 4_000L, provider = "anthropic", atEpochMs = 10_000L)
        setContent {
            MaterialTheme {
                RunStatusLine(
                    RuntimeLiveStatus(phase = LoopPhase.Retrying, retry = retry),
                    companionShowing = true,
                    now = { 10_000L },
                )
            }
        }
        onNodeWithTag(RunStatusTestTags.PHASE).assertTextEquals("Retrying (2/5) in 4 s · anthropic")
    }

    @Test
    fun aHostWithoutTheCompanionKeepsThePhaseLine() = runComposeUiTest {
        setContent {
            MaterialTheme {
                RunStatusLine(RuntimeLiveStatus(phase = LoopPhase.ProcessingResponse), companionShowing = false)
            }
        }
        onNodeWithTag(RunStatusTestTags.PHASE).assertExists()
    }

    @Test
    fun aDueRetryReadsAsRetryingNow() {
        val retry = LiveRetry(attempt = 3, maxAttempts = 5, delayMs = 1_000L, atEpochMs = 0L)
        assertEquals(0, retrySecondsLeft(retry, nowMs = 5_000L))
        assertEquals(1, retrySecondsLeft(retry, nowMs = 1L))
        assertEquals(1, retrySecondsLeft(retry, nowMs = 0L))
    }

    @Test
    fun theLineClearsWhenTheLoopGoesBackToWaitingOnInput() = runComposeUiTest {
        var status by mutableStateOf(RuntimeLiveStatus(phase = LoopPhase.ProcessingResponse))
        setContent { MaterialTheme { RunStatusLine(status) } }
        onNodeWithTag(RunStatusTestTags.PHASE).assertTextEquals("Processing the response…")
        status = RuntimeLiveStatus(phase = LoopPhase.fromWire("UNKNOWN"))
        waitForIdle()
        onNodeWithTag(RunStatusTestTags.PHASE).assertTextEquals("Run status unavailable")
        onNodeWithTag(RunStatusTestTags.SPINNER).assertDoesNotExist()
        status = RuntimeLiveStatus(phase = LoopPhase.ProcessingResponse)
        waitForIdle()
        onNodeWithTag(RunStatusTestTags.PHASE).assertTextEquals("Processing the response…")
        status = RuntimeLiveStatus.Idle
        waitForIdle()
        onNodeWithTag(RunStatusTestTags.LINE).assertDoesNotExist()
    }

    @Test
    fun aServerNoticeShowsBesideThePhase() = runComposeUiTest {
        setContent {
            MaterialTheme {
                RunStatusLine(
                    RuntimeLiveStatus(
                        phase = LoopPhase.ExecutingCommand,
                        notice = LiveNotice("Compacting conversation", NoticeLevel.Warning),
                    ),
                )
            }
        }
        onNodeWithTag(RunStatusTestTags.PHASE).assertTextEquals("Running a command…")
        onNodeWithTag(RunStatusTestTags.NOTICE).assertTextEquals("Compacting conversation")
    }

    @Test
    fun aRunningCommandThenItsOutputUntilDismissed() = runComposeUiTest {
        var status by mutableStateOf(
            RuntimeLiveStatus(commands = listOf(CommandActivity("cmd-1", "/compact", slash = true, state = CommandState.Running))),
        )
        setContent { MaterialTheme { RunStatusLine(status) } }
        onNodeWithText("Running /compact…").assertExists()
        onNodeWithTag(RunStatusTestTags.COMMAND_DISMISS).assertDoesNotExist()

        status = RuntimeLiveStatus(
            commands = listOf(
                CommandActivity("cmd-1", "/compact", slash = true, state = CommandState.Succeeded, output = "Compacted 42 messages"),
            ),
        )
        waitForIdle()
        onNodeWithText("/compact finished").assertExists()
        onNodeWithTag(RunStatusTestTags.COMMAND_OUTPUT).assertTextEquals("Compacted 42 messages")
        onNodeWithTag(RunStatusTestTags.COMMAND_DISMISS).performClick()
        onNodeWithTag(RunStatusTestTags.LINE).assertDoesNotExist()
    }

    @Test
    fun anUnmatchedFailedCommandRendersOnItsOwn() = runComposeUiTest {
        setContent {
            MaterialTheme {
                RunStatusLine(
                    RuntimeLiveStatus(
                        commands = listOf(
                            CommandActivity(
                                "cmd-9",
                                "git status",
                                slash = false,
                                state = CommandState.Failed,
                                output = "fatal: not a repo",
                                preformatted = true,
                            ),
                        ),
                    ),
                )
            }
        }
        onNodeWithText("git status failed").assertExists()
        onAllNodesWithTag(RunStatusTestTags.COMMAND).fetchSemanticsNodes().let { assertEquals(1, it.size) }
        onNodeWithTag(RunStatusTestTags.COMMAND_OUTPUT).assertTextEquals("fatal: not a repo")
    }
}
