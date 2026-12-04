package com.letta.mobile.ui.chat.media

import com.letta.mobile.data.media.MediaEngine
import com.letta.mobile.data.media.MediaEngineFailure
import com.letta.mobile.data.media.MediaEngineReading
import com.letta.mobile.data.media.MediaKind
import com.letta.mobile.data.media.MediaSource
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MediaPlaybackState
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.createMediaPlaybackState
import dev.nucleusframework.mediaplayer.createVideoPlayerState
import kotlin.concurrent.Volatile

/**
 * Nucleus media as the [MediaEngine] behind the inline audio and video cards on every platform:
 * Media3 on Android, Media Foundation, AVFoundation or GStreamer on desktop, an HTML media element on
 * the web. Only translation lives here; [com.letta.mobile.data.media.EngineMediaPlayer] owns the
 * port's states. Nucleus logging stays off (its default), so sources are never printed.
 *
 * Audio drives the audio-only playback Nucleus's audio player is built on, opened paused so the port
 * decides when output starts; video drives a [VideoPlayerState], whose surface the card draws.
 */
internal class NucleusMediaEngine private constructor(
    private val playback: MediaPlaybackState,
    /** The video player the card's surface draws; null for audio. */
    val video: VideoPlayerState?,
    private val stage: (MediaSource.Inline) -> StagedMediaUri,
) : MediaEngine {
    // Nucleus reports the end on its callback thread; the player reads this on its next poll.
    @Volatile
    private var atEnd = false

    /** What [open] wrote for an inline source, deleted on the next open and on [dispose]. */
    private var staged: StagedMediaUri? = null

    init {
        playback.loop = false
        playback.onPlaybackEnded = { atEnd = true }
    }

    override fun open(source: MediaSource) {
        atEnd = false
        releaseStaged()
        val uri = when (source) {
            is MediaSource.Remote -> source.url
            is MediaSource.Inline -> stage(source).also { staged = it }.uri
        }
        playback.openUri(uri, InitialPlayerState.PAUSE)
    }

    override fun play() {
        atEnd = false
        playback.play()
    }

    override fun pause() = playback.pause()

    override fun seekTo(positionMs: Long) {
        atEnd = false
        playback.seekToMillis(positionMs)
    }

    override fun setOutputVolume(volume: Float) {
        playback.volume = volume
    }

    override fun read(): MediaEngineReading = MediaEngineReading(
        hasMedia = playback.hasMedia,
        isPlaying = playback.isPlaying,
        isLoading = playback.isLoading,
        positionMs = playback.positionMs,
        durationMs = playback.durationMs.takeIf { it > 0L },
        failure = playback.error?.let(::failureOf),
        atEnd = atEnd,
        videoWidth = playback.videoWidth.takeIf { it > 0 },
        videoHeight = playback.videoHeight.takeIf { it > 0 },
    )

    override fun dispose() {
        playback.onPlaybackEnded = null
        if (video != null) video.dispose() else playback.dispose()
        releaseStaged()
    }

    private fun releaseStaged() {
        staged?.release()
        staged = null
    }

    companion object {
        /** A fresh engine for a part of [kind]: a video player for video, audio-only playback otherwise. */
        fun create(kind: MediaKind): NucleusMediaEngine =
            if (kind == MediaKind.Video) {
                val video = createVideoPlayerState()
                NucleusMediaEngine(video.playback, video, ::stageInlineMedia)
            } else {
                NucleusMediaEngine(createMediaPlaybackState(audioOnly = true), video = null, ::stageInlineMedia)
            }

        /** A codec error is a format this engine cannot decode; anything else is a read failure. */
        internal fun failureOf(error: VideoPlayerError): MediaEngineFailure =
            if (error is VideoPlayerError.CodecError) MediaEngineFailure.Unsupported else MediaEngineFailure.Failed
    }
}

/** A URI an engine can open for an inline part, and a way to delete whatever was written for it. */
internal class StagedMediaUri(
    val uri: String,
    private val cleanup: () -> Unit = {},
) {
    /** Deletes what was written for [uri]; idempotent. */
    fun release() = cleanup()
}

/** A bare `type/subtype` token pattern; anything else in an agent-supplied type is dropped. */
private val MIME_TYPE = Regex("^[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*$")

/** [mimeType] when it is a bare `type/subtype`, so it cannot add parameters to a `data:` URI or a file name. */
internal fun safeMediaMimeType(mimeType: String): String = mimeType.takeIf(MIME_TYPE::matches) ?: "application/octet-stream"

/** [source] as a `data:` URI, so its bytes are never written anywhere. */
internal fun inlineDataUri(source: MediaSource.Inline): String = "data:${safeMediaMimeType(source.mimeType)};base64,${source.base64}"
