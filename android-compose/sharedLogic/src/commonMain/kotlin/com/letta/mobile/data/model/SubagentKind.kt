package com.letta.mobile.data.model

/**
 * letta-mobile-fxoew.4: the single classifier for the wire `subagent_type`.
 *
 * The App Server and host registry send display-cased values such as
 * `Reflection`, `Reflection integration`, `General-purpose`, `Fork` and
 * `Recall`; older shims sent lowercase `reflection`. Every surface that needs
 * to know "is this background work?" must go through [fromWire] so the rule
 * lives in exactly one place.
 */
enum class SubagentKind {
    Reflection,
    GeneralPurpose,
    Fork,
    Recall,
    Other,
    ;

    /** Background work the user did not ask to see (sleeptime reflections). */
    val isBackground: Boolean get() = this == Reflection

    companion object {
        /** Case-insensitive, trimmed; any value starting with `reflection` is a reflection. */
        fun fromWire(raw: String?): SubagentKind {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return when {
                normalized.startsWith("reflection") -> Reflection
                normalized == "general-purpose" -> GeneralPurpose
                normalized == "fork" -> Fork
                normalized == "recall" -> Recall
                else -> Other
            }
        }
    }
}

/** Kind of this entry, derived from its wire `subagent_type`. */
val SubagentEntry.kind: SubagentKind get() = SubagentKind.fromWire(subagentType)
