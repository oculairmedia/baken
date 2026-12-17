"""Whether a FINAL user transcript is clearly a goodbye.

This is the plugin's own copy of the host's cascade rule (android-compose/sharedLogic .../voice/session/goodbye/GoodbyeIntent.kt):
keep the phrase lists and the test cases in step (tests/test_goodbye.py reads the Kotlin test's case lists and fails on drift).

A whole-utterance grammar, not a keyword search: the transcript must consist of nothing but farewell phrases, fillers and the
assistant's name, with at least one real farewell. Casual thanks, a quoted or discussed goodbye ("she said goodbye") and a goodbye
followed by more speech ("bye, and can you...") each carry a word outside the grammar, so none of them ends a call.
"""
from __future__ import annotations

import re

MAX_WORDS = 14
DEFAULT_NAMES = frozenset({"meri", "letta"})


def _words(text: str) -> list[str]:
    text = text.lower().replace("\u2019", "'")
    return re.sub(r"[^\w']", " ", text).split()


def _phrases(*texts: str) -> list[list[str]]:
    return [_words(t) for t in texts]


_STRONG = _phrases(
    "goodbye", "good bye", "bye", "bye bye", "see you", "see ya", "see you later", "see you soon",
    "see you tomorrow", "see you next time", "talk to you later", "talk to you soon", "talk later", "talk soon",
    "ttyl", "hang up", "end the call", "end call", "gotta go", "got to go", "i gotta go", "i have to go",
    "i have got to go", "i've got to go", "i need to go", "goodnight", "good night", "farewell",
)
#: "That's all" alone is ambiguous: a farewell only beside a strong phrase or thanks.
_WEAK = _phrases("that's all", "thats all", "that is all", "that will be all", "that'll be all", "i'm done", "we're done")
_THANKS = _phrases(
    "thanks", "thank you", "thank you so much", "thanks so much", "thanks a lot", "thanks a bunch", "many thanks",
    "cheers", "appreciate it", "i appreciate it",
)
_FILLERS = _phrases(
    "ok", "okay", "alright", "all right", "well", "so", "yeah", "yes", "yep", "no", "nope", "cool", "great",
    "perfect", "awesome", "nice", "anyway", "anyways", "right", "then", "now", "for now", "for today",
    "for tonight", "please", "everyone", "take care", "have a good one", "have a good day", "have a great day",
    "have a nice day", "have a good night", "you can", "go ahead and", "hey", "alrighty", "sounds good",
    "good talk", "nice talking to you", "it was nice talking to you",
)
_ALL = sorted([("strong", p) for p in _STRONG] + [("weak", p) for p in _WEAK] + [("thanks", p) for p in _THANKS]
              + [("filler", p) for p in _FILLERS], key=lambda kp: -len(kp[1]))


def is_goodbye(text: str, names=DEFAULT_NAMES) -> bool:
    words = _words(text or "")
    if not words or len(words) > MAX_WORDS:
        return False
    seen = _kinds_of(words, names)
    if seen is None:
        return False
    return "strong" in seen or ("weak" in seen and "thanks" in seen)


def _kinds_of(words: list[str], names) -> set[str] | None:
    """The phrase kinds ``words`` is made of (longest phrase first at each position, names allowed between), or None as soon
    as a word is neither part of a known phrase nor a name."""
    seen: set[str] = set()
    at = 0
    while at < len(words):
        hit = next(((kind, p) for kind, p in _ALL if words[at:at + len(p)] == p), None)
        if hit is not None:
            seen.add(hit[0])
            at += len(hit[1])
        elif words[at] in names:
            at += 1
        else:
            return None
    return seen
