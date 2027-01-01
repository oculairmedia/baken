package ca.oculair.baken.data.voice.audio.android.clientstore

import android.content.Context
import okio.Path
import okio.Path.Companion.toPath

/**
 * Where this device keeps the speaker model the host provisions: a disposable cache, like the wake models. Its one
 * file is pinned by size and SHA-256 in the app, checked before it is opened, and fetched from the host again when
 * missing or changed. It holds no voice: the enrolled voice is kept apart, encrypted, in the secure settings store.
 */
internal fun speakerModelCache(context: Context): Path =
    context.applicationContext.noBackupFilesDir.resolve(SPEAKER_MODEL).absolutePath.toPath()

private const val SPEAKER_MODEL = "speaker-model"

/** Downloaded, hash-checked speech weights are disposable, not backed up. */
internal fun speechModelCache(context: Context) = context.applicationContext.noBackupFilesDir.resolve("speech")
