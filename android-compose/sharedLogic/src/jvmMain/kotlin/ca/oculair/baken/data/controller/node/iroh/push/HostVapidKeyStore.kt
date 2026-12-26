package ca.oculair.baken.data.controller.node.iroh.push

import com.interaso.webpush.VapidKeys
import ca.oculair.baken.data.controller.node.iroh.AtomicJsonFile
import ca.oculair.baken.data.serialization.LettaJson
import java.nio.file.Path
import java.util.Base64
import kotlinx.serialization.Serializable

/** A host's existing VAPID identity, created once while holding the state file's process lock. */
internal class HostVapidKeyStore(stateDirectory: Path) {
    private val file = stateDirectory.resolve("webpush-vapid.json")
    private val keys: VapidKeys by lazy {
        AtomicJsonFile.withProcessLock(file) {
            val stored = readOwnerOnlyPushFile(file)
            if (stored == null) {
                VapidKeys.generate().also { generated ->
                    val pair = VapidKeyFile(generated.x509PublicKey, generated.pkcs8PrivateKey)
                    writeOwnerOnlyPushFile(file, LettaJson.persisted.encodeToString(pair))
                }
            } else {
                val pair = decodePushState<VapidKeyFile>(stored)
                loadVapidKeys(pair)
            }
        }
    }

    /** URL-safe unpadded SEC1 public point accepted by a Web Push distributor. */
    val vapidPublicKeyBase64Url: String
        get() = Base64.getUrlEncoder().withoutPadding().encodeToString(keys.applicationServerKey)

    /** Binds the sender to this host's VAPID identity without exposing the private key. */
    fun sender(validator: WebPushEndpointValidator = WebPushEndpointValidator()): WebPushSender =
        InterasoWebPushSender(keys, validator)
}

@Serializable
private class VapidKeyFile(val x509PublicKey: String, val pkcs8PrivateKey: String)

private fun loadVapidKeys(pair: VapidKeyFile): VapidKeys {
    val keys = try {
        // The pinned library verifies the public and private parts match in the constructor.
        VapidKeys.create(pair.x509PublicKey, pair.pkcs8PrivateKey)
    } catch (_: Exception) {
        error("Invalid persisted VAPID key pair")
    }
    val publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(keys.applicationServerKey)
    check(decodePushPublicKey(publicKey) != null) { "Invalid VAPID public key" }
    return keys
}
