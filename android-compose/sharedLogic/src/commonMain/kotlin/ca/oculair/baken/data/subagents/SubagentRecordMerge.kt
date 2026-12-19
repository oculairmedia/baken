package ca.oculair.baken.data.subagents

internal fun newerActivity(
    current: ca.oculair.baken.data.model.SubagentActivitySnapshot?,
    incoming: ca.oculair.baken.data.model.SubagentActivitySnapshot?,
    currentGeneration: Long,
    incomingGeneration: Long,
): ca.oculair.baken.data.model.SubagentActivitySnapshot? {
    if (incoming == null) return current
    if (current == null) return incoming
    val currentAt = current.updatedAt
    val incomingAt = incoming.updatedAt
    return when {
        currentAt == null && incomingAt == null ->
            if (incomingGeneration >= currentGeneration) incoming else current
        currentAt == null -> incoming
        incomingAt == null -> current
        incomingAt >= currentAt -> incoming
        else -> current
    }
}
