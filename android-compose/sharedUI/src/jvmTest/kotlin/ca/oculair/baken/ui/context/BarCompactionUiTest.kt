@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.context

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.data.compaction.CompactionController
import ca.oculair.baken.data.compaction.CompactionOutcome
import ca.oculair.baken.data.compaction.CompactionRepository
import ca.oculair.baken.data.compaction.CompactionRequest
import ca.oculair.baken.data.compaction.ConversationCompactResult
import ca.oculair.baken.data.context.ContextWindowUsage
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.ui.chat.surface.composer.contextWarning
import ca.oculair.baken.ui.components.attached.LettaAttachedStatusFrame
import kotlinx.coroutines.test.runTest
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BarCompactionUiTest {
    private val request = CompactionRequest(AgentId("agent-test"), null)
    private val repository = object : CompactionRepository {
        override suspend fun compact(request: CompactionRequest): CompactionOutcome = error("unexpected request")
    }
    private val deps = AgentContextCardDeps(null, null, CompactionController(repository))
    private val usage = ContextWindowUsage.total(90, 100)

    @Test
    fun dismissDoesNotCompact() = runDesktopComposeUiTest(width = 360, height = 200) {
        val state = BarCompaction(deps, request)
        setContent {
            CompositionLocalProvider(LocalCompaction provides state) {
                val status = contextWarning(usage, request.agentId.value)
                LettaAttachedStatusFrame(listOfNotNull(status), RectangleShape, animateSize = false) {}
            }
        }
        val close = onNodeWithContentDescription("Dismiss")
        val compact = onNodeWithText("Compact")
        assertTrue(compact.fetchSemanticsNode().boundsInRoot.right <= close.fetchSemanticsNode().boundsInRoot.left)
        close.performClick()
        waitForIdle()
        assertFalse(state.waiting)
        compact.assertDoesNotExist()
    }

    @Test
    fun pictures() = runTest {
        val result = ConversationCompactResult("test", contextTokensAfter = 25)
        val outcomes = listOf(
            CompactionOutcome.Compacted(result), CompactionOutcome.Compacted(result.copy(contextTokensAfter = null)),
            CompactionOutcome.AlreadyCompact(result), CompactionOutcome.Pending, CompactionOutcome.Busy,
            CompactionOutcome.Unsupported, CompactionOutcome.Failed("Connection lost"),
        )
        val rows = outcomes.map { outcome ->
            BarCompaction(deps, request).apply { tap(); runIfReady(false) { outcome } }
        }
        val running = BarCompaction(deps, request)
        running.tap()
        running.runIfReady(false) {
            val states = listOf(BarCompaction(deps, request), BarCompaction(deps, request).apply { tap() }, running) + rows
            for (width in listOf(360, 1200)) for (dark in listOf(false, true)) render(states, width, dark)
            CompactionOutcome.Pending
        }
        assertFalse(running.running)
    }

    private fun render(states: List<BarCompaction>, width: Int, dark: Boolean) =
        runDesktopComposeUiTest(width = width, height = 1000) {
            setContent {
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    Column(Modifier.width(width.dp).testTag("states")) {
                        states.forEach { state ->
                            CompositionLocalProvider(LocalCompaction provides state) {
                                val status = requireNotNull(contextWarning(usage, request.agentId.value))
                                LettaAttachedStatusFrame(listOf(status), RectangleShape, animateSize = false) {}
                            }
                        }
                    }
                }
            }
            onAllNodesWithContentDescription("Dismiss").assertCountEquals(states.count { !it.running })
            val image = onNodeWithTag("states").captureToImage().toAwtImage()
            val output = File("build/reports/context-bar-look/$width-$dark.png")
            output.parentFile.mkdirs()
            check(ImageIO.write(image, "png", output))
        }
}
