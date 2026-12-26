package ca.oculair.baken.data.beads.wire.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve ReadyPage schema. */
@Serializable
internal data class ReadyPage(
    val items: List<IssueWithCounts>,
    @SerialName("has_more")
    val hasMore: Boolean,
)
