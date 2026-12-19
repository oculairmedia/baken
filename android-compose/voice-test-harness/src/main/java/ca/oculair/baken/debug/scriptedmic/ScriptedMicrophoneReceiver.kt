package ca.oculair.baken.debug.scriptedmic

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug-only switch for the scripted microphone, sent by the on-device voice check before it starts a call:
 *
 *   adb shell am broadcast -n ca.oculair.baken.dev/ca.oculair.baken.debug.scriptedmic.ScriptedMicrophoneReceiver --es clip code-word-from-chat
 *   adb shell am broadcast -n ca.oculair.baken.dev/ca.oculair.baken.debug.scriptedmic.ScriptedMicrophoneReceiver --ez disarm true
 *
 * The clip is chosen by name from [ScriptedClips]; any other name is refused and nothing is armed. The next
 * call's microphone plays the clip once, then the switch is off again. Declared in the debug manifest only,
 * and guarded by the DUMP permission so only the shell can send to it.
 */
class ScriptedMicrophoneReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // The preferences are written (committed) off the main thread; the broadcast stays open until they are.
        val pending = goAsync()
        Thread {
            try {
                handle(context.applicationContext, intent)
            } finally {
                pending.finish()
            }
        }.start()
    }

    internal fun handle(context: Context, intent: Intent) {
        val arming = ScriptedMicrophoneArming(context)
        if (intent.getBooleanExtra(EXTRA_DISARM, false)) {
            arming.disarm()
            Log.i(TAG, "disarmed")
            return
        }
        val requested = intent.getStringExtra(EXTRA_CLIP)
        if (arming.arm(requested)) {
            Log.i(TAG, "armed clip=$requested")
        } else {
            Log.w(TAG, "refused: not a bundled clip name; nothing armed")
        }
    }

    internal companion object {
        const val TAG = "ScriptedMic"
        const val EXTRA_CLIP = "clip"
        const val EXTRA_DISARM = "disarm"
    }
}
