package ca.oculair.baken.data.node.control.remote

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.MISSING_PROFILES_CODE
import ca.oculair.baken.data.node.control.MoveTargetsResponse
import ca.oculair.baken.data.node.control.confirmsHolder
import ca.oculair.baken.data.node.control.profile.AgentProfileActions
import ca.oculair.baken.data.node.control.profile.AgentProfileContext
import ca.oculair.baken.data.node.control.profile.ModelProfileOption
import ca.oculair.baken.data.node.control.profile.ProfileSelection
import ca.oculair.baken.data.node.control.profile.isValidProfileId
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.util.runCatchingCancellable

/** One explicit profile choice for one picker, never carried across agents or authenticated dials. */
internal class PairedProfiles(
    private val route: PairedRoute,
    private val selected: AgentId,
    private val offer: () -> MoveTargetsResponse?,
) : AgentProfileActions {
    private class Prompt(val target: CoreNodeId, val offered: MoveTargetsResponse, val context: AgentProfileContext)

    private var prompt: Prompt? = null
    override val canCreate: Boolean get() = false

    override suspend fun loadContext(agent: AgentId, target: CoreNodeId): Result<AgentProfileContext> = guarded {
        prompt = null
        check(agent == selected)
        val offered = checkNotNull(offer())
        val host = currentHost(target, offered)
        val context = AgentProfileContext(agent, host.currentModel(agent), host.options())
        prompt = Prompt(target, offered, context)
        context
    }

    override suspend fun applyProfile(agent: AgentId, selection: ProfileSelection): Result<String> = guarded {
        check(agent == selected && selection is ProfileSelection.Existing)
        val choice = checkNotNull(prompt)
        val option = choice.context.profiles.single { it.id == selection.profileId }
        val handle = option.qualifiedHandle
        val host = currentHost(choice.target, choice.offered)
        check(option in host.options())
        check(host.currentModel(agent) == choice.context.currentHandle)
        check(prompt === choice && offer() == choice.offered)
        host.assign(agent, handle)
        check(host.currentModel(agent) == handle)
        handle
    }

    private suspend fun currentHost(target: CoreNodeId, offered: MoveTargetsResponse): PairedHost {
        val host = route.host()
        check(host.placement(selected).confirmsHolder(selected, offered.epoch))
        val fresh = host.targets(selected, offered.epoch)
        check(fresh.heads == offered.heads)
        val row = fresh.targets.single { it.nodeId == target.hex }
        check(row.online && row.check?.reason == MISSING_PROFILES_CODE)
        return host
    }

    private suspend fun PairedHost.options(): List<ModelProfileOption> {
        val bound = boundProfiles()
        return models.asSequence()
            .filter { it.startsWith("profile/") }
            .map { it.removePrefix("profile/") }
            .filter(::isValidProfileId)
            .distinct()
            .filter { bound == null || it in bound }
            .map { ModelProfileOption(it, bound?.getValue(it) ?: it, null, boundOnHost = bound != null) }
            .toList()
    }

    private suspend fun <T> guarded(block: suspend () -> T): Result<T> = runCatchingCancellable { block() }
        .recoverCatching { throw IllegalStateException("Could not verify this profile on the current host. Reopen the picker.") }
}
