package com.letta.mobile.data.node.core.runtime

import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.data.controller.DefaultAppServerController
import com.letta.mobile.data.controller.node.iroh.FileIrohSecretKeyStore
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.BakenCoreNative
import com.letta.mobile.data.node.core.CoreNodeActivation
import com.letta.mobile.data.node.core.CoreNodeActivationConfig
import com.letta.mobile.data.node.core.CoreNodeSpec
import com.letta.mobile.data.node.core.CorePlacementGate
import com.letta.mobile.data.node.core.EngineTurnLedger
import com.letta.mobile.data.node.core.PlatformSignals
import com.letta.mobile.data.node.core.TurnLedgerRegistry
import com.letta.mobile.data.node.placement.AgentPlacementGate
import com.letta.mobile.data.node.placement.InputAdmission
import com.letta.mobile.data.node.placement.refusalFields
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One opted-in, always-on host with its own persistent key and a loopback core. Both the peer
 * endpoint and its controller use [placement]. The host starts serving only after [start] returns.
 */
class AlwaysOnCore internal constructor(
    private val activation: CoreNodeActivation,
    private val turns: TurnLedgerRegistry,
) {
    /** Bind the owned App Server and its turn registry to the packaged native library. */
    constructor(
        scope: CoroutineScope,
        bindings: CoreNodeRuntimeBindings,
        directory: File,
        library: File,
        signals: PlatformSignals,
    ) : this(
        CoreNodeActivation(
            scope,
            FileIrohSecretKeyStore(directory.resolve("iroh-core.key").path),
            CoreNodeActivationConfig(
                directory,
                BakenCoreNative(
                    CoreNodeSpec(NodeClass.ALWAYS_ON, "headless", 1u, signals, bindings.create()),
                ) { library.takeIf(File::isFile) },
                "BakenAlwaysOnCore",
            ),
        ),
        requireNotNull(bindings.turns as? TurnLedgerRegistry) { "Host requires a live turn registry" },
    )

    private var ledger: AutoCloseable? = null
    private val gate = CorePlacementGate { activation.node.value }

    /** An opted-in host cannot silently switch to ungoverned execution during shutdown. */
    val placement: AgentPlacementGate = AgentPlacementGate { agent ->
        val node = activation.node.value
        val decision = gate.admission(agent)
        if (node != null && node === activation.node.value && node.isRunning) decision else InputAdmission.Unavailable
    }

    /** Attach the exact engine serving peer requests before starting the core. */
    suspend fun start(controller: DefaultAppServerController) {
        check(ledger == null)
        val engine = controller.turnEngine
        engine.placementRefusal = { id -> placement.admission(AgentId(id)).refusalFields() }
        ledger = turns.install(EngineTurnLedger(engine))
        activation.start()
        checkNotNull(withTimeoutOrNull(START_TIMEOUT_MS) { activation.node.first { it != null } }) {
            "The requested host core could not start"
        }
    }

    /** Stop after draining peers and before closing the owned App Server. */
    suspend fun shutdown() {
        try {
            activation.shutdown()
        } finally {
            ledger?.close()
            ledger = null
        }
    }

    private companion object {
        const val START_TIMEOUT_MS = 30_000L
    }
}
