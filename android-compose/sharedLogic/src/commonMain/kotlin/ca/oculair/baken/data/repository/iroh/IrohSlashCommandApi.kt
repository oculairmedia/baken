package ca.oculair.baken.data.repository.iroh

import ca.oculair.baken.data.commands.api.SlashCommandQuery
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.commands.AgentSlashCommand
import ca.oculair.baken.data.commands.SlashCommandsApi

class IrohSlashCommandApi(
    private val directory: IrohAdminRpcAgentDirectory,
) : SlashCommandsApi {
    override suspend fun listAgentSlashCommands(query: SlashCommandQuery): List<AgentSlashCommand> =
        directory.listAgentSlashCommands(AgentId(query.agentId))
}

/** Converts an advertised command to the repository row without losing its host metadata. */
fun AgentSlashCommand.toSlashCommand(): ca.oculair.baken.data.model.SlashCommand = ca.oculair.baken.data.model.SlashCommand(
    name = name, command = rawCommand, description = description, skillName = skillName, source = source, installed = installed,
)
