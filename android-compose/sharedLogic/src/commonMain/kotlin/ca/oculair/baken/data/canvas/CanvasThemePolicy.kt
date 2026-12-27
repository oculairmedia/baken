package ca.oculair.baken.data.canvas

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val THEME_KEY = "_followTheme"

/** Read the policy from the projected scene, before stripping sync metadata. */
fun JsonObject.followsCanvasTheme(): Boolean = this[THEME_KEY] == JsonPrimitive(true)

/** Policy initialisation has no Lamport stamp. A real colour register always takes precedence. */
internal fun String.withCreationPolicy(follow: Boolean): String {
    val scene = CanvasOpProjector.parseSceneOrNull(this) ?: return this
    if ("_bgLamport" in scene || scene.followsCanvasTheme() == follow) return this
    // Canonical: devices compare scenes as text, and they learn the policy before or after an edit.
    return CanvasOpProjector.canonicalScene(if (follow) scene + (THEME_KEY to JsonPrimitive(true)) else scene - THEME_KEY)
}

internal fun List<CanvasRelayEntry>.projectRelayScene(): String {
    val base = if (firstOrNull()?.followTheme == true) "".withCreationPolicy(true) else ""
    return CanvasOpProjector.project(base, map { it.op })
}

internal fun CanvasDocument.firstContent(ops: List<CanvasOp>): Boolean =
    sceneJson.isBlank() && ops.isNotEmpty() && ops.none { it.definesBackground() }

internal fun CanvasDocument.pendingCreation(scene: String, creation: String?, decision: Boolean?): String? = when {
    decision != null -> null
    creation != null -> creation
    else -> themeCreation?.takeUnless { CanvasOpProjector.parseSceneOrNull(scene)?.containsKey("_bgLamport") == true }
}

/** In-process peers have no host to decide. Snapshot recovery is never a new edit. */
internal fun CanvasDocument.receivedPolicy(op: CanvasOp, localPeer: Boolean): Boolean? =
    if (localPeer && !op.opId.startsWith("seed-") && firstContent(listOf(op))) true else null

/**
 * A blank document's first unsettled edit is already its creation intent. Read the journal
 * before rechecking the document: settlement can replace that evidence with the persisted id.
 */
internal suspend fun CanvasOpLog.creationFor(
    id: ca.oculair.baken.data.model.CanvasId,
    document: suspend () -> CanvasDocument?,
): String? {
    val before = document() ?: return null
    if (before.sceneJson.isNotBlank()) return before.themeCreation
    val writes = unsettled(id)
    val current = document() ?: return null
    return if (current.firstContent(writes)) writes.first().opId else current.themeCreation
}

internal suspend fun CanvasSyncTransport.deliverBoard(board: CanvasSession) {
    if (this is CanvasRelayClient) {
        deliverSession(board.canvasId, { board.opLog.creationFor(board.canvasId) { board.document.value } }) { op, actor, decision ->
            board.applyRelay(op, actor, decision)
        }
    } else {
        deliverVouchedTo(board.canvasId) { op, actor -> board.applyRemote(op, actor) }
    }
}

internal fun CanvasOp.definesBackground(): Boolean = when (this) {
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

/** Walk the submitted and validated trees together: validation has already filled in omitted white. */
internal fun resolveReplacementPolicies(scene: String, input: List<CanvasOp>, checked: List<CanvasOp>): List<CanvasOp> {
    var current = scene
    fun resolve(raw: CanvasOp, op: CanvasOp): CanvasOp = when {
        raw is CanvasOp.BatchOp && op is CanvasOp.BatchOp -> op.copy(ops = raw.ops.zip(op.ops, ::resolve))
        raw is CanvasOp.ReplaceSceneOp && op is CanvasOp.ReplaceSceneOp -> {
            current = replacementPolicy(current, raw.sceneJson, op.sceneJson)
            op.copy(sceneJson = current)
        }
        op is CanvasOp.SetBackgroundOp -> {
            current = CanvasOpProjector.emptySceneJson().withCreationPolicy(op.followTheme)
            op
        }
        else -> op
    }
    return input.zip(checked, ::resolve)
}
