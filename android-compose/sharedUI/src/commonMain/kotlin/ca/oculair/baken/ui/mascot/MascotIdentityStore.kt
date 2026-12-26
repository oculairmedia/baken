package ca.oculair.baken.ui.mascot

import ca.oculair.baken.avatar.core.model.MascotIdentity
import ca.oculair.baken.data.model.Agent
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Where an agent's chosen [MascotIdentity] lives. The identity is part of the agent, not of the
 * device: it is written into the agent's metadata under [MASCOT_IDENTITY_METADATA_KEY] (encoded
 * with `MascotIdentity.encode`), so a choice made on one client is the choice every other client
 * shows. The per-device setting keyed by [mascotIdentitySettingsKey] is a cache and the pre-metadata
 * legacy store: read when the agent carries no identity, written alongside so an offline client
 * still shows the last choice.
 */
const val MASCOT_IDENTITY_METADATA_KEY: String = "letta_mobile.avatar_style"

/** The device-local settings key for [agentId]'s identity (cache / legacy). */
internal fun mascotIdentitySettingsKey(agentId: String): String = "agent.$agentId.avatar_style"

/** The identity stored on the agent, or null when it carries none. */
fun Agent.mascotIdentity(): MascotIdentity? =
    MascotIdentity.decode(metadata[MASCOT_IDENTITY_METADATA_KEY]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() })

/** A chosen identity: the agent's own first, then the device's cached / legacy [localValue]; null when none was ever chosen. */
fun chosenMascotIdentity(agent: Agent?, localValue: String?): MascotIdentity? =
    agent?.mascotIdentity() ?: MascotIdentity.decode(localValue)

/**
 * The identity [agentId] draws with: a chosen one when there is one (see [chosenMascotIdentity]),
 * else the identity generated from the id itself, so every agent has a mascot and every client
 * draws the same one.
 */
internal fun resolveMascotIdentity(agentId: String, agent: Agent?, localValue: String?): MascotIdentity =
    chosenMascotIdentity(agent, localValue) ?: MascotIdentity.seeded(agentId)

/**
 * Every id in [agentIds] plus every [roster] agent's id, each with the identity it draws with
 * ([resolveMascotIdentity]): the roster's metadata first, then this device's cache in [settings].
 */
fun resolveMascotIdentities(
    agentIds: List<String>,
    roster: List<Agent>,
    settings: ca.oculair.baken.data.storage.SecureSettingsStore,
): Map<String, MascotIdentity> {
    val rosterById = roster.associateBy { it.id.value }
    return (agentIds + rosterById.keys).distinct().associateWith { id ->
        resolveMascotIdentity(id, rosterById[id], settings.getString(mascotIdentitySettingsKey(id)))
    }
}

/** [existing] metadata with this identity written in - the whole map, since an agent PATCH replaces it. */
internal fun MascotIdentity.withinAgentMetadata(existing: Map<String, JsonElement>?): Map<String, JsonElement> =
    existing.orEmpty() + (MASCOT_IDENTITY_METADATA_KEY to JsonPrimitive(encode()))
