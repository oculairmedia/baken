package ca.oculair.baken.data.repository.modelcontrol

/** The host-native build ships no UI and no HTTPS engine for sign-ins. */
internal actual fun defaultProviderOAuthHttp(): ProviderOAuthHttp? = null

internal actual suspend fun awaitOAuthReturn(expectedState: String?, onReady: (String) -> Unit): String? = null
