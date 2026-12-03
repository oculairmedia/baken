package com.letta.mobile.ui.share

/**
 * Something the person sends out of the app through the OS share sheet. Send only: receiving shares
 * stays with each platform's own entry point. At least one of [text], [url] or [file] is set.
 */
data class OutgoingShare(
    /** The sheet's title where the platform shows one (Android's chooser, Windows); ignored elsewhere. */
    val title: String? = null,
    /** An e-mail subject on Android, a description on Windows; ignored elsewhere. */
    val subject: String? = null,
    val text: String? = null,
    val url: String? = null,
    val file: OutgoingShareFile? = null,
) {
    override fun toString(): String =
        "OutgoingShare(title=$title, text=${text?.length?.let { "<$it chars>" }}, url=${url?.let { "<redacted>" }}, file=$file)"
}

/**
 * A file to share: a local path, a `file:` URI, or (Android) a `content://` URI this app can grant
 * read access to. Never logged: paths and URIs may name the person's files.
 */
data class OutgoingShareFile(val location: String, val mimeType: String) {
    override fun toString(): String = "OutgoingShareFile(mimeType=$mimeType)"
}

/** What became of a share request. The sheet never says which target the person chose, or whether they cancelled. */
enum class OutgoingShareResult {
    /** The sheet (or the platform's stand-in, such as Linux's open-with chooser) is showing or was shown. */
    Shown,

    /** No app on this device can take the content. */
    NoHandler,

    /** This platform has no share sheet here; offer another route (copy, save). */
    Unsupported,

    /** The request had nothing to share or an unusable item. */
    Invalid,

    /** The platform's share call failed. */
    Failed,
}

/**
 * The one outgoing-share port every client uses (the transcript, an attachment, a pairing invite).
 * Implementations: the Nucleus share sheet ([NucleusShareSheet]) and fakes in tests; every one passes
 * the shared contract suite.
 *
 * Contract:
 * - [share] with no text, URL or file returns [OutgoingShareResult.Invalid] and shows nothing.
 * - [share] never throws for a platform failure: it maps it to a result. Cancellation propagates.
 * - Where [isSupported] is false, [share] returns [OutgoingShareResult.Unsupported].
 */
interface OutgoingShareSheet {
    /** Whether this platform can show a share sheet now. */
    val isSupported: Boolean

    /** Shows the share sheet for [share]; returns once it is shown (not when the person picks a target). */
    suspend fun share(share: OutgoingShare): OutgoingShareResult
}
