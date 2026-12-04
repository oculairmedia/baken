package com.letta.mobile.ui.chat.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import com.letta.mobile.data.media.EngineMediaPlayer
import com.letta.mobile.data.media.MediaPlayer
import com.letta.mobile.data.media.MediaPlayerFactory
import com.letta.mobile.data.media.MediaSource
import com.letta.mobile.data.media.UnsupportedMediaPlayer
import dev.nucleusframework.mediaplayer.VideoPlayerSurface
import org.jetbrains.compose.resources.StringResource

/**
 * The player factory every platform uses: Nucleus media behind the port ([NucleusMediaEngine]). Where
 * the engine cannot run at all ([mediaEngineUnavailableReason]), every part gets an
 * [UnsupportedMediaPlayer], so the card keeps its poster and the open-elsewhere action. Players poll in
 * the composition's scope, so loading and the clock stop with the page.
 */
@Composable
internal fun rememberPlatformMediaPlayerFactory(): MediaPlayerFactory {
    val scope = rememberCoroutineScope()
    return remember(scope) {
        MediaPlayerFactory { kind ->
            if (mediaEngineUnavailableReason() != null) {
                UnsupportedMediaPlayer()
            } else {
                EngineMediaPlayer(NucleusMediaEngine.create(kind), scope)
            }
        }
    }
}

/**
 * Video output for [player]: the Nucleus surface its engine draws frames into. Draws nothing for a
 * player this platform did not create (a fake in tests, an unsupported player), leaving the poster.
 */
@Composable
internal fun MediaVideoSurface(player: MediaPlayer, modifier: Modifier = Modifier) {
    val video = ((player as? EngineMediaPlayer)?.engine as? NucleusMediaEngine)?.video ?: return
    VideoPlayerSurface(video, modifier)
}

/** A URI this platform's engine opens for [source]: a `data:` URI on Android and the web, a staged file on desktop. */
internal expect fun stageInlineMedia(source: MediaSource.Inline): StagedMediaUri

/**
 * Why no audio or video can play on this device at all, shown in place of the controls: on desktop
 * Linux, a missing or too old GStreamer. Null where the engine can run.
 */
internal expect fun mediaEngineUnavailableReason(): StringResource?
