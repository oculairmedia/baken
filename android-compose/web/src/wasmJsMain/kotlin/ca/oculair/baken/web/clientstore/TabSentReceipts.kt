package ca.oculair.baken.web.clientstore

import ca.oculair.baken.data.timeline.session.SentReceipts
import kotlin.js.JsException
import kotlinx.browser.sessionStorage

/**
 * This tab's own sends, in its sessionStorage: a disposable cache that ends with the tab. It only tells this tab's waiting
 * messages from those of other clients after a reload; without it nothing is claimed as the person's own.
 */
internal object TabSentReceipts : SentReceipts {
    override fun receipt(key: String, stamp: String?): String? = try {
        if (stamp != null) sessionStorage.setItem(PREFIX + key, stamp)
        sessionStorage.getItem(PREFIX + key)
    } catch (_: JsException) {
        null
    }

    private const val PREFIX = "baken.queued."
}
