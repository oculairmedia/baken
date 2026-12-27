package ca.oculair.baken.ui.pairing

import ca.oculair.baken.data.pairing.PairLink
import ca.oculair.baken.data.pairing.join.machine.ApproveFailure
import ca.oculair.baken.data.pairing.join.ComparisonCode
import ca.oculair.baken.data.pairing.join.machine.JoinRefusal

/** Copy for signing a browser in by QR: the browser's card and the approving device's card. */
internal object JoinStrings {
    // Browser.
    const val BROWSER_TITLE = "Sign in with your phone"
    const val BROWSER_STEPS =
        "On a phone or computer already signed in to ${PairLink.PRODUCT_NAME}, open Paired devices, " +
            "choose Sign in a browser, and scan this code."
    const val BROWSER_PREPARING = "Getting a sign-in code ready…"
    const val BROWSER_NO_IDENTITY =
        "This browser cannot keep a sign-in (a private window, or a page not served over HTTPS). Open it in a normal window."
    const val BROWSER_NOT_READY = "Could not get a sign-in code ready. Check the connection and try again."
    const val USE_PAIRING_LINK = "Use a pairing link instead"
    const val BROWSER_QR_DESCRIPTION = "Sign-in code for this browser"
    const val BROWSER_COMPARE_TITLE = "Check the code"
    const val BROWSER_COMPARE_BODY = "Make sure your phone shows the same six digits, then approve on the phone."
    const val CODES_DIFFER = "The codes are different"
    const val BROWSER_ADMITTED = "Signed in. Connecting…"
    const val BROWSER_EXPIRED = "This sign-in code expired."
    const val BROWSER_REFUSED = "The sign-in was cancelled on the other device."
    const val BROWSER_MISMATCH = "Stopped: the codes did not match. Nothing was signed in."
    const val NEW_CODE = "Show a new code"
    const val LINK_LABEL = "Or copy this code to the other device"

    // Approving device.
    const val APPROVE_ACTION = "Sign in a browser"
    const val APPROVE_CONTACTING = "Contacting the browser…"
    const val APPROVE_COMPARE = "Does the browser show this code?"
    const val APPROVE_ACCESS_LABEL = "This browser may"
    const val ACCESS_CHAT = "Chat"
    const val ACCESS_CHAT_DESCRIPTION = "Read and send messages, manage conversations."
    const val ACCESS_DESKTOP = "Chat and change settings"
    const val ACCESS_DESKTOP_DESCRIPTION = "Also edit memory, tools, skills, schedules and projects."
    const val APPROVE = "Approve"
    const val CANCEL = "Cancel"
    const val APPROVING = "Signing the browser in…"
    const val APPROVED = "The browser is signed in."
    const val DONE = "Done"
    const val TRY_AGAIN = "Scan again"
    const val PASTE_HINT = "baken://join?…"

    fun approveTitle(name: String) = "Sign in “$name”?"

    fun approveNote(name: String) =
        "Only approve if “$name” is a browser you are using right now. It will act as you on this host until you revoke it."

    /** "123 456": two groups read more easily aloud and at a glance. */
    fun spaced(code: ComparisonCode): String = code.digits.chunked(CODE_GROUP).joinToString(" ")

    /** Read digit by digit by screen readers. */
    fun spoken(code: ComparisonCode): String = "Code " + code.digits.toList().joinToString(" ")

    fun refusal(reason: JoinRefusal): String = when (reason) {
        JoinRefusal.HOST_REFUSED -> BROWSER_REFUSED
        JoinRefusal.CODE_MISMATCH -> BROWSER_MISMATCH
    }

    fun failure(reason: ApproveFailure): String = when (reason) {
        ApproveFailure.NOT_A_JOIN_CODE -> "That is not a browser sign-in code."
        ApproveFailure.EXPIRED -> "That code has expired. Ask the browser to show a new one."
        ApproveFailure.CLOCK_WRONG -> "That code is dated in the future. Check the clock on both devices."
        ApproveFailure.BROWSER_UNREACHABLE -> "The browser could not be reached. Keep its page open and try again."
        ApproveFailure.NOT_ALLOWED -> "This device may not sign other devices in. Ask an administrator to allow it."
        ApproveFailure.REFUSED_BY_BROWSER -> "The browser said the codes do not match. Nothing was signed in."
        ApproveFailure.HOST_ERROR -> "The host could not sign the browser in. Try again."
        ApproveFailure.CANCELLED -> "Cancelled. Nothing was signed in."
    }

    private const val CODE_GROUP = 3
}

/** Test tags for the browser sign-in surfaces. */
internal object JoinTags {
    const val BROWSER_CARD = "join_browser_card"
    const val BROWSER_QR = "join_browser_qr"
    const val BROWSER_LINK = "join_browser_link"
    const val BROWSER_CODE = "join_browser_code"
    const val CODES_DIFFER = "join_codes_differ"
    const val NEW_CODE = "join_new_code"
    const val BROWSER_RESULT = "join_browser_result"
    const val APPROVE_CARD = "join_approve_card"
    const val APPROVE_CODE = "join_approve_code"
    const val APPROVE = "join_approve"
    const val APPROVE_CANCEL = "join_approve_cancel"
    const val APPROVE_RESULT = "join_approve_result"
    const val APPROVE_DONE = "join_approve_done"
    const val ACCESS_CHAT = "join_access_chat"
    const val ACCESS_DESKTOP = "join_access_desktop"
}
