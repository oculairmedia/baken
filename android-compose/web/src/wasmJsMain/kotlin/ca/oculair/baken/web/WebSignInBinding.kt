@file:OptIn(ExperimentalWasmJsInterop::class)

package ca.oculair.baken.web

import ca.oculair.baken.data.pairing.composition.PairingComposition
import ca.oculair.baken.data.pairing.join.bindBrowserJoin
import ca.oculair.baken.ui.pairing.browser.BrowserSignInBinding
import ca.oculair.baken.web.iroh.IrohWasmJoin

/** Browser-specific services for the shared sign-in page. */
internal class WebSignInBinding(private val ports: WebPairingPorts) : BrowserSignInBinding {
    override val userAgent: String get() = signInNavigator.userAgent
    override fun randomBytes(count: Int): ByteArray = irohRandomHex(count).toString().hexToByteArray()
    override suspend fun listen() = PairingComposition(ports).browserListener(
        listen = { bindBrowserJoin(IrohWasmJoin) },
        stage = { ports.hostStore.stage(it) },
    )
}

private external interface SignInNavigator : JsAny {
    val userAgent: String
}

@JsName("navigator")
private external val signInNavigator: SignInNavigator

private external fun irohRandomHex(count: Int): JsString
