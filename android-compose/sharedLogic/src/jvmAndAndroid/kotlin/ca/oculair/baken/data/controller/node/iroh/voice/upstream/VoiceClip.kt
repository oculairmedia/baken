package ca.oculair.baken.data.controller.node.iroh.voice.upstream

import ca.oculair.baken.data.voice.endpoint.TranscriptionPurpose

/** One validated clip: its WAVE bytes, the language hint for this request and what it is for. Prints no audio. */
internal class VoiceClip(
    val wav: ByteArray,
    val language: String?,
    val purpose: TranscriptionPurpose = TranscriptionPurpose.TURN,
) {
    override fun toString(): String = "VoiceClip(bytes=${wav.size}, purpose=$purpose)"
}
