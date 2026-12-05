package com.letta.mobile.data.voice.audio.opus

/**
 * Creates stateful mono Ogg/Opus stream encoders and decoders.
 * The Android implementation is unverified on device, including drain timing, headers and granules.
 */
interface OpusCodec {
    /** Opens a decoder for the requested PCM rate. */
    fun newDecoder(sampleRateHz: Int = 24000): OpusDecoder
    /** Opens an encoder; input is PCM at [sampleRateHz] in [frameMs] blocks. */
    fun newEncoder(sampleRateHz: Int = 24000, frameMs: Int = 80): OpusEncoder
}

/** Decodes successive arbitrary chunks of one Ogg/Opus stream. */
interface OpusDecoder {
    /** Returns decoded mono PCM available after appending [bytes]. */
    fun decode(bytes: ByteArray): ShortArray
    /**
     * Ends the stream: signals end-of-stream to the codec, waits for it to drain and returns the PCM
     * still pending (including any resampler tail). Callers must call this before [close] to get a
     * complete stream; later calls return nothing.
     */
    fun finish(): ShortArray
    /** Releases native resources; PCM not collected through [decode] or [finish] is lost. */
    fun close()
}

/** Encodes successive PCM blocks into chunks of one Ogg/Opus stream. */
interface OpusEncoder {
    /** Returns stream bytes available after appending [pcm]. */
    fun encode(pcm: ShortArray): ByteArray
    /**
     * Ends the stream: flushes the encoder, returns the remaining bytes including the final Ogg page
     * flagged end-of-stream, and makes later [encode] calls fail. Calling it again returns nothing.
     */
    fun finish(): ByteArray
    /** Releases native resources. */
    fun close()
}

/** Explicit unavailable implementation for platforms without an Opus backend. */
object UnavailableOpusCodec : OpusCodec {
    override fun newDecoder(sampleRateHz: Int): OpusDecoder = throw UnsupportedOperationException("Opus unavailable")
    override fun newEncoder(sampleRateHz: Int, frameMs: Int): OpusEncoder = throw UnsupportedOperationException("Opus unavailable")
}
