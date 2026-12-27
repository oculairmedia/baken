package ca.oculair.baken.data.voice.session.goodbye

import ca.oculair.baken.data.voice.VoiceText

/**
 * Whether a FINAL transcript is the person clearly saying goodbye. The rule is a whole-utterance grammar rather than a
 * keyword search: the transcript must be made of nothing but farewell phrases, fillers and the assistant's name, with at
 * least one real farewell. So "that's all, bye Meri" ends a call, while casual thanks, a quoted or discussed goodbye
 * ("she said goodbye"), and a goodbye followed by more speech ("bye, and can you...") do not: every word that is not
 * part of the farewell blocks it. Partial transcripts must never be passed in. The host plugin keeps its own copy of
 * this rule (tools/voice-amphionlive/amphion_plugin/goodbye.py); keep the two lists and the test cases in step.
 */
internal object GoodbyeIntent {
    /** Longest utterance (in words) that can still be a farewell. */
    const val MAX_WORDS = 14

    /** Who the assistant is called; saying it inside a farewell is part of it. */
    val DEFAULT_NAMES: Set<String> = setOf("meri", "letta")

    private val strong: List<List<String>> = phrases(
        "goodbye", "good bye", "bye", "bye bye", "see you", "see ya", "see you later", "see you soon",
        "see you tomorrow", "see you next time", "talk to you later", "talk to you soon", "talk later", "talk soon",
        "ttyl", "hang up", "end the call", "end call", "gotta go", "got to go", "i gotta go", "i have to go",
        "i have got to go", "i've got to go", "i need to go", "goodnight", "good night", "farewell",
    )

    /** "That's all" alone is ambiguous; it counts as a farewell only beside a strong phrase or thanks. */
    private val weak: List<List<String>> = phrases(
        "that's all", "thats all", "that is all", "that will be all", "that'll be all", "i'm done", "we're done",
    )

    private val thanks: List<List<String>> = phrases(
        "thanks", "thank you", "thank you so much", "thanks so much", "thanks a lot", "thanks a bunch", "many thanks",
        "cheers", "appreciate it", "i appreciate it",
    )

    private val fillers: List<List<String>> = phrases(
        "ok", "okay", "alright", "all right", "well", "so", "yeah", "yes", "yep", "no", "nope", "cool", "great",
        "perfect", "awesome", "nice", "anyway", "anyways", "right", "then", "now", "for now", "for today",
        "for tonight", "please", "everyone", "take care", "have a good one", "have a good day", "have a great day",
        "have a nice day", "have a good night", "you can", "go ahead and", "hey", "alrighty", "sounds good",
        "good talk", "nice talking to you", "it was nice talking to you",
    )

    private val all: List<Pair<Kind, List<String>>> =
        (strong.map { Kind.STRONG to it } + weak.map { Kind.WEAK to it } +
            thanks.map { Kind.THANKS to it } + fillers.map { Kind.FILLER to it })
            .sortedByDescending { it.second.size }

    private enum class Kind { STRONG, WEAK, THANKS, FILLER }

    /** Whether [text] (a final transcript) is a clear goodbye; [names] are the words that may address the assistant. */
    fun isGoodbye(text: String, names: Set<String> = DEFAULT_NAMES): Boolean {
        val words = words(text)
        if (words.isEmpty() || words.size > MAX_WORDS) return false
        val kinds = kindsOf(words, names) ?: return false
        return Kind.STRONG in kinds || (Kind.WEAK in kinds && Kind.THANKS in kinds)
    }

    /**
     * The kinds of phrase [words] is made of, longest phrase first at each position, with [names] allowed between them; null
     * as soon as a word is neither part of a known phrase nor a name.
     */
    private fun kindsOf(words: List<String>, names: Set<String>): Set<Kind>? {
        val kinds = mutableSetOf<Kind>()
        var at = 0
        while (at < words.size) {
            at += step(words, at, names, kinds) ?: return null
        }
        return kinds
    }

    /** How many words the phrase or name at [at] covers, recording its kind in [kinds]; null when it is neither. */
    private fun step(words: List<String>, at: Int, names: Set<String>, kinds: MutableSet<Kind>): Int? {
        val hit = all.firstOrNull { (_, phrase) -> matches(words, at, phrase) }
        if (hit != null) {
            kinds += hit.first
            return hit.second.size
        }
        return if (words[at] in names) 1 else null
    }

    /** [isGoodbye] for a transcript value. */
    fun isGoodbye(text: VoiceText, names: Set<String> = DEFAULT_NAMES): Boolean = isGoodbye(text.value, names)

    private fun matches(words: List<String>, at: Int, phrase: List<String>): Boolean =
        at + phrase.size <= words.size && phrase.indices.all { words[at + it] == phrase[it] }

    private fun phrases(vararg text: String): List<List<String>> = text.map(::words)

    /** Lower-case words with every mark but apostrophes dropped (curly apostrophes are straightened). */
    private fun words(text: String): List<String> =
        text.lowercase().replace('\u2019', '\'').map { if (it.isLetterOrDigit() || it == '\'') it else ' ' }
            .joinToString("").split(' ').filter { it.isNotEmpty() }
}
