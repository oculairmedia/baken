package com.letta.mobile.data.transport.http

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIOEngineConfig

internal actual fun platformCioHttpClient(
    target: String?,
    configure: HttpClientConfig<CIOEngineConfig>.() -> Unit,
): HttpClient = JvmHttpClients.create(target, configure)

internal actual fun platformCioEngine(target: String?): HttpClientEngine = JvmHttpClients.engineFactory(target).create()
