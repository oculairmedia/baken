package ca.oculair.baken.desktop.workspace

import ca.oculair.baken.data.secrets.AgentSecretsSource
import ca.oculair.baken.data.secrets.AppServerAgentSecretsSource

/** letta-mobile-bzvro.25: the secrets vault's source on the desktop's direct App Server session. */
internal fun DesktopWorkspaceSources.secrets(): AgentSecretsSource =
    AppServerAgentSecretsSource(client = ::client, requestId = ::requestId)
