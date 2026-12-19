package ca.oculair.baken.data.mapper

import ca.oculair.baken.data.model.UiSubagentNotification

internal fun extractSubagentNotification(raw: String): UiSubagentNotification? {
    return ca.oculair.baken.data.model.extractSubagentNotification(raw)
}
