package com.letta.mobile.ui.chat.media

import com.letta.mobile.data.media.MediaSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Desktop media setup: inline bytes staged as files the engines read, and the GStreamer version rule. */
class InlineMediaStagingTest {
    @Test
    fun inlineBytesAreStagedAsATypedFileAndDeletedOnRelease() {
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        val staged = stageInlineMedia(MediaSource.Inline(Base64.getEncoder().encodeToString(bytes), "audio/wav"))
        val file = Path.of(staged.uri)
        assertTrue(file.fileName.toString().endsWith(".wav"))
        assertContentEquals(bytes, Files.readAllBytes(file))
        staged.release()
        staged.release()
        assertFalse(Files.exists(file))
    }

    @Test
    fun unknownOrMalformedTypesFallBackToAContentSniffedExtension() {
        assertEquals("mp4", inlineMediaExtension("VIDEO/MP4"))
        assertEquals("bin", inlineMediaExtension("audio/x-unknown"))
        assertEquals("bin", inlineMediaExtension("audio/mpeg;../../etc"))
    }

    @Test
    fun gstreamerMustBeAtLeastOnePointTwenty() {
        assertFalse(GStreamerProbe.accepts(null))
        assertFalse(GStreamerProbe.accepts(1 to 18))
        assertTrue(GStreamerProbe.accepts(1 to 20))
        assertTrue(GStreamerProbe.accepts(1 to 24))
        assertTrue(GStreamerProbe.accepts(2 to 0))
    }

    @Test
    fun onlyLinuxNeedsGStreamer() {
        assertTrue(GStreamerProbe.isLinux("Linux"))
        assertFalse(GStreamerProbe.isLinux("Windows 11"))
        assertFalse(GStreamerProbe.isLinux("Mac OS X"))
        if (!GStreamerProbe.isLinux(System.getProperty("os.name"))) assertNull(mediaEngineUnavailableReason())
    }
}
