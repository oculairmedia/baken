package com.letta.mobile.data.bakenhome

import java.io.File
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Baken's own directory in the user's home, `~/.baken`, on every JVM host (desktop app, Iroh wrapper, CLI).
 *
 * Everything Baken writes for itself lives here: the desktop's settings, identity, logs, local backend and
 * runtime state (formerly `~/.letta-mobile`), and the Baken-owned folders that used to sit inside letta-code's
 * `~/.letta` (canvas boards, the canvas relay, mascot stills, plugins, the Iroh agent identities and address
 * book). `~/.letta` itself stays letta-code's: its settings, skills, mods and `lc-local-backend` are never
 * resolved through here. [BakenHomeMigration] moves an older install's data into this layout once.
 *
 * Android keeps its state in the app's private storage, which is per application id, so nothing here applies
 * to it.
 */
object BakenHome {
    /** The directory name under the user's home. */
    const val DIRECTORY: String = ".baken"

    /** The user's home directory (`user.home`), or the working directory when the JVM reports none. */
    fun userHome(): String = System.getProperty("user.home") ?: "."

    /** `~/.baken` for [home]. */
    fun root(home: String = userHome()): File = File(home, DIRECTORY)

    /** `~/.baken/<relative>` as a [File]; [relative] may contain `/`. */
    fun file(relative: String, home: String = userHome()): File = File(root(home), relative)

    /** `~/.baken/<segments...>` as a [Path]. */
    fun path(vararg segments: String): Path = Paths.get(userHome(), DIRECTORY, *segments)
}
