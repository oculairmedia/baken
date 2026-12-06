package com.letta.mobile.data.transport.http

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIOEngineConfig

internal expect fun platformCioHttpClient(
    target: String? = null,
    configure: HttpClientConfig<CIOEngineConfig>.() -> Unit = {},
): HttpClient

internal expect fun platformCioEngine(target: String? = null): HttpClientEngine
