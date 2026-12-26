@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package ca.oculair.baken.ui.shell.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

class SidebarPageMeasureTest {
    @Test
    fun pageMeasuresOncePerSidebarToggle() = runComposeUiTest {
        val visible = mutableStateOf(false)
        val widths = mutableListOf<Int>()
        setContent {
            Row(Modifier.size(300.dp)) {
                ShellCollapsibleSidebar(visible.value, reducedMotion = false) {
                    Box(Modifier.size(100.dp))
                }
                Box(Modifier.weight(1f).layout { measurable, constraints ->
                    widths.add(constraints.maxWidth)
                    val child = measurable.measure(constraints)
                    layout(child.width, child.height) { child.placeRelative(0, 0) }
                })
            }
        }
        val full = runOnIdle {
            val initial = widths.last()
            widths.clear()
            visible.value = true
            initial
        }
        val opening = runOnIdle {
            val measured = widths.toList()
            widths.clear()
            visible.value = false
            measured
        }
        val closing = runOnIdle { widths.toList() }
        assertEquals(listOf(1, 1), listOf(opening.size, closing.size), "open=$opening close=$closing")
        assertEquals(full, closing.single())
        assertEquals(with(density) { 100.dp.roundToPx() }, full - opening.single())
    }
}
