package ca.oculair.baken

import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import ca.oculair.baken.ui.host.back.SystemBackActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.jupiter.api.Tag
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** One Back is one step, whatever the focused view does with the press of the key. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@Tag("integration")
class SystemBackKeyTest {
    /** A focused view that keeps one half of a key, as Compose keeps the press while it moves focus. */
    private class KeepingView(context: Context, private val kept: Int) : View(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean = event.action == kept
    }

    private class PlainActivity : ComponentActivity()

    private class OneStepActivity : SystemBackActivity()

    /** How many Backs reach the handlers of this activity when a view keeps the [kept] half of the key. */
    private fun ComponentActivity.pressBack(kept: Int): Int {
        var backs = 0
        onBackPressedDispatcher.addCallback(this) { backs++ }
        val view = KeepingView(this, kept).apply { isFocusableInTouchMode = true }
        setContentView(view)
        // A view without a size takes no focus and gets no keys, so the first layout has to run.
        shadowOf(Looper.getMainLooper()).idle()
        view.requestFocus()
        assertTrue("the view holds the focus and has a size", view.isFocused && view.width > 0 && view.height > 0)
        listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).forEach { dispatchKeyEvent(KeyEvent(it, KeyEvent.KEYCODE_BACK)) }
        return backs
    }

    @Test
    fun `a view that keeps the press costs a plain activity its Back`() {
        val activity = Robolectric.buildActivity(PlainActivity::class.java).setup().get()
        assertEquals(0, activity.pressBack(kept = KeyEvent.ACTION_DOWN))
    }

    @Test
    fun `the first Back arrives although a view keeps the press`() {
        val activity = Robolectric.buildActivity(OneStepActivity::class.java).setup().get()
        assertEquals(1, activity.pressBack(kept = KeyEvent.ACTION_DOWN))
    }

    @Test
    fun `a view may still use the release, as a text selection does`() {
        val activity = Robolectric.buildActivity(OneStepActivity::class.java).setup().get()
        assertEquals(0, activity.pressBack(kept = KeyEvent.ACTION_UP))
    }
}
