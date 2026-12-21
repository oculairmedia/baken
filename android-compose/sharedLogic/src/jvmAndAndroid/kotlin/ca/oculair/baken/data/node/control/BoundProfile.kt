package ca.oculair.baken.data.node.control

import ca.oculair.baken.data.node.control.profile.isValidProfileId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Public fields only. Never serialize a runtime binding or a catalog entry. */
@Serializable
internal data class BoundProfile(
    val id: String,
    @SerialName("display_name") val displayName: String,
    val bound: Boolean,
) {
    init {
        require(bound && isValidProfileId(id))
        require(displayName == label(id, displayName))
    }

    companion object {
        private val display = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N} ()_-]{0,63}")
        private val secret = Regex("(?i)(sk-|pk-|bearer |api[_ -]?key|token |[a-z0-9_-]{24,})")

        fun label(id: String, name: String?): String = name?.trim()
            ?.takeIf { display.matches(it) && !secret.containsMatchIn(it) } ?: id
    }
}
