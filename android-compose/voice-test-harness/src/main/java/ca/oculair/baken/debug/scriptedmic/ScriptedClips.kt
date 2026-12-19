package ca.oculair.baken.debug.scriptedmic

import java.io.InputStream

/**
 * The clips bundled in the debug build, by name. A name outside this list is refused, so nothing an
 * intent carries ever becomes a path or a URL.
 */
object ScriptedClips {
    /** Where the clips sit in the debug build's assets. */
    const val ASSET_DIR: String = "scripted-mic"

    /** A scripted call: the clip it opens with and, optionally, a second clip held back until the trigger releases it. */
    private class Script(val file: String, val interruptFile: String? = null)

    private val scripts: Map<String, Script> = mapOf(
        // "Please look up the capital of France for me."
        "capital-of-france" to Script("capital-of-france.wav"),
        // "What is the current secret code word for this chat?" (the runner plants the code word in the chat first)
        "code-word-from-chat" to Script("code-word-from-chat.wav"),
        // "Tell me about the ocean." then silence; once the answer is audible the second clip plays: "Stop. Stop talking. That is enough."
        "ocean-then-stop" to Script("ocean-then-stop.wav", interruptFile = "ocean-then-stop-interrupt.wav"),
    )

    /** Every name that may be asked for. */
    val names: Set<String> get() = scripts.keys

    /** Every bundled file, for the check that nothing else is packaged. */
    val files: Set<String> get() = scripts.values.flatMap { listOfNotNull(it.file, it.interruptFile) }.toSet()

    /** The asset file for [name] under [ASSET_DIR], or null for a name that is not on the list. */
    fun fileOf(name: String): String? = scripts[name]?.file

    /** The asset file of the clip [name] plays when the trigger fires, or null when [name] has none (or is not on the list). */
    fun interruptFileOf(name: String): String? = scripts[name]?.interruptFile

    /** The clip called [name] read through [open] (given the asset path), or null for a name that is not on the list; [open] is never called then. */
    fun load(name: String, open: (String) -> InputStream): PcmClip? = read(fileOf(name), open)

    /** The triggered clip of [name] read through [open], or null when [name] has none or is not on the list; [open] is never called then. */
    fun loadInterrupt(name: String, open: (String) -> InputStream): PcmClip? = read(interruptFileOf(name), open)

    private fun read(file: String?, open: (String) -> InputStream): PcmClip? {
        if (file == null) return null
        return open("$ASSET_DIR/$file").use { WavPcm.parse(it.readBytes()) }
    }
}
