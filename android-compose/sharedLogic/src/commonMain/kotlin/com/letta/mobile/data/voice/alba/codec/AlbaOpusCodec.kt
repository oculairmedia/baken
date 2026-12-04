package com.letta.mobile.data.voice.alba.codec

/** Creates stateful mono Ogg/Opus stream encoders and decoders. */
interface AlbaOpusCodec {
    /** Opens a decoder for the requested PCM rate. */
    fun newDecoder(sampleRateHz: Int = 24000): AlbaOpusDecoder
    /** Opens an encoder; input is PCM at [sampleRateHz] in [frameMs] blocks. */
    fun newEncoder(sampleRateHz: Int = 24000, frameMs: Int = 80): AlbaOpusEncoder
}

/** Decodes successive arbitrary chunks of one Ogg/Opus stream. */
interface AlbaOpusDecoder {
    /** Returns decoded mono PCM available after appending [bytes]. */
    fun decode(bytes: ByteArray): ShortArray
    /** Releases native resources. */
    fun close()
}

/** Encodes successive PCM blocks into chunks of one Ogg/Opus stream. */
interface AlbaOpusEncoder {
    /** Returns stream bytes available after appending [pcm]. */
    fun encode(pcm: ShortArray): ByteArray
    /** Releases native resources. */
    fun close()
}

/** Explicit unavailable implementation for platforms without an Opus backend. */
object UnavailableAlbaOpusCodec : AlbaOpusCodec {
    override fun newDecoder(sampleRateHz: Int): AlbaOpusDecoder = throw UnsupportedOperationException("Opus unavailable")
    override fun newEncoder(sampleRateHz: Int, frameMs: Int): AlbaOpusEncoder = throw UnsupportedOperationException("Opus unavailable")
}
