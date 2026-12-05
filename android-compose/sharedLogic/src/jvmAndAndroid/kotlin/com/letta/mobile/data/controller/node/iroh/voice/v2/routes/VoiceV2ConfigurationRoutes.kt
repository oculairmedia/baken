package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.AdminRpcRoutes
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.adminError
import com.letta.mobile.data.controller.node.iroh.voice.v2.settings.DirectoryWakeCatalog
import com.letta.mobile.data.controller.node.iroh.voice.voiceWire
import com.letta.mobile.data.controller.node.iroh.voice.v2.settings.VoiceV2SettingsStore
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Settings
import com.letta.mobile.data.voice.host.v2.HostVoiceV2SettingsWrite
import com.letta.mobile.data.voice.host.v2.WakeCatalog
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import java.nio.file.Path
import kotlinx.serialization.SerializationException

/** `voice.v2.settings.get`, `voice.v2.settings.set` and `voice.v2.wake.catalog` over the host's settings file and wake directory. */
internal class VoiceV2ConfigurationRoutes(directory: Path) : AdminRpcRoutes {
    private val catalog = DirectoryWakeCatalog(directory.resolve("wakeword"))
    private val store = VoiceV2SettingsStore(
        directory.resolve("voice-v2-settings.json"),
        catalog,
    )

    internal suspend fun settings() = store.get()

    override fun register(router: AdminRpcRouter) {
        router.registerStreamed(WakeAssetHandler(catalog)) { _, context ->
            context.requireVoiceCapability(IrohPeerCapabilities.CHAT_READ)
            adminError("voice.invalid_request")
        }
        router.registerScoped(HostVoiceV2Wire.SETTINGS_GET) { _, context ->
            context.requireVoiceCapability(IrohPeerCapabilities.CHAT_READ)
            val settings = store.get()
            val agents = context.authorizedAgentIds
            val visible = if (agents == null) settings else settings.copy(
                primaryAgentId = settings.primaryAgentId?.takeIf { it.value in agents },
                wakeAssignments = settings.wakeAssignments.filter { it.agentId.value in agents },
            )
            voiceWire(HostVoiceV2Settings.serializer(), visible)
        }
        router.registerScoped(HostVoiceV2Wire.SETTINGS_SET) { params, context ->
            context.requireVoiceCapability(IrohPeerCapabilities.ADMIN_FULL)
            if (context.authorizedAgentIds != null) adminError("forbidden")
            val request = try {
                LettaJson.wire.decodeFromJsonElement(HostVoiceV2SettingsWrite.serializer(), params ?: adminError("voice.invalid_request"))
            } catch (_: SerializationException) {
                adminError("voice.invalid_request")
            }
            voiceWire(HostVoiceV2Settings.serializer(), store.set(request))
        }
        router.registerScoped(HostVoiceV2Wire.WAKE_CATALOG) { _, context ->
            context.requireVoiceCapability(IrohPeerCapabilities.CHAT_READ)
            voiceWire(WakeCatalog.serializer(), store.catalog())
        }
    }

    private fun AdminRpcRequestContext.requireVoiceCapability(capability: String) {
        if (!authenticated || capability !in grantedCapabilities) adminError("forbidden")
    }
}
