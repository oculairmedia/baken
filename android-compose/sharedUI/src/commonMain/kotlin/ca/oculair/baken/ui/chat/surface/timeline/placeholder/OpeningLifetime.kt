package ca.oculair.baken.ui.chat.surface.timeline.placeholder

/** Leaving a known chat starts an opening, also towards one that is not known yet; learning which chat it is continues it. */
internal class OpeningLifetime {
    private var target: String? = null
    private var timer = OpeningTimer()

    fun timerFor(conversation: String?): OpeningTimer =
        if (target == null || conversation == target) timer else OpeningTimer()

    fun commit(conversation: String?, opening: OpeningTimer) {
        target = conversation
        timer = opening
    }
}
