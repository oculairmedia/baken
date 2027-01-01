package ca.oculair.baken.data.timeline.session

/** Which messages this client sent, kept across a reload. */
fun interface SentReceipts {
    /** The time [key] was sent at, or null for another client's message. A [stamp] records it first. */
    fun receipt(key: String, stamp: String?): String?
}
