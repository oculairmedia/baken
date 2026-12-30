package ca.oculair.baken.data.beads.wire.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Wire representation of the bd serve DependencyTreePage schema. */
@Serializable
internal data class DependencyTreePage(
    val items: List<TreeNode>,
    @SerialName("has_more")
    val hasMore: Boolean,
)
