package com.letta.mobile.ui.chat.media

import com.sun.jna.Memory
import com.sun.jna.NativeLibrary

/**
 * Whether this desktop has the media engine's system dependency. On Linux, Nucleus media plays
 * through the system's GStreamer (1.20 or later, with playbin3), which the app does not bundle:
 * without it every open would fail, so the cards say what to install instead. Windows and macOS use
 * the OS's own engines. Read once per process.
 */
internal object GStreamerProbe {
    /** The oldest GStreamer the Nucleus engine accepts. */
    const val MIN_MAJOR = 1
    const val MIN_MINOR = 20

    val satisfied: Boolean by lazy { !isLinux(System.getProperty("os.name").orEmpty()) || accepts(installedVersion()) }

    /** Whether [version] (major to minor) is new enough; null, no GStreamer at all, is not. */
    fun accepts(version: Pair<Int, Int>?): Boolean {
        val (major, minor) = version ?: return false
        return major > MIN_MAJOR || (major == MIN_MAJOR && minor >= MIN_MINOR)
    }

    fun isLinux(osName: String): Boolean = osName.startsWith("Linux", ignoreCase = true)

    /** `gst_version()` from the system's libgstreamer-1.0, or null when it cannot be loaded. */
    private fun installedVersion(): Pair<Int, Int>? = runCatching {
        val library = NativeLibrary.getInstance("gstreamer-1.0")
        val out = Memory(VERSION_FIELDS * Int.SIZE_BYTES.toLong())
        val fields = Array(VERSION_FIELDS) { out.share(it * Int.SIZE_BYTES.toLong()) }
        library.getFunction("gst_version").invokeVoid(fields)
        out.getInt(0) to out.getInt(Int.SIZE_BYTES.toLong())
    }.getOrNull()

    /** gst_version writes major, minor, micro and nano. */
    private const val VERSION_FIELDS = 4
}
