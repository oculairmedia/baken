package com.letta.mobile.ui.audit

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** One thing a user can act on in a captured screen, read from the merged semantics tree. */
internal data class UiAuditAction(
    val label: String,
    val role: String?,
    val testTag: String?,
    val boundsDp: Rect,
    val enabled: Boolean,
)

/** A visible piece of text (headings first), so the reviewer can spot labels the chrome repeats. */
internal data class UiAuditText(val text: String, val heading: Boolean, val boundsDp: Rect)

/** What the capture recorded for one route, state and viewport. */
internal data class UiAuditScreenRecord(
    val screen: UiAuditScreen,
    val viewport: UiAuditViewport,
    val png: String,
    val actions: List<UiAuditAction>,
    val texts: List<UiAuditText>,
) {
    val id: String get() = screenId(screen.route, screen.state, viewport.name)
}

internal fun screenId(route: String, state: String, viewport: String) = "$route/$state@$viewport"

/**
 * Reads the visible actions and text of [root] (merged tree): every node with a click or a role
 * that is on screen, labelled by its description or its text. Bounds are in dp, from the root.
 */
internal fun readSemantics(root: SemanticsNode, density: Float, viewport: Rect): Pair<List<UiAuditAction>, List<UiAuditText>> {
    val actions = mutableListOf<UiAuditAction>()
    val texts = mutableListOf<UiAuditText>()
    fun walk(node: SemanticsNode) {
        val bounds = node.boundsInRoot.let { Rect(it.left / density, it.top / density, it.right / density, it.bottom / density) }
        val visible = bounds.width > 0f && bounds.height > 0f && bounds.overlaps(viewport)
        val config = node.config
        val label = labelOf(node)
        val role = config.getOrNull(SemanticsProperties.Role)
        val clickable = config.getOrNull(SemanticsActions.OnClick) != null
        if (visible && (clickable || role != null) && label != null) {
            actions += UiAuditAction(
                label = label,
                role = role?.let(::roleName) ?: "Clickable",
                testTag = config.getOrNull(SemanticsProperties.TestTag),
                boundsDp = bounds,
                enabled = config.getOrNull(SemanticsProperties.Disabled) == null,
            )
        }
        val text = config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }?.trim()
        if (visible && !text.isNullOrEmpty() && !clickable) {
            texts += UiAuditText(text.take(MAX_TEXT), heading = config.getOrNull(SemanticsProperties.Heading) != null, boundsDp = bounds)
        }
        node.children.forEach(::walk)
    }
    walk(root)
    return actions to texts.sortedByDescending { it.heading }.take(MAX_TEXTS)
}

private fun labelOf(node: SemanticsNode): String? {
    val config = node.config
    val description = config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")
    val text = config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }
    val state = config.getOrNull(SemanticsProperties.StateDescription)
    return listOfNotNull(description, text, state).joinToString(" ").trim().take(MAX_TEXT).ifEmpty { null }
}

private fun roleName(role: Role): String = role.toString()

internal fun UiAuditScreenRecord.toJson(): JsonObject = buildJsonObject {
    put("id", id)
    put("route", screen.route)
    put("state", screen.state)
    put("viewport", viewport.name)
    put("widthDp", viewport.widthDp)
    put("heightDp", viewport.heightDp)
    put("png", png)
    put("purpose", screen.purpose)
    putJsonArray("actions") {
        actions.forEach { action ->
            addJsonObject {
                put("label", action.label)
                put("role", action.role)
                action.testTag?.let { put("testTag", it) }
                put("enabled", action.enabled)
                putJsonObject("bounds") { putBounds(action.boundsDp) }
            }
        }
    }
    putJsonArray("texts") {
        texts.forEach { text ->
            addJsonObject {
                put("text", text.text)
                put("heading", text.heading)
                putJsonObject("bounds") { putBounds(text.boundsDp) }
            }
        }
    }
}

internal fun manifestJson(records: List<UiAuditScreenRecord>, commit: String?): JsonObject = buildJsonObject {
    put("schemaVersion", MANIFEST_VERSION)
    commit?.let { put("commit", it) }
    put("viewports", buildJsonArray {
        UiAuditViewport.entries.forEach { viewport ->
            addJsonObject {
                put("name", viewport.name)
                put("widthDp", viewport.widthDp)
                put("heightDp", viewport.heightDp)
            }
        }
    })
    put("screens", JsonArray(records.sortedBy { it.id }.map { it.toJson() }))
}

private fun kotlinx.serialization.json.JsonObjectBuilder.putBounds(rect: Rect) {
    put("x", rect.left.roundDp())
    put("y", rect.top.roundDp())
    put("w", rect.width.roundDp())
    put("h", rect.height.roundDp())
}

private fun Float.roundDp(): Double = kotlin.math.round(this * 10.0) / 10.0

private const val MANIFEST_VERSION = 1
private const val MAX_TEXT = 160
private const val MAX_TEXTS = 120
