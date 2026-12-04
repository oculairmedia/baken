package com.letta.mobile.ui.chat.media

import com.letta.mobile.data.media.MediaSource
import com.letta.mobile.sharedui.resources.Res
import com.letta.mobile.sharedui.resources.media_needs_gstreamer
import java.nio.file.Files
import java.util.Base64
import org.jetbrains.compose.resources.StringResource

/**
 * Desktop engines (Media Foundation, AVFoundation, GStreamer) read files, not `data:` URIs: the bytes
 * go to a private temporary file named for their type, deleted when the engine opens another source
 * or is disposed (and at exit, should the app stop first).
 */
internal actual fun stageInlineMedia(source: MediaSource.Inline): StagedMediaUri {
    val file = Files.createTempFile("letta-media-", ".${inlineMediaExtension(source.mimeType)}")
    file.toFile().deleteOnExit()
    Files.write(file, Base64.getMimeDecoder().decode(source.base64))
    return StagedMediaUri(file.toAbsolutePath().toString()) { Files.deleteIfExists(file) }
}

/** On Linux the engine needs the system's GStreamer 1.20 or later, which the app does not bundle. */
internal actual fun mediaEngineUnavailableReason(): StringResource? =
    if (GStreamerProbe.satisfied) null else Res.string.media_needs_gstreamer

/** A file extension desktop engines recognise for [mimeType]; `bin` (sniffed by content) otherwise. */
internal fun inlineMediaExtension(mimeType: String): String =
    INLINE_EXTENSIONS[safeMediaMimeType(mimeType).lowercase()] ?: "bin"

private val INLINE_EXTENSIONS = mapOf(
    "audio/mpeg" to "mp3",
    "audio/mp3" to "mp3",
    "audio/mp4" to "m4a",
    "audio/x-m4a" to "m4a",
    "audio/aac" to "aac",
    "audio/wav" to "wav",
    "audio/wave" to "wav",
    "audio/x-wav" to "wav",
    "audio/flac" to "flac",
    "audio/x-flac" to "flac",
    "audio/ogg" to "ogg",
    "audio/opus" to "opus",
    "audio/webm" to "webm",
    "audio/aiff" to "aiff",
    "audio/x-aiff" to "aiff",
    "audio/basic" to "au",
    "video/mp4" to "mp4",
    "video/x-m4v" to "m4v",
    "video/webm" to "webm",
    "video/quicktime" to "mov",
    "video/x-matroska" to "mkv",
)
