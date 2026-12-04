package com.letta.mobile.ui.share

import com.letta.mobile.data.chat.display.TranscriptInput
import com.letta.mobile.data.chat.display.TranscriptMarkdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A conversation transcript as Markdown text, named after its title (the e-mail subject on Android). */
fun transcriptShare(transcript: TranscriptInput, title: String): OutgoingShare = OutgoingShare(
    title = title,
    subject = TranscriptMarkdown.fileName(transcript.title),
    text = TranscriptMarkdown.build(transcript),
)

/**
 * Shares links from non-suspending callers (a pairing card's Share button): each link goes to
 * [sheet] in [scope], and to [fallback] (the clipboard) where no sheet could take it, so the person
 * always ends up with the link somewhere.
 */
class LinkShareLauncher(
    private val sheet: OutgoingShareSheet,
    private val scope: CoroutineScope,
    private val title: String,
    private val fallback: (String) -> Unit,
) {
    /** Shares [link]; the fallback runs when the sheet reports anything but shown. */
    fun share(link: String) {
        scope.launch {
            if (sheet.share(OutgoingShare(title = title, text = link)) != OutgoingShareResult.Shown) fallback(link)
        }
    }
}
