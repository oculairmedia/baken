@file:OptIn(ExperimentalTestApi::class)

package ca.oculair.baken.ui.a2ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import ca.oculair.baken.data.a2ui.A2uiProtocolJson
import ca.oculair.baken.data.a2ui.A2uiSurfaceManager
import ca.oculair.baken.data.a2ui.decodeA2uiMessages
import ca.oculair.baken.data.model.A2uiSurfaceId
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class A2uiNestedWidgetsTest {
    @Test
    fun tabsAndAccordionRenderOnlyExpandedChildrenAndDetectAncestorCycle() = runComposeUiTest {
        val manager = surface(
            """
            {"id":"root","component":"Tabs","items":[
              {"key":"home","label":"Home","child":"home"},
              {"key":"faq","label":"FAQ","child":"faq"}]},
            {"id":"home","component":"Text","text":"Home body"},
            {"id":"faq","component":"Accordion","items":[
              {"key":"detail","title":"Details","child":"detail"},
              {"key":"loop","title":"Loop","child":"root"}]},
            {"id":"detail","component":"Text","text":"Nested answer"}
            """,
        )
        setContent { A2uiRenderer(A2uiSurfaceId("s"), manager) }
        onNodeWithText("Home body").assertExists()
        onNodeWithText("FAQ").performClick()
        onNodeWithText("Home body").assertDoesNotExist()
        onNodeWithText("Nested answer").assertDoesNotExist()
        onNodeWithText("Details").performClick()
        onNodeWithText("Nested answer").assertExists()
        onNodeWithText("Loop").performClick()
        onNodeWithTag(A2uiTestTags.MISSING_COMPONENT, useUnmergedTree = true).assertExists()
    }

    @Test
    fun listTemplatesKeepItemScopeAcrossCardAndRow() = runComposeUiTest {
        val manager = surface(
            """
            {"id":"root","component":"ListView","items":"/items","itemTemplate":"card"},
            {"id":"card","component":"Card","child":"row"},
            {"id":"row","component":"Row","children":["title","button"]},
            {"id":"title","component":"Text","text":{"path":"title"}},
            {"id":"button","component":"Button","label":{"path":"label"},
             "action":{"name":"open","context":[{"key":"title","value":{"path":"title"}}]}}
            """,
        )
        val actions = mutableListOf<A2uiAction>()
        setContent { A2uiRenderer(A2uiSurfaceId("s"), manager, onAction = { actions += it }) }
        onNodeWithText("Alpha").assertExists()
        onNodeWithText("Beta").assertExists()
        onNodeWithText("Second").performClick()
        runOnIdle {
            assertEquals("open", actions.single().name)
            assertEquals(JsonPrimitive("Beta"), actions.single().context["title"])
        }
    }

    @Test
    fun listAliasRendersInlineFormAndChoiceUpdatesButtonContext() = runComposeUiTest {
        val manager = surface(
            """
            {"id":"root","component":"List","children":["pick","send"]},
            {"id":"pick","component":"ChoicePicker","value":{"path":"/choice"},
             "options":[{"label":"Clean","value":"clean"},{"label":"Slow","value":"slow"}]},
            {"id":"send","component":"Button","label":"Send",
             "action":{"name":"send","context":[{"key":"choice","value":{"path":"/choice"}}]}}
            """,
        )
        val actions = mutableListOf<A2uiAction>()
        setContent { A2uiRenderer(A2uiSurfaceId("s"), manager, onAction = { actions += it }) }
        onNodeWithText("Clean").performClick()
        onNodeWithText("Send").performClick()
        runOnIdle { assertEquals(JsonPrimitive("clean"), actions.single().context["choice"]) }
    }

    private fun surface(components: String): A2uiSurfaceManager {
        val json = A2uiProtocolJson.Default
        val messages = json.parseToJsonElement(
            """[
              {"version":"v0.9","createSurface":{"surfaceId":"s","catalogId":"basic"}},
              {"version":"v0.9","updateComponents":{"surfaceId":"s","root":"root","components":[$components]}},
              {"version":"v0.9","updateDataModel":{"surfaceId":"s","path":"/items","value":[
                {"title":"Alpha","label":"First"},{"title":"Beta","label":"Second"}]}}
            ]""",
        )
        return A2uiSurfaceManager().apply { applyMessages(decodeA2uiMessages(json, messages)) }
    }
}
