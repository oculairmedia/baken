package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.surface.RecordingChatActions
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarPlacement
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarSurface
import ca.oculair.baken.ui.theme.SharedMaterialTheme
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@OptIn(ExperimentalTestApi::class)
class ChatBarScrollDrawUiTest {
    @Test
    fun scrollingBehindBarDoesNotRecomposeItsContent() = runDesktopComposeUiTest(width = 480, height = 520) {
        val list = LazyListState()
        val listDraws = AtomicInteger()
        val barDraws = AtomicInteger()
        val barCompositions = AtomicInteger()
        lateinit var scope: CoroutineScope
        val inputs = ComposerInputs(ChatComposerUiState(), RecordingChatActions())
        val surface = BarSurface(BarPlacement.Floating)
        val model = ComposerModel(
            inputs.composer, inputs.uiState, inputs.actions, inputs.capabilities, inputs.host, inputs.platform,
            surface, inputs.onIntent, ComposerDecisions.of(inputs.composer, inputs.uiState),
        )
        setContent {
            scope = rememberCoroutineScope()
            SharedMaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(Modifier.fillMaxSize().drawWithContent {
                        listDraws.incrementAndGet()
                        drawContent()
                    }, state = list) {
                        items(100) { Text("Message $it", Modifier.fillMaxWidth().height(44.dp)) }
                    }
                    Box(Modifier.align(Alignment.BottomCenter)) {
                        TouchBarSurface(model, surface) {
                            SideEffect { barCompositions.incrementAndGet() }
                            Box(Modifier.height(24.dp).drawWithContent {
                                barDraws.incrementAndGet()
                                drawContent()
                            }) { Text("Composer") }
                        }
                    }
                }
            }
        }
        waitForIdle()
        assertTrue(barCompositions.get() > 0 && barDraws.get() > 0, "The bar probes must be active")
        val startListDraws = listDraws.get()
        val startBarDraws = barDraws.get()
        val startCompositions = barCompositions.get()
        val stroke = runOnIdle { scope.launch { list.animateScrollBy(960f) } }
        waitUntil { stroke.isCompleted }
        waitForIdle()
        val draws = listDraws.get() - startListDraws
        val bar = barDraws.get() - startBarDraws
        val compositions = barCompositions.get() - startCompositions
        val counts = "scroll list draws=$draws, bar content draws=$bar, bar content compositions=$compositions"
        println(counts)
        assertTrue(list.firstVisibleItemIndex > 0 && draws > 0, counts)
        assertEquals(0, compositions, counts)
    }
}
