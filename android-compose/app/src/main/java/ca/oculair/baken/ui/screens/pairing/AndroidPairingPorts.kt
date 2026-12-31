package ca.oculair.baken.ui.screens.pairing

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import ca.oculair.baken.data.controller.node.iroh.join.nearbyRequester
import ca.oculair.baken.data.pairing.PairedHostStore
import ca.oculair.baken.data.pairing.QrEncoder
import ca.oculair.baken.data.pairing.SettingsPairedHostStore
import ca.oculair.baken.data.pairing.composition.IrohPairingNetwork
import ca.oculair.baken.data.pairing.composition.PairingNetwork
import ca.oculair.baken.data.pairing.composition.PairingPorts
import ca.oculair.baken.data.pairing.nearby.NearbyHost
import ca.oculair.baken.data.repository.SettingsRepository
import ca.oculair.baken.data.repository.modelcontrol.AdminRpcInvoker
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.security.KeystoreIrohIdentityStore
import ca.oculair.baken.qr.ZxingQrEncoder
import ca.oculair.baken.runtime.iroh.IrohAndroidInit
import ca.oculair.baken.ui.pairing.AgentChoice
import ca.oculair.baken.ui.pairing.composition.PairingShellPorts
import ca.oculair.baken.ui.pairing.PairingStrings
import ca.oculair.baken.ui.share.LinkShareLauncher
import ca.oculair.baken.ui.share.NucleusShareSheet
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope

/**
 * What Android owns for pairing (letta-mobile-wisqe.1): the Keystore-sealed identity the chat
 * session dials with, the settings repository, the host's admin_rpc and the ZXing encoder. The
 * flow, the invite session and the NodeId are the shared [ca.oculair.baken.data.pairing.composition.PairingComposition].
 */
class AndroidPairingPorts @Inject constructor(
    @ApplicationContext private val context: Context,
    settingsRepository: SettingsRepository,
    override val adminRpc: AdminRpcInvoker,
    private val transport: IChannelTransport,
) : PairingPorts {
    override val joinTransports = kotlinx.coroutines.flow.flowOf(transport)
    override fun hostCapabilities(): Set<String> = transport.hostCapabilities

    private val identity by lazy { KeystoreIrohIdentityStore.forApp(context) }

    /** Iroh's JNI needs the app context before any key is turned into an endpoint or NodeId. */
    override suspend fun loadIdentityKey(): ByteArray {
        IrohAndroidInit.install(context)
        return identity.loadOrCreate()
    }

    override val nearbyHostDiscovery: ca.oculair.baken.data.pairing.nearby.NearbyHostDiscoveryPort = AndroidJoinDiscovery(context)
    override fun requesterFor(host: NearbyHost) = nearbyRequester(this, host)

    override val network: PairingNetwork = IrohPairingNetwork()

    override val confirmedHosts = settingsRepository.confirmedHosts
    override val hostStore: PairedHostStore = SettingsPairedHostStore(settingsRepository)

    override val deviceName: String = listOfNotNull(Build.MANUFACTURER, Build.MODEL)
        .joinToString(" ")
        .ifBlank { "Android device" }

    override val qrEncoder: QrEncoder = ZxingQrEncoder

    override fun nowMs(): Long = System.currentTimeMillis()
}

/** Android's shell for the install-and-pair card: deep links held in [PendingPairLink] and the share sheet. */
class AndroidPairingShell(
    override val agents: List<AgentChoice>,
    private val onOpenChat: () -> Unit,
    private val links: LinkShareLauncher,
) : PairingShellPorts {
    override val pendingLink: String? get() = PendingPairLink.peek()

    override fun consumePendingLink() {
        PendingPairLink.take()
    }

    override fun openChat() = onOpenChat()

    override fun shareLink(link: String) = links.share(link)

    companion object {
        /**
         * Pairing links through the shared share sheet in [scope] (the user picks the recipient;
         * nothing is sent automatically), copied to the clipboard where no app can take one.
         */
        fun linkSharer(context: Context, scope: CoroutineScope): LinkShareLauncher {
            val app = context.applicationContext
            return LinkShareLauncher(NucleusShareSheet(), scope, PairingStrings.INVITE_TITLE) { link ->
                app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(PairingStrings.INVITE_TITLE, link))
            }
        }
    }
}
