package ca.oculair.baken.ui.a2ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.a2ui.A2uiComponent
import ca.oculair.baken.ui.components.foundation.LettaCard
import ca.oculair.baken.ui.theme.LettaDimens
import kotlinx.serialization.json.JsonArray

@Composable
internal fun A2uiRenderContext.A2uiColumn(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    val children = component.children
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(component.spacing()),
    ) {
        A2uiChildren(children)
    }
}

@Composable
internal fun A2uiRenderContext.A2uiRow(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    val children = component.children
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = component.horizontalArrangement(),
        verticalAlignment = component.verticalAlignment(),
    ) {
        A2uiChildren(children, if (component.weightRowChildren()) Modifier.weight(1f) else Modifier)
    }
}

@Composable
private fun A2uiRenderContext.A2uiChildren(children: List<String>, modifier: Modifier = Modifier) {
    if (children.isEmpty()) {
        A2uiSkeletonLine(modifier = Modifier.testTag(A2uiTestTags.MISSING_COMPONENT))
    }
    A2uiCappedForEach(children) { childId -> A2uiChild(childId, modifier) }
}

@Composable
internal fun A2uiRenderContext.A2uiListView(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    val template = component.listTemplate
    if (template == null) {
        val children = component.children
        if (children.isEmpty()) {
            A2uiSkeletonLine(modifier = modifier.testTag(A2uiTestTags.MISSING_COMPONENT))
            return
        }
        Column(
            modifier = modifier
                .fillMaxWidth()
                .testTag(A2uiTestTags.LIST_VIEW),
            verticalArrangement = Arrangement.spacedBy(component.spacing()),
        ) {
            A2uiChildren(children)
        }
        return
    }

    val itemsPath = renderScope.resolvePath(template.itemsPath)
    val itemsValue by surface.dataModel.observe(itemsPath)
    val items = itemsValue as? JsonArray
    val templateComponent = surface.components[template.itemTemplateComponentId]
    if (items == null || templateComponent == null) {
        A2uiSkeletonLine(modifier = modifier.testTag(A2uiTestTags.MISSING_COMPONENT))
        return
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag(A2uiTestTags.LIST_VIEW),
        verticalArrangement = Arrangement.spacedBy(component.spacing()),
    ) {
        A2uiCappedForEachIndexed(items) { index, item ->
            val itemScope = A2uiRenderScope(basePath = itemsPath.appendJsonPointerSegment(index.toString()))
            val itemKey = item.resolveItemKey(template.itemKeyPath) ?: index.toString()
            key(component.id, itemKey, index) {
                copy(renderScope = itemScope).A2uiComponentNode(templateComponent)
            }
        }
    }
}

@Composable
internal fun A2uiRenderContext.A2uiModal(
    component: A2uiComponent,
) {
    val visibleText = resolveBindingText(
        component.raw["visible"] ?: component.raw["isVisible"] ?: component.raw["open"],
        surface,
        renderScope,
    )
    val visible = visibleText?.toBooleanStrictOrNull()
        ?: component.raw.booleanValue("visible", "isVisible", "open")
        ?: false
    var dismissed by remember(component.id) { mutableStateOf(false) }
    if (!visible || dismissed) return

    val child = component.child ?: component.children.firstOrNull()
    AlertDialog(
        onDismissRequest = { dismissed = true },
        modifier = Modifier.testTag(A2uiTestTags.MODAL),
        title = resolveBindingText(component.raw["title"], surface, renderScope)?.let { title ->
            { Text(title) }
        },
        text = {
            A2uiChild(child)
        },
        confirmButton = {
            TextButton(onClick = { dismissed = true }) {
                Text("Close")
            }
        },
    )
}

@Composable
internal fun A2uiRenderContext.A2uiCard(
    component: A2uiComponent,
    modifier: Modifier = Modifier,
) {
    LettaCard(modifier = modifier.fillMaxWidth()) {
        val child = component.child ?: component.children.firstOrNull()
        Box(modifier = Modifier.padding(LettaDimens.Space.lg)) {
            A2uiChild(child)
        }
    }
}

@Composable
internal fun A2uiRenderContext.A2uiChild(child: String?, modifier: Modifier = Modifier) {
    val childComponent = child?.let { surface.components[it] }
    if (childComponent == null) {
        A2uiSkeletonLine(modifier = Modifier.testTag(A2uiTestTags.MISSING_COMPONENT))
        return
    }
    A2uiComponentNode(childComponent, modifier)
}
