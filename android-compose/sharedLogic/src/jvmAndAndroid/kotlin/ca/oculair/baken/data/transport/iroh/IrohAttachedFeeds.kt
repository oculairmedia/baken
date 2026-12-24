package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.transport.api.AttachedFeeds

internal val IrohChannelTransport.attachedFeeds: AttachedFeeds
    get() = activeTurnEvents as AttachedFeeds
