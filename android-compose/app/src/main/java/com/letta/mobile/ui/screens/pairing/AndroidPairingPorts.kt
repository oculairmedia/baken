package com.letta.mobile.ui.screens.pairing

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import com.letta.mobile.data.pairing.PairedHostStore
import com.letta.mobile.data.pairing.QrEncoder
import com.letta.mobile.data.pairing.SettingsPairedHostStore
import com.letta.mobile.data.pairing.composition.IrohPairingNetwork
import com.letta.mobile.data.pairing.composition.PairingNetwork
import com.letta.mobile.data.pairing.composition.PairingPorts
import com.letta.mobile.data.repository.SettingsRepository
import com.letta.mobile.data.repository.modelcontrol.AdminRpcInvoker
import com.letta.mobile.data.security.KeystoreIrohIdentityStore
import com.letta.mobile.qr.ZxingQrEncoder
import com.letta.mobile.runtime.iroh.IrohAndroidInit
import com.letta.mobile.ui.pairing.AgentChoice
import com.letta.mobile.ui.pairing.composition.PairingShellPorts
import com.letta.mobile.ui.pairing.PairingStrings
import com.letta.mobile.ui.share.LinkShareLauncher
import com.letta.mobile.ui.share.NucleusShareSheet
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope

/**
 * What Android owns for pairing (letta-mobile-wisqe.1): the Keystore-sealed identity the chat
 * session dials with, the settings repository, the host's admin_rpc and the ZXing encoder. The
 * flow, the invite session and the NodeId are the shared [com.letta.mobile.data.pairing.composition.PairingComposition].
 */
class AndroidPairingPorts @Inject constructor(
    @ApplicationContext private val context: Context,
    settingsRepository: SettingsRepository,
    override val adminRpc: AdminRpcInvoker,
) : PairingPorts {
    private val identity by lazy { KeystoreIrohIdentityStore.forApp(context) }

    /** Iroh's JNI needs the app context before any key is turned into an endpoint or NodeId. */
    override suspend fun loadIdentityKey(): ByteArray {
        IrohAndroidInit.install(context)
        return identity.loadOrCreate()
    }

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
