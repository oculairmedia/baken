package ca.oculair.baken.data.canvas

import ca.oculair.baken.data.document.PrincipalAcl
import ca.oculair.baken.data.document.UnauthorizedDocumentMutationException
import ca.oculair.baken.data.model.CanvasActorId
import ca.oculair.baken.data.model.CanvasId

/**
 * Access Control List for a collaborative [CanvasDocument]: the shared-document
 * [PrincipalAcl] (P7), which began as this class. Same fields, same serial form.
 */
typealias CanvasAcl = PrincipalAcl

/**
 * Thrown when an actor attempts an unauthorized mutation on a [CanvasSession].
 */
internal class UnauthorizedCanvasMutationException(
    actorId: CanvasActorId?,
    val canvasId: CanvasId,
    message: String = "Actor '${actorId ?: "anonymous"}' is not authorized to mutate canvas '$canvasId'",
) : UnauthorizedDocumentMutationException(actorId?.value, canvasId.value, message)
