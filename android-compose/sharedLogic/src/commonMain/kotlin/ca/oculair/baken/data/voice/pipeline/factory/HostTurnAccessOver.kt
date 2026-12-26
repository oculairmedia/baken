package ca.oculair.baken.data.voice.pipeline.factory

import ca.oculair.baken.data.voice.host.client.HostVoiceLink
import ca.oculair.baken.data.voice.host.client.turn.HostTurnLink
import ca.oculair.baken.data.voice.host.client.turn.V2HostTurnLink
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire

/**
 * The host's turn link over the host connection ([HostVoiceLink]): available exactly while the
 * connected host advertises the voice-endpoint v2 capability, never guessed. The link is the contract's
 * `voice.v2.turn.start` stream ([V2HostTurnLink]).
 */
fun HostVoiceLink.turnAccess(): HostTurnAccess {
    val link = V2HostTurnLink(this)
    return HostTurnAccess { link.takeIf { hostCapabilities.contains(HostVoiceV2Wire.CAPABILITY) } }
}

/** A fixed [link] as an access (a direct link for an alpha, or a test). */
private fun HostTurnLink.asAccess(): HostTurnAccess = HostTurnAccess { this }
