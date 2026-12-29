package ca.oculair.baken.ui.chat.surface.timeline.placeholder

/** Resolving an unknown target is a handoff; changing a known target is a new open. */
internal class OpeningLifetime {
    private var target: String? = null
    private var timer = OpeningTimer()

    fun timerFor(conversation: String?): OpeningTimer =
        if (target != null && conversation != null && conversation != target) OpeningTimer() else timer

    fun commit(conversation: String?, opening: OpeningTimer) {
        if (conversation != null) target = conversation
        timer = opening
    }
}
