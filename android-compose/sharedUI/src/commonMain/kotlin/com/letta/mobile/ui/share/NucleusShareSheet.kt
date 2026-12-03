package com.letta.mobile.ui.share

import dev.nucleusframework.share.ShareError
import dev.nucleusframework.share.ShareException
import dev.nucleusframework.share.ShareRequest
import dev.nucleusframework.share.ShareSheet
import dev.nucleusframework.share.shareRequest

/**
 * The Nucleus share sheet (nucleus.share) behind [OutgoingShareSheet]: Android's chooser,
 * Windows' Share UI, macOS' sharing picker, the Linux portal's open-with chooser, the browser's
 * Web Share API. Only translation lives here: requests in, errors out as results. On Android,
 * local files are copied to the library's own provider; `content://` URIs are forwarded with a
 * read grant.
 */
class NucleusShareSheet internal constructor(
    private val supported: () -> Boolean,
    private val present: suspend (ShareRequest) -> Unit,
) : OutgoingShareSheet {
    constructor() : this(supported = { ShareSheet.isSupported }, present = { ShareSheet.share(it) })

    override val isSupported: Boolean get() = supported()

    override suspend fun share(share: OutgoingShare): OutgoingShareResult {
        val request = requestOf(share) ?: return OutgoingShareResult.Invalid
        if (!supported()) return OutgoingShareResult.Unsupported
        return try {
            present(request)
            OutgoingShareResult.Shown
        } catch (e: ShareException) {
            resultOf(e.error)
        }
    }

    internal companion object {
        /** The Nucleus request for [share], or null when it has nothing to share. */
        fun requestOf(share: OutgoingShare): ShareRequest? {
            val text = share.text?.takeIf { it.isNotBlank() }
            val url = share.url?.takeIf { it.isNotBlank() }
            val file = share.file?.takeIf { it.location.isNotBlank() }
            if (text == null && url == null && file == null) return null
            return shareRequest {
                title = share.title
                subject = share.subject
                text?.let(::text)
                url?.let(::url)
                file?.let { if (isUri(it.location)) fileUri(it.location, it.mimeType) else file(it.location, it.mimeType) }
            }
        }

        /** Whether [location] is a URI (`content:`, `file:`, `blob:`, `data:`, `https:`) rather than a path. */
        private fun isUri(location: String): Boolean = URI_SCHEME.containsMatchIn(location) && !WINDOWS_DRIVE.containsMatchIn(location)

        private val URI_SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
        private val WINDOWS_DRIVE = Regex("^[A-Za-z]:[\\\\/]")

        fun resultOf(error: ShareError): OutgoingShareResult = when (error) {
            ShareError.Empty, ShareError.InvalidItem -> OutgoingShareResult.Invalid
            ShareError.NoHandler -> OutgoingShareResult.NoHandler
            ShareError.AlreadyOpen -> OutgoingShareResult.Shown
            ShareError.Unsupported, ShareError.UnsupportedItem, ShareError.NoWindow -> OutgoingShareResult.Unsupported
            ShareError.Io, ShareError.Platform -> OutgoingShareResult.Failed
        }
    }
}
