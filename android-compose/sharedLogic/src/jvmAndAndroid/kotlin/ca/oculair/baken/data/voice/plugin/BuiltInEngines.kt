package ca.oculair.baken.data.voice.plugin

/** The only registration point for packaged speech engines. */
internal val builtInEngines = listOf(smallListener, largeListener, miniEngine())
