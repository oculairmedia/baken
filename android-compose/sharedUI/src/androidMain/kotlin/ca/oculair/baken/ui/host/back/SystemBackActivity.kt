package ca.oculair.baken.ui.host.back

import android.view.KeyEvent
import androidx.activity.ComponentActivity

/**
 * An activity for which one Back key is one step.
 *
 * Compose reads the press of the key as "move focus out" and may keep it. A plain activity then tracks nothing,
 * drops the release, and the person has to press Back twice. So the press goes straight to the activity. The
 * release still takes the normal way through the views, so a text selection can be closed by it first.
 */
abstract class SystemBackActivity : ComponentActivity() {
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_BACK || event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        onUserInteraction()
        return event.dispatch(this, window.decorView.keyDispatcherState, this)
    }
}
