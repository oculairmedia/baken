package ca.oculair.baken.data.chat.drafts

/** Host/account lifetime is the enclosing session graph. Branches have distinct conversation IDs. */
data class DraftKey(val agent: String?, val conversation: String?)
