package com.letta.mobile.debug.scriptedmic

import android.content.Context

/**
 * Which clip the next call's microphone plays, kept in the app's own private preferences so it survives the
 * process being restarted between the runner arming it and the call starting. One-shot: [claim] hands the
 * clip out once and forgets it. Only names on the [ScriptedClips] list can be armed.
 */
class ScriptedMicrophoneArming(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Arms [name] and returns true once it is saved; false when [name] is not a bundled clip or the
     * preference could not be written (a lost write must not report success the runner relies on).
     */
    fun arm(name: String?): Boolean {
        if (name == null || name !in ScriptedClips.names) return false
        return prefs.edit().putString(KEY_CLIP, name).commit()
    }

    /** Forgets whatever is armed; false when the removal could not be saved. */
    fun disarm(): Boolean = prefs.edit().remove(KEY_CLIP).commit()

    /** The armed clip name, which is forgotten as it is returned; null when nothing is armed. */
    fun claim(): String? {
        val name = prefs.getString(KEY_CLIP, null)?.takeIf { it in ScriptedClips.names }
        disarm()
        return name
    }

    private companion object {
        const val PREFS_NAME = "scripted_microphone"
        const val KEY_CLIP = "armed_clip"
    }
}
