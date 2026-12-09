package com.letta.mobile.ui.mascot.sync

/**
 * One live surface writing an entry's gaze world
 * ([com.letta.mobile.ui.mascot.MascotEntry.setGazeWorld]). Compared by identity: a surface
 * remembers its own writer for as long as it is composed, so each gaze update reuses it rather
 * than allocating a key. [slot] names the surface, for debugging.
 */
internal class GazeWriter(val slot: String) {
    override fun toString(): String = "GazeWriter($slot)"
}
