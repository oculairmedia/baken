package com.letta.mobile.ui.chat.media

import com.letta.mobile.data.media.MediaSource
import org.jetbrains.compose.resources.StringResource

/** Media3 and the browser both read `data:` URIs, so inline bytes are never written anywhere. */
internal actual fun stageInlineMedia(source: MediaSource.Inline): StagedMediaUri = StagedMediaUri(inlineDataUri(source))

/** Media3 ships in the app and every browser has a media element: the engine always runs. */
internal actual fun mediaEngineUnavailableReason(): StringResource? = null
