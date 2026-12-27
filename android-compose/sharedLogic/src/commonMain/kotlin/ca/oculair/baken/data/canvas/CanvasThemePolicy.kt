package ca.oculair.baken.data.canvas

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val THEME_KEY = "_followTheme"

/** Read the policy from the projected scene, before stripping sync metadata. */
fun JsonObject.followsCanvasTheme(): Boolean = this[THEME_KEY] == JsonPrimitive(true)

/** Only writers initialise the policy. Replaying an old log must never opt it in. */
internal fun firstCanvasWrite(scene: String, ops: List<CanvasOp>): List<CanvasOp> {
    val first = ops.firstOrNull() ?: return ops
    if (scene.isNotBlank()) return ops
    if (ops.any { it.definesBackground() }) return ops
    val policy = CanvasOp.SetBackgroundOp(
        opId = "theme:${first.opId}",
        actorId = first.actorId,
        lamport = first.lamport,
        colorHex = CanvasSceneSchema.DEFAULT_BG_COLOR,
        followTheme = true,
    )
    // One log entry and acknowledgement, including when canvas_compose already made a batch.
    val batch = when (first) {
        is CanvasOp.BatchOp -> first.copy(ops = listOf(policy) + first.ops)
        else -> CanvasOp.BatchOp(first.opId, first.actorId, first.lamport, listOf(policy, first))
    }
    return listOf(batch) + ops.drop(1)
}

private fun CanvasOp.definesBackground(): Boolean = when (this) {
    is CanvasOp.SetBackgroundOp, is CanvasOp.ReplaceSceneOp -> true
    is CanvasOp.BatchOp -> ops.any { it.definesBackground() }
    else -> false
}

/** Validation fills in white, so consult the submitted drawing before losing the omission. */
internal fun replacementPolicy(current: String, submitted: String, checked: String): String {
    val incoming = CanvasOpProjector.parseSceneOrNull(submitted) ?: return checked
    val previous = CanvasOpProjector.parseSceneOrNull(current)
    val follows = current.isBlank() || previous?.followsCanvasTheme() == true
    val root = CanvasOpProjector.parseSceneOrNull(checked) ?: return checked
    val updated = if (follows && "bgColor" !in incoming) root + (THEME_KEY to JsonPrimitive(true)) else root - THEME_KEY
    return if (updated == root) checked else CanvasOpProjector.encodeScene(JsonObject(updated))
}
