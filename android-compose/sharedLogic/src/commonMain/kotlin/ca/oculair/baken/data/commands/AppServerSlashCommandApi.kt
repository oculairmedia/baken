package ca.oculair.baken.data.commands

import ca.oculair.baken.data.transport.appserver.AppServerClient

/** Native-client compatibility constructor; session graphs own the shared adapter. */
internal class AppServerSlashCommandApi(
    client: AppServerClient,
    supportedCommandsProvider: (suspend (String) -> List<String>)? = null,
    requestId: (String) -> String = { "cmd-$it" },
) : ca.oculair.baken.data.transport.appserver.AppServerSlashCommandApi(client, supportedCommandsProvider, requestId) {
    companion object {
        val DEFAULT_SUPPORTED_COMMANDS: List<String> = AppServerCommandDescriptions.DEFAULT_SUPPORTED_COMMANDS
    }
}

/** Shared listing contract retained for existing callers. */
typealias SlashCommandsApi = ca.oculair.baken.data.commands.api.SlashCommandsApi
/** A command advertised by the host. */
typealias AgentSlashCommand = ca.oculair.baken.data.commands.api.AgentSlashCommand
/** Descriptions for advertised command names. */
internal typealias AppServerCommandDescriptions = ca.oculair.baken.data.commands.api.AppServerCommandDescriptions

internal typealias SlashCommandsResponse = ca.oculair.baken.data.commands.api.SlashCommandsResponse
