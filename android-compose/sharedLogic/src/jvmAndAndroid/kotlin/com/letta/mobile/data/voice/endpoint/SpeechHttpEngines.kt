package com.letta.mobile.data.voice.endpoint

import com.letta.mobile.data.transport.http.platformCioEngine
import io.ktor.client.engine.HttpClientEngine

/** The HTTP engine the speech endpoint client runs on, on Android and the desktop. */
object SpeechHttpEngines {
    /** A fresh CIO engine; whoever creates it closes it. */
    fun create(): HttpClientEngine = create(null)

    /** A fresh CIO engine for [target] with the platform's trust and proxy policy. The caller closes it. */
    fun create(target: String?): HttpClientEngine = platformCioEngine(target)
}
