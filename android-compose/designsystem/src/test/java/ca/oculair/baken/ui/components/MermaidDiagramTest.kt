package ca.oculair.baken.ui.components

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MermaidDiagramTest {
    @get:Rule val compose = createComposeRule()
    private val source = "graph TD; A-->B"

    private fun show(result: MermaidNativeRenderResult) {
        mockkObject(MermaidNativeBridge)
        every { MermaidNativeBridge.renderToSvg(source, any(), any()) } returns result
        compose.setContent { MermaidDiagram(source) }
    }

    @After
    fun restoreBridge() = unmockkObject(MermaidNativeBridge)

    @Test
    fun renderedDiagramOffersCopy() {
        show(MermaidNativeRenderResult.Rendered("<svg xmlns='http://www.w3.org/2000/svg' width='10' height='10'/>"))
        compose.onNodeWithContentDescription("Copy diagram source").assertExists()
        compose.onNodeWithText(source).assertDoesNotExist()
    }

    @Test
    fun failedDiagramShowsReasonAndSource() {
        show(MermaidNativeRenderResult.Failed("bad graph"))
        compose.onNodeWithText("Mermaid render failed: bad graph").assertExists()
        compose.onNodeWithText(source).assertExists()
    }

    @Test
    fun missingRendererShowsSource() {
        show(MermaidNativeRenderResult.Unavailable)
        compose.onNodeWithText("Mermaid render failed: Native Mermaid renderer not available").assertExists()
        compose.onNodeWithText(source).assertExists()
    }
}
