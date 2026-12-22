package ca.oculair.baken.data.node.scratch.live

import ca.oculair.baken.data.chat.branch.ConversationHolder
import ca.oculair.baken.data.controller.node.iroh.FixedIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStores
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.pairing.PairedHost
import ca.oculair.baken.data.pairing.confirmed.ConfirmedHostSession
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.node.attach.NodeSessionDialer
import ca.oculair.baken.data.node.carrier.NodeAddress
import ca.oculair.baken.data.node.control.AgentRequest
import ca.oculair.baken.data.node.control.ControlEpoch
import ca.oculair.baken.data.node.control.ExecutionAction
import ca.oculair.baken.data.node.control.ExecutionPickerState
import ca.oculair.baken.data.node.control.MoveRequest
import ca.oculair.baken.data.node.control.confirmsHolder
import ca.oculair.baken.data.node.control.redirectedEpoch
import ca.oculair.baken.data.node.control.remote.PairedRoute
import ca.oculair.baken.data.node.control.remote.HolderOrigin
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.data.node.openRemoteNodeSession
import ca.oculair.baken.data.node.pairedCarrier
import ca.oculair.baken.data.node.remoteNodeSessions
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.iroh.DirectAppServerDialer
import ca.oculair.baken.data.transport.iroh.IrohAuthFailure
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohConnectConfig
import ca.oculair.baken.data.transport.iroh.IrohDialer
import ca.oculair.baken.data.transport.iroh.attachedFeeds
import ca.oculair.baken.data.transport.iroh.release
import ca.oculair.baken.util.Telemetry
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The hold mode never issues a move. Only the independently authenticated controller can initiate it. */
internal object ScratchPhoneFixture {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        Telemetry.enabled.set(false)
        val verify = args.contentEquals(arrayOf("verify"))
        val network = when {
            verify -> ScratchPhoneNetwork.loopback()
            args.size == 4 && args[0] == "hold" -> ScratchPhoneNetwork.isolatedLan(args[1], args[2])
            args.size == 4 && args[0] == "hold-pair" && args[1] == "--disposable-trial-admin" ->
                ScratchPhoneNetwork.isolatedLan(args[2], null)
            else -> error(
                "Expected verify, hold <private-ip> <public-id> <minutes>, " +
                    "or hold-pair --disposable-trial-admin <private-ip> <minutes>",
            )
        }
        val minutes = if (verify) 2 else args.last().toIntOrNull()?.takeIf { it in 1..20 }
        requireNotNull(minutes) { "Hold must be 1-20 minutes" }
        val pair = ScratchPair(network)
        println("SCRATCH_PHONE_TRIAL ${pair.trial.path}")
        val shutdown = Thread({ pair.abortPhone() }, "scratch-phone-cleanup")
        Runtime.getRuntime().addShutdownHook(shutdown)
        try {
            pair.use {
                withTimeout((minutes + 4).minutes) {
                    pair.start { runFixture(pair, network, verify, minutes) }
                }
            }
        } finally {
            pair.deletePhoneTickets()
            Runtime.getRuntime().removeShutdownHook(shutdown)
        }
    }
}

private suspend fun runFixture(pair: ScratchPair, network: ScratchPhoneNetwork, verify: Boolean, minutes: Int) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val host = ScratchDial(scope, pair.host)
    val desktop = ScratchDial(scope, pair.desktop)
    try {
        listOf(pair.host, pair.desktop).forEach { network.checkTicket(it.dir.resolve("ticket").readText()) }
        val fixture = PhoneFixture(pair, host, desktop)
        val seed = withTimeout(120.seconds) { fixture.stage() }
        if (verify) {
            withTimeout(minutes.minutes) { verifyController(network, fixture, seed) }
        } else {
            if (network.signedInvites) fixture.mintLinks(scopedAgent = null)
            val files = if (network.signedInvites) "private pair.link files in host and desktop" else "host/ticket"
            println("SCRATCH_PHONE_READY: see ready and $files under the trial path")
            withTimeoutOrNull(minutes.minutes) {
                if (network.signedInvites) fixture.watchPhone(seed) else fixture.watch(seed)
            }
            check(pair.trial.resolve("verified").isFile) { "SCRATCH_PHONE_UNVERIFIED: no completed move was observed" }
        }
    } finally {
        withContext(NonCancellable) {
            try { host.close() } finally {
                try { desktop.close() } finally { scope.cancel() }
            }
        }
    }
}

private data class PhoneSeed(
    val runtime: AppServerRuntimeScope,
    val start: ControlEpoch,
    val marker: String,
    val history: List<String>,
    val memoryTip: String,
    val continuation: String = "Continue ${UUID.randomUUID()}",
) {
    val agent = AgentId(runtime.agentId)
}

private data class PhoneMove(val epoch: ControlEpoch, val memoryTip: String)

private class PhoneFixture(val pair: ScratchPair, private val host: ScratchDial, private val desktop: ScratchDial) {
    suspend fun stage(): PhoneSeed {
        host.open()
        desktop.open()
        val name = "Scratch Phone ${UUID.randomUUID().toString().take(8)}"
        val runtime = host.create(name)
        val agent = AgentId(runtime.agentId)
        val source = host.route().host()
        val target = desktop.route().host()
        source.adopt(agent)
        val start = checkNotNull(source.placement(agent).placement).epoch
        check(source.placement(agent).confirmsHolder(agent, start))
        host.attach(runtime)
        val marker = UUID.randomUUID().toString().takeLast(12)
        pair.host.dir.resolve("prompts.memory").writeText(marker)
        println("SCRATCH_PHONE_CHECK: seeded agent and confirmed source epoch; waiting for seed turn terminal")
        host.turn(runtime, "Save the move check marker in your memory")
        println("SCRATCH_PHONE_CHECK: seed turn finished; checking Desktop move offer")
        val history = pair.host.phoneHistory(runtime)
        check(history.isNotEmpty() && pair.host.marker(agent) == marker)
        val row = source.targets(agent, start).targets.singleOrNull { it.nodeId == target.core.hex }
        check(row != null && row.online && row.check != null && row.check.reason == null) {
            "Desktop is not selectable: listed=${row != null}, online=${row?.online}, profile=${row?.check?.reason}"
        }
        val seed = PhoneSeed(runtime, start, marker, history, pair.host.phoneMemoryTip(agent))
        val ready = "agent=$name\nagent_id=${agent.value}\nconversation_id=${runtime.conversationId}\n" +
            "source_core=${source.core.hex}\ntarget_core=${target.core.hex}\nsource_epoch=${start.n}\ntarget_name=${row.name}\n" +
            "continuation=${seed.continuation}\n"
        IrohSecretKeyStores.writeOwnerOnly(pair.trial.resolve("ready").toPath(), ready)
        return seed
    }

    suspend fun watch(seed: PhoneSeed) {
        val stop = pair.trial.resolve("stop")
        while (!stop.exists()) {
            val move = observe(seed)
            if (move != null) {
                verifyTurn(seed, move, "independent_probe") { text ->
                    desktop.attach(seed.runtime)
                    desktop.turn(seed.runtime, text)
                }
                break
            }
            delay(500.milliseconds)
        }
        while (!stop.exists()) delay(500.milliseconds)
    }

    suspend fun watchPhone(seed: PhoneSeed) {
        val stop = pair.trial.resolve("stop")
        while (!stop.exists()) {
            val move = observe(seed)
            if (move != null && phoneContinuationPersisted(seed)) {
                verifyTurn(seed, move, "observed_phone") {}
                break
            }
            delay(500.milliseconds)
        }
        check(pair.trial.resolve("verified").isFile) { "SCRATCH_PHONE_UNVERIFIED: no phone continuation was observed" }
        while (!stop.exists()) delay(500.milliseconds)
    }

    private fun phoneContinuationPersisted(seed: PhoneSeed): Boolean {
        val tail = pair.desktop.phoneHistory(seed.runtime).drop(seed.history.size)
        val input = tail.indexOfFirst { seed.continuation in it }
        return input >= 0 && tail.drop(input + 1).any { "MOVE_CHECK_OK" in it }
    }

    suspend fun mintLinks(scopedAgent: AgentId?) {
        for (dial in listOf(host, desktop)) {
            val path = dial.member.dir.resolve("pair.link").toPath()
            IrohSecretKeyStores.writeOwnerOnly(path, dial.mintPhoneInvite(scopedAgent))
            check(java.nio.file.Files.getPosixFilePermissions(path) ==
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        }
    }

    suspend fun confirmBoth(pairing: ScratchPhonePairing, scopedAgent: AgentId?): Pair<PairedHost, PairedHost> {
        val target = pairing.confirm(desktop, scopedAgent?.value)
        val source = pairing.confirm(host, scopedAgent?.value)
        val receipts = pairing.confirmedHosts.observe(pairing.signer).first()
        check(receipts.keys.map { it.value }.toSet() == setOf(source.nodeId, target.nodeId))
        val grant = if (scopedAgent == null) "unrestricted" else "agent-scoped"
        println("SCRATCH_PHONE_CHECK: two fresh $grant confirmations under the same local signing identity")
        return source to target
    }

    suspend fun checkScopedGrant(signer: String, agent: AgentId) {
        for (dial in listOf(host, desktop)) {
            val grant = dial.pairingAdmin().pairedDevices().single { it.nodeId == signer }
            check(grant.capabilities == setOf(IrohPeerCapabilities.ADMIN_FULL) && grant.agentIds == setOf(agent.value))
        }
    }

    suspend fun checkDidNotMove(seed: PhoneSeed) {
        val source = host.route().host().placement(seed.agent)
        val desktopView = desktop.route().host().placement(seed.agent)
        check(source.confirmsHolder(seed.agent, seed.start))
        check(!desktopView.confirmsHolder(seed.agent, seed.start))
        check(desktopView.placement?.epoch?.let { it == seed.start } != false)
        checkSourceUnchanged(seed, seed.memoryTip)
    }

    private fun checkSourceUnchanged(seed: PhoneSeed, expectedTip: String) {
        check(pair.host.phoneHistory(seed.runtime) == seed.history)
        check(pair.host.phoneMemoryTip(seed.agent) == expectedTip && pair.host.marker(seed.agent) == seed.marker)
        check(pair.host.log.readLines().none { seed.continuation in it })
    }

    suspend fun requireMoved(seed: PhoneSeed, send: suspend (String) -> Unit) {
        var move = observe(seed)
        while (move == null) {
            delay(200.milliseconds)
            move = observe(seed)
        }
        verifyTurn(seed, move, "holder_chooser", send)
    }

    private suspend fun observe(seed: PhoneSeed): PhoneMove? {
        val source = host.route().host()
        val target = desktop.route().host()
        val epoch = source.placement(seed.agent).redirectedEpoch(seed.agent) ?: return null
        check(epoch.n > seed.start.n && epoch.claimant == target.core.hex)
        if (!target.placement(seed.agent).confirmsHolder(seed.agent, epoch)) return null
        check(source.session.verifiedHolder(seed.agent, target.session, epoch, source.core.hex) === target.session)
        check(target.currentModel(seed.agent) == "profile/check")
        check(pair.desktop.phoneHistory(seed.runtime).take(seed.history.size) == seed.history)
        // The move snapshots dirty MemFS and may commit it before transferring it.
        val snapshotTip = pair.host.phoneMemoryTip(seed.agent)
        check(pair.desktop.phoneMemoryTip(seed.agent) == snapshotTip) { "Desktop did not receive the source memory snapshot" }
        check(pair.desktop.marker(seed.agent) == seed.marker)
        return PhoneMove(epoch, snapshotTip)
    }

    private suspend fun verifyTurn(seed: PhoneSeed, move: PhoneMove, route: String, send: suspend (String) -> Unit) {
        val continuation = seed.continuation
        send(continuation)
        val updated = pair.desktop.phoneHistory(seed.runtime)
        check(updated.take(seed.history.size) == seed.history)
        check(updated.drop(seed.history.size).count { continuation in it } == 1)
        check(pair.desktop.log.readLines().single { continuation in it }.contains(seed.marker))
        checkSourceUnchanged(seed, move.memoryTip)
        check(pair.desktop.phoneMemoryTip(seed.agent) == move.memoryTip && pair.desktop.marker(seed.agent) == seed.marker)
        check(desktop.route().host().placement(seed.agent).confirmsHolder(seed.agent, move.epoch))
        IrohSecretKeyStores.writeOwnerOnly(pair.trial.resolve("verified").toPath(),
            "source_redirect=true\ntarget_holder=true\nepoch=${move.epoch.n}\n" +
                "profile=true\nhistory_prefix=true\nmemory_tip=true\nmarker=true\n" +
                "destination_turn=true\nsource_unchanged=true\nturn_route=$route\n")
        println("SCRATCH_PHONE_VERIFIED: source redirect, target holder, profile, history, memory and authenticated Desktop turn")
    }
}

private suspend fun verifyController(network: ScratchPhoneNetwork, fixture: PhoneFixture, seed: PhoneSeed) {
    val scoped = verifyScopedDenial(network, fixture, seed)
    val adminKey = IrohSecretKeyStores.generateKeyBytes()
    val admin = ScratchPhonePairing(adminKey, network)
    check(scoped != admin.signer.value)
    checkNotPreauthorized(network, fixture.pair, adminKey)
    fixture.mintLinks(scopedAgent = null)
    val (sourceHost, targetHost) = fixture.confirmBoth(admin, scopedAgent = null)
    fixture.checkScopedGrant(scoped, seed.agent)
    withController(network, adminKey) { channel ->
        val source = connectController(channel, sourceHost, admin.confirmedHosts)
        check(source.host().core.hex == fixture.pair.host.id)
        val target = CoreNodeId(fixture.pair.desktop.id)
        val picker = source.create(seed.agent, this)
        launch { picker.state.collect {} }
        val holder = checkNotNull(source.holder(seed.agent, ConversationId(seed.runtime.conversationId), this))
        val unrelated = ConversationId("unrelated-${UUID.randomUUID()}")
        val rows = checkNotNull(ca.oculair.baken.data.feed.channel.channelFeedRows(
            channel, seed.agent, ConversationId(seed.runtime.conversationId),
        ))(this)
        rows.first { it != null }
        try {
            check(picker.state.first { !it.loading }.selectable(target)) { "The shared app picker did not enable Move now" }
            println("SCRATCH_PHONE_CHECK: paired controller sees Desktop / Move now enabled")
            picker.choose(target, ExecutionAction.MOVE_NOW)
            fixture.requireMoved(seed) { text ->
                if (!holder.attachTo(targetHost.nodeId)) {
                    diagnoseHolderAttachment(channel, admin, seed, targetHost.nodeId)
                }
                check(channel.attachedFeeds.feedTransport(seed.agent to unrelated).first() === channel)
                channel.continueViaHolder(holder, text)
                check(kotlinx.coroutines.withTimeoutOrNull(10_000) {
                    rows.first { items ->
                        val messages = items.orEmpty().asReversed().flatMap { it.messagesInOrder() }
                        messages.filter {
                            it.role == "user" || (it.role == "assistant" && it.content.isNotBlank())
                        }
                            .map { it.role to it.content } == listOf(
                                "user" to "Save the move check marker in your memory",
                                "assistant" to "MOVE_CHECK_OK",
                                "user" to text,
                                "assistant" to "MOVE_CHECK_OK",
                            )
                    }
                } != null) { "The attached feed did not show exactly the seed and continuation exchanges: " +
                    rows.value.orEmpty().asReversed().flatMap { it.messagesInOrder() }.map { it.role to it.content } }
            }
            holder.detach()
            withTimeout(10_000) {
                rows.first { items -> items != null && items.none { item ->
                    item.messagesInOrder().any { it.content == seed.continuation }
                } }
            }
            check(picker.state.first { !it.moving }.failure == null) { "Move now failed" }
        } finally {
            holder.detach()
        }
    }
}

private suspend fun verifyScopedDenial(network: ScratchPhoneNetwork, fixture: PhoneFixture, seed: PhoneSeed): String {
    val key = IrohSecretKeyStores.generateKeyBytes()
    checkNotPreauthorized(network, fixture.pair, key)
    val scoped = ScratchPhonePairing(key, network)
    fixture.mintLinks(scopedAgent = seed.agent)
    val (sourceHost, _) = fixture.confirmBoth(scoped, scopedAgent = seed.agent)
    withController(network, key) { channel ->
        val source = connectController(channel, sourceHost, scoped.confirmedHosts)
        check(source.host().core.hex == fixture.pair.host.id)
        channel.requirePermissionDenied("node.placement.get", Json.encodeToString(AgentRequest(seed.agent.value)))
        val move = MoveRequest(seed.agent.value, fixture.pair.desktop.id)
        channel.requirePermissionDenied("node.agent.move", Json.encodeToString(move))
    }
    fixture.checkDidNotMove(seed)
    println("SCRATCH_PHONE_CHECK: scoped signer received permission_denied for placement and move; source epoch unchanged")
    return scoped.signer.value
}

private suspend fun IrohChannelTransport.requirePermissionDenied(method: String, body: String) {
    val response = adminRpc(method, "", body)
    check(!response.success && response.result == null && response.error == "permission_denied") {
        "Scoped signer did not receive exact permission_denied from $method"
    }
}

private suspend fun checkNotPreauthorized(network: ScratchPhoneNetwork, pair: ScratchPair, key: ByteArray) = coroutineScope {
    val endpoint = network.endpoint(key)
    try {
        for (member in listOf(pair.host, pair.desktop)) {
            val ticket = member.dir.resolve("ticket").readText()
            val refusal = runCatching { openRemoteNodeSession(endpoint, ticket, controllerConfig(ticket), this) }
            refusal.getOrNull()?.close("unexpected_auth")
            check(refusal.exceptionOrNull() is IrohAuthFailure) { "The fixture signer was not denied before pairing" }
        }
    } finally {
        withContext(NonCancellable) { endpoint.release() }
    }
    println("SCRATCH_PHONE_CHECK: both endpoints denied the fixture signer before confirmation")
}

private suspend fun withController(
    network: ScratchPhoneNetwork,
    key: ByteArray,
    use: suspend CoroutineScope.(IrohChannelTransport) -> Unit,
) = coroutineScope {
    val viewJob = SupervisorJob(coroutineContext[kotlinx.coroutines.Job])
    val view = CoroutineScope(coroutineContext + viewJob)
    val dialer = IrohDialer(
        view, FixedIrohSecretKeyStore(key), onConnectionLost = { _, _ -> },
        bindEndpoint = { secret, _ -> network.endpoint(secret) }, remoteSessions = remoteNodeSessions,
    )
    val channel = IrohChannelTransport(view, testDialer = { dialer.dial(it) })
    try {
        view.use(channel)
    } finally {
        withContext(NonCancellable) { try { channel.close() } finally { viewJob.cancelAndJoin() } }
    }
}

private suspend fun ConversationHolder.attachTo(endpoint: String): Boolean {
    val prompt = checkNotNull(state.first { it != null })
    check(prompt.endpoints == listOf(endpoint) && prompt.selected == null) {
        "Holder chooser did not offer only the confirmed Desktop"
    }
    println("SCRATCH_PHONE_CHECK: holder chooser offered only confirmed Desktop")
    select(endpoint)
    val attached = checkNotNull(state.first { it?.selected == endpoint || it?.error == true })
    if (attached.selected != endpoint || attached.error) return false
    println("SCRATCH_PHONE_CHECK: holder chooser verified the authenticated Desktop attachment")
    return true
}

/** A failed chooser must stay red; retry only for a credential-free location, never to submit. */
private suspend fun diagnoseHolderAttachment(
    channel: IrohChannelTransport,
    pairing: ScratchPhonePairing,
    seed: PhoneSeed,
    target: String,
): Nothing {
    val handle = checkNotNull(channel.readyHandle.first())
    val origin = HolderOrigin(channel, handle, pairing.confirmedHosts, seed.agent, ConversationId(seed.runtime.conversationId))
    val epoch = checkNotNull(origin.redirect())
    val destination = origin.options(origin.receipts.first()).single { it.nodeId.value == target }
    var reached = false
    val detail = try {
        origin.attach(destination, epoch) { reached = true }
        if (reached) "retry reached verified attachment" else "endpoint borrow returned without attaching"
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        val location = failure.stackTrace.firstOrNull { it.className.startsWith("ca.oculair.baken.") }
        val directState = try {
            directAttachmentState(channel, origin, destination.dialAddress)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (probe: Exception) {
            "direct probe failed (${probe.javaClass.simpleName})"
        }
        "${failure.javaClass.simpleName} at ${location?.fileName}:${location?.lineNumber}; $directState"
    }
    error("Holder chooser could not verify Desktop attachment ($detail)")
}

private suspend fun directAttachmentState(
    channel: IrohChannelTransport,
    origin: HolderOrigin,
    address: String,
): String = coroutineScope {
    val primary = checkNotNull(channel.hostNodeId)
    channel.withPairedEndpoint(primary, origin.agent.value) { endpoint, valid, _, _ ->
        val dialer = NodeSessionDialer(pairedCarrier(endpoint, this), NodeAddress(address), this)
        val secondary = IrohChannelTransport(this, directDialer = DirectAppServerDialer { config ->
            check(valid())
            dialer.dial(config)
        })
        try {
            val config = controllerConfig(address)
            secondary.connect(config.baseShimUrl, config.token, config.deviceId, config.clientVersion)
            val candidate = checkNotNull(secondary.readyHandle.first())
            "direct candidate alive=${candidate.isConnectionAlive}, " +
                "host id missing=${secondary.hostNodeId == null}, ticket has URL scheme=${candidate.ticket.startsWith("iroh://")}"
        } finally {
            withContext(NonCancellable) { secondary.close() }
        }
    } ?: "direct probe could not borrow source endpoint"
}

private suspend fun IrohChannelTransport.continueViaHolder(holder: ConversationHolder, text: String) = coroutineScope {
    val terminal = async(start = CoroutineStart.UNDISPATCHED) { events.first { it is ServerFrame.TurnDone } }
    val accepted = CompletableDeferred<Unit>()
    holder.send(text) { accepted.complete(Unit) }
    val done = terminal.await() as ServerFrame.TurnDone
    check(done.status == "completed" && !done.lossy) { "Attached Desktop turn ended: ${done.status}" }
    accepted.await()
}

private fun controllerConfig(dialAddress: String) = IrohConnectConfig("iroh://$dialAddress", "", "scratch-phone-verifier", "1")

private suspend fun connectController(
    channel: IrohChannelTransport,
    host: PairedHost,
    confirmations: ConfirmedHostSession,
): PairedRoute {
    val config = controllerConfig(host.dialAddress)
    channel.connect(config.baseShimUrl, config.token, config.deviceId, config.clientVersion)
    val handle = checkNotNull(channel.readyHandle.first { it != null })
    check(channel.hostNodeId == host.nodeId)
    return PairedRoute(channel, handle, confirmations)
}

private fun ExecutionPickerState.selectable(target: CoreNodeId) = target(target)?.action(ExecutionAction.MOVE_NOW)?.enabled == true

private fun Member.phoneMemoryTip(agent: AgentId) = backend.resolve("memfs/${agent.value}/memory/.git/refs/heads/main")
    .readText().trim().also { check(it.matches(Regex("[a-f0-9]{40}"))) }

private fun Member.marker(agent: AgentId) = backend.resolve("memfs/${agent.value}/memory/move_check.md").readText().trim()

private fun Member.phoneHistory(runtime: AppServerRuntimeScope): List<String> {
    val key = "conversation:${runtime.conversationId}".encodeToByteArray()
    val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(key)
    return backend.resolve("conversations/$encoded/messages.jsonl").readLines()
}

private fun ScratchPair.deletePhoneTickets() {
    listOf(host, desktop).forEach { member ->
        listOf("ticket", "pair.link").forEach { member.dir.resolve(it).delete() }
    }
}

private fun ScratchPair.abortPhone() {
    try { close() } finally { deletePhoneTickets() }
}
