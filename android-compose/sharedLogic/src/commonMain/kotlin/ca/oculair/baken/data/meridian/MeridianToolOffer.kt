package ca.oculair.baken.data.meridian

import ca.oculair.baken.data.controller.extras.CustomIrohMessagingTool
import ca.oculair.baken.data.controller.extras.ExternalTool
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.extras.ToolAudience
import ca.oculair.baken.data.controller.extras.ToolOffer

/**
 * The [ToolOffer] behind `agent-tools-mode`, per agent:
 * - [AgentToolsMode.NATIVE]: every tool, byte-identical to [ToolOffer.Native];
 * - [AgentToolsMode.CLI]: the mailbox only, so a notification can be answered without a shell token;
 * - [AgentToolsMode.META]: the `meridian` meta-tool in their place.
 *
 * The meta-tool routes through a [MeridianCommandRouter] on the same registry, so every tool stays
 * reachable whichever the agent is offered.
 */
internal class MeridianToolOffer(
    private val modes: AgentToolsModes,
    private val router: MeridianCommandRouter,
) : ToolOffer {
    private val metaTool = MeridianMetaTool { router }

    override val extraTools: List<ExternalTool> = listOf(metaTool)

    override fun offered(invocable: List<ExternalTool>, audience: ToolAudience): List<ExternalTool> =
        when (modes.modeFor(audience.agentId)) {
            AgentToolsMode.NATIVE -> invocable
            AgentToolsMode.CLI -> invocable.filterIsInstance<CustomIrohMessagingTool>()
            AgentToolsMode.META -> if (invocable.isEmpty()) emptyList() else listOf(metaTool)
        }

    companion object {
        /** The offer for a registry being built: `ExternalToolRegistry(..., offer = MeridianToolOffer.of(modes))`. */
        fun of(
            modes: AgentToolsModes,
            limits: MeridianLimits = MeridianLimits(),
            rateLimiter: MeridianRateLimiter = MeridianRateLimiter.Unlimited,
        ): (ExternalToolRegistry) -> ToolOffer = { registry ->
            MeridianToolOffer(modes, MeridianCommandRouter(registry, limits, rateLimiter))
        }
    }
}
