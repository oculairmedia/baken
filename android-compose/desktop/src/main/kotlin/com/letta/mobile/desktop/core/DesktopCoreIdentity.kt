package com.letta.mobile.desktop.core

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStore
import com.letta.mobile.data.node.core.CoreIdentityProcess
import com.letta.mobile.data.node.core.CoreNodeLaunch
import com.letta.mobile.data.node.core.readCoreDiagnostics
import com.letta.mobile.data.node.diagnostics.CoreDiagnosticsSource
import com.letta.mobile.desktop.security.DesktopIrohIdentity
import java.io.File
import kotlinx.coroutines.CoroutineScope

internal val LocalDesktopCoreIdentity = staticCompositionLocalOf<CoreIdentityProcess?> { null }

@Composable
internal fun rememberDesktopCoreDiagnosticsSource(): CoreDiagnosticsSource? {
    val node = LocalDesktopCoreIdentity.current?.node?.collectAsState()?.value ?: return null
    return remember(node) { CoreDiagnosticsSource { node.readCoreDiagnostics() } }
}

internal fun desktopCoreIdentity(scope: CoroutineScope): CoreIdentityProcess? {
    if (!CoreNodeLaunch.identityRequestedFromSystem()) return null
    return CoreIdentityProcess(
        scope,
        IrohSecretKeyStore { DesktopIrohIdentity.loadOrCreate() },
        File(System.getProperty("user.home"), ".letta-mobile/core-node"),
    )
}
