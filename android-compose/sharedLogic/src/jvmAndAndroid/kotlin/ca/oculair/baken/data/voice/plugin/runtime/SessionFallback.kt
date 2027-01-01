package ca.oculair.baken.data.voice.plugin.runtime

/** One irreversible handover per session. Retirement precedes the role-specific notice. */
internal class SessionFallback(private val retire: () -> Unit, private val notice: () -> Unit) {
    @Volatile var active = false
        private set

    @Synchronized fun enter() {
        if (active) return
        active = true
        retire()
        notice()
    }
}
