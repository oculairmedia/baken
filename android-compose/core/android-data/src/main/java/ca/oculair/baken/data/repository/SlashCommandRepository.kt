package ca.oculair.baken.data.repository

import ca.oculair.baken.data.backend.SessionRoute
import ca.oculair.baken.data.backend.RemoteRoute
import ca.oculair.baken.data.repository.api.ISettingsRepository
import ca.oculair.baken.data.transport.api.IChannelTransport
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android binding for [CachedSlashCommandRepository]: slash commands over an Iroh host.
 * letta-mobile-ckmub.4: the Letta REST source is gone, so the remote seam binds no route.
 */
@Singleton
class SlashCommandRepository @Inject constructor(
    settingsRepository: ISettingsRepository,
    channelTransport: IChannelTransport,
) : CachedSlashCommandRepository(
    remote = RemoteRoute.Absent(SessionRoute.SKILLS),
    irohSource = IrohAdminRpcSlashCommandSource(
        channelTransport = channelTransport,
        settingsRepository = settingsRepository,
        deviceId = "android-letta-mobile",
        clientVersion = "android-iroh-admin-rpc",
    ),
)
