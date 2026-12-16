package com.letta.mobile.data.chat.voicecall

/**
 * A journal entry exactly as the host's VoiceCallRecord.render writes it (VoiceCallJournalRenderParityTest proves the two
 * agree against the real writer on the JVM).
 */
internal object VoiceCallFixtures {
    const val CALL_ID = "call-7f3a"
    const val STARTED = "2026-12-10T23:30:00Z"
    const val ENDED = "2026-12-10T23:32:05Z"
    const val INSTRUCTION = "This is the transcript of a live voice call you just had with the user: \"you (voice)\" is you, " +
        "speaking through your voice. Remember it as part of this conversation. The call is over and the user is not " +
        "waiting for an answer, so do not reply to it or act on it; acknowledge it with only: Noted."

    val LINES = listOf(
        "[00:01] user: Can you remind me to call the dentist tomorrow?",
        "[00:04] you (voice): Sure, I'll remind you tomorrow morning [cut off]",
        "[00:06] user: Actually make it at noon.",
        "[01:58] you (voice): Noon it is.",
    )

    fun entry(
        lines: List<String> = LINES,
        callId: String = CALL_ID,
        started: String = STARTED,
        ended: String = ENDED,
        omitted: Boolean = false,
        instruction: String? = INSTRUCTION,
    ): String = (
        listOfNotNull("<voice_call call=\"$callId\" started=\"$started\" ended=\"$ended\">", instruction) +
            (if (omitted) listOf("[the start of the call is omitted]") else emptyList()) +
            lines + "</voice_call>"
        ).joinToString("\n")
}
