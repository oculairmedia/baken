package ca.oculair.baken.data.timeline.signals

/** Conversation-scoped transport events, retaining the host turn's identity. */
internal sealed interface TimelineTurnSignal<out T> {
    data class Started(val key: String) : TimelineTurnSignal<Nothing>
    data class Delta<T>(val message: T, val key: String) : TimelineTurnSignal<T>
    data class Finished(val key: String, val clean: Boolean) : TimelineTurnSignal<Nothing>
    data object Reconnected : TimelineTurnSignal<Nothing>
}

/** A tool turn may advance through several run IDs before its single terminal. */
internal class TurnSignals {
    private val aliases = linkedSetOf<String>()
    private val retired = linkedSetOf<String>()
    val idle get() = aliases.isEmpty()

    fun delta(name: String?): String? {
        if (name in retired) return null
        if (name != null) aliases.add(name)
        return aliases.firstOrNull()
    }

    fun finish(run: String?, turn: String?): String? {
        if (run in retired || turn in retired) return null
        val key = aliases.firstOrNull() ?: run ?: turn ?: return null
        retired.addAll(aliases)
        retired.addAll(listOfNotNull(run, turn))
        while (retired.size > MAX_RETIRED) retired.remove(retired.first())
        clear()
        return key
    }

    fun clear() = aliases.clear()

    private companion object { const val MAX_RETIRED = 256 }
}
