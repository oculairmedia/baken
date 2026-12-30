package ca.oculair.baken.data.plugin.app

import ca.oculair.baken.data.plugin.InstalledPlugin
import kotlinx.serialization.Serializable

@Serializable
data class AppChange(
    val action: String,
    val agent: String,
    val timeMs: Long,
    val sha256: String,
    val permissions: List<String>,
)

@Serializable
internal data class AppHistory(
    val owner: String,
    val revision: Int,
    val previous: InstalledPlugin?,
    val changes: List<AppChange>,
    val requiresConsent: Boolean = false,
)
