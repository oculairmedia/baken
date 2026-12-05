package com.letta.mobile.data.voice.audio.android.clientstore

import android.content.Context
import okio.Path
import okio.Path.Companion.toPath

/**
 * Where this device keeps the wake models the host provisions: a disposable cache, not client state. Every file
 * in it is a copy of a model the host's catalog pins by size and SHA-256, checked before an engine is handed it
 * and fetched from the host again when it is missing or no longer matches; deleting the directory loses nothing
 * the person created or chose. The person's wake choices (which phrases, for which agents) stay host state.
 */
internal fun wakeModelCache(context: Context): Path =
    context.applicationContext.filesDir.resolve(WAKE_MODELS).absolutePath.toPath()

private const val WAKE_MODELS = "wakeword"
