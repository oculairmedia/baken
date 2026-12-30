package ca.oculair.baken.ui.pairing

import ca.oculair.baken.data.pairing.join.JoinAccess

/** What the browser's sign-in card can do. */
internal class BrowserJoinActions(
    /** "The codes are different": tells the host no. */
    val onCodesDiffer: () -> Unit,
    /** Starts over with a fresh code after an expired or refused sign-in. */
    val onNewCode: () -> Unit,
)

/** What the approving device's sign-in card can do. */
class ApproveJoinActions(
    val onApprove: (JoinAccess) -> Unit,
    val onCancel: () -> Unit,
    /** Closes a finished card (done or failed). */
    val onDismiss: () -> Unit,
)
