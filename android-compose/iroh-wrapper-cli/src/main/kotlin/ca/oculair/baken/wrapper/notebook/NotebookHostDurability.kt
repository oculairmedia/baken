package ca.oculair.baken.wrapper.notebook

import com.github.ajalt.clikt.core.UsageError
import ca.oculair.baken.data.hoststate.HostDirectoryDurability

internal fun requireNotebookHostDurability(supported: Boolean = HostDirectoryDurability.supported()) {
    try {
        HostDirectoryDurability.requireNotebookSharing(supported)
    } catch (unsupported: UnsupportedOperationException) {
        throw UsageError(unsupported.message.orEmpty())
    }
}
