package ca.oculair.baken.data.node.core.device

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal enum class JournalPhase {
    @SerialName("EMPTY")
    EMPTY,
    @SerialName("OFFERED")
    OFFERED,
    @SerialName("PAIRED")
    PAIRED,
    @SerialName("PINNED")
    PINNED,
    @SerialName("ADDED")
    ADDED,
    @SerialName("COMMITTED")
    COMMITTED,
    @SerialName("LEGACY")
    LEGACY,
    @SerialName("DRAINING")
    DRAINING,
    @SerialName("CANCEL_ADD")
    CANCEL_ADD,
    @SerialName("RETIRING")
    RETIRING,
    @SerialName("REVOKE")
    REVOKE,
    @SerialName("RETIRED")
    RETIRED,
}
