package com.letta.mobile.ui.shell.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.letta.mobile.ui.pairing.InstallAndPairBindings
import com.letta.mobile.ui.pairing.InviteSection
import com.letta.mobile.ui.pairing.PairingTags
import com.letta.mobile.ui.shell.modules.UnavailableModule
import com.letta.mobile.ui.theme.LettaDimens

/**
 * Where a "Pair a device" module placed anywhere in the shell pairs devices: the host's install-and-pair bindings,
 * whose admin_rpc reaches the node that mints the invites. Null (the default) is a host that cannot pair devices, whose
 * pairing modules show as unavailable.
 */
val LocalShellPairing = staticCompositionLocalOf<InstallAndPairBindings?> { null }

/** Lets every pairing module inside [content] invite and revoke devices through [bindings]. */
@Composable
fun ProvideShellPairing(bindings: InstallAndPairBindings?, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalShellPairing provides bindings, content = content)
}

/**
 * The shell module of [com.letta.mobile.data.shell.layout.ShellViews.PAIRING], at whatever size its place gives it:
 * the shared inviter (the access form, then the code the host's node minted with its countdown) above the devices
 * already linked, each revocable, scrolling inside its place. It is the inviter the Settings pairing card draws, not a
 * copy. A host with no [LocalShellPairing], or whose bindings reach no node, shows the shell's unavailable module.
 */
@Composable
internal fun ShellPairingModule(modifier: Modifier) {
    val bindings = LocalShellPairing.current
    val rpc = bindings?.rpc
    if (rpc == null) {
        UnavailableModule(modifier)
        return
    }
    Column(
        modifier
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .testTag(PairingTags.SHELL_MODULE)
            .verticalScroll(rememberScrollState())
            .padding(LettaDimens.Space.lg),
    ) {
        InviteSection(rpc, bindings)
    }
}
