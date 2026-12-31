package ca.oculair.baken.data.node.control.remote

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.MoveRefusedException
import ca.oculair.baken.data.node.control.refusalText
import ca.oculair.baken.data.node.control.AgentAdoption
import ca.oculair.baken.data.node.control.ControlGate
import ca.oculair.baken.data.node.control.ExecutionPickerActions
import ca.oculair.baken.data.node.control.ExecutionPickerInput
import ca.oculair.baken.data.node.control.MoveTargetsResponse
import ca.oculair.baken.data.node.control.confirmsHolder
import ca.oculair.baken.data.node.control.redirectedEpoch
import ca.oculair.baken.data.node.control.profile.AgentProfileActions
import ca.oculair.baken.data.node.control.profile.ProfileSelection
import ca.oculair.baken.data.node.control.MISSING_PROFILES_CODE
import ca.oculair.baken.data.node.core.CoreNodeId
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update

internal data class MoveUpdate(val agent: AgentId, val target: CoreNodeId, val name: String?, val moving: Boolean)

/** An offer is valid only for this agent, this session, these membership heads and this holder epoch. */
internal class PairedActions(
    private val route: PairedRoute,
    private val selected: AgentId,
) : ExecutionPickerActions, AgentAdoption, AgentProfileActions {
    override val offered = MutableStateFlow<CoreNodeId?>(null)
    private val adopting = MutableStateFlow(false)
    private val retries = MutableStateFlow(0)
    private var offer: MoveTargetsResponse? = null
    private val profiles = PairedProfiles(route, selected) { offer }
    override val canCreate: Boolean get() = false

    override suspend fun loadContext(agent: AgentId, target: CoreNodeId) = profiles.loadContext(agent, target)

    override suspend fun applyProfile(agent: AgentId, selection: ProfileSelection) = profiles.applyProfile(agent, selection)

    private var latest = unknown(selected)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun input(): Flow<ExecutionPickerInput> = combine(route.update, retries) { event, _ ->
        event?.takeIf { it.agent == selected }
    }.transformLatest { event ->
        if (event?.moving == true) {
            emit(latest.copy(placement = latest.placement?.copy(state = "moving"), canMove = false))
        } else {
            offered.value = null
            offer = null
            // Paired phones have no placement subscription. Only a moving answer can request another read.
            repeat(MAX_MOVING_READS) { attempt ->
                latest = runCatchingCancellable { load(event) }.getOrElse { unknown(selected) }
                emit(latest)
                val hint = latest.placement?.retryAfterMs ?: return@transformLatest
                if (hint !in 1L..MAX_RETRY_MS || attempt == MAX_MOVING_READS - 1) return@transformLatest
                delay(hint)
            }
        }
    }

    private suspend fun load(event: MoveUpdate?): ExecutionPickerInput {
        val host = when (val read = route.readHost()) {
            is PairedHostVerification.Verified -> read.host
            PairedHostVerification.NoExecutionNode -> return unavailable(selected)
        }
        val placement = host.placement(selected)
        if (placement.placement == null && placement.gate == ControlGate.Ungoverned) {
            if (!adopting.value) offered.value = host.core
            return unknown(selected).copy(placementUnknown = false)
        }
        return placement.movingInput(selected) ?: loadSettled(host, placement, event)
    }

    private suspend fun loadSettled(
        host: PairedHost,
        placement: ca.oculair.baken.data.node.control.PlacementResponse,
        event: MoveUpdate?,
    ): ExecutionPickerInput {
        val epoch = checkNotNull(placement.placement).epoch
        if (placement.confirmsHolder(selected, epoch)) {
            val targets = host.targets(selected, epoch)
            offer = targets
            return inputFor(selected, epoch, targets, null)
        }
        check(placement.redirectedEpoch(selected) == epoch)
        val preview = runCatchingCancellable { host.returnOffer(selected, epoch) }
        offer = preview.getOrNull()
        val refused = preview.exceptionOrNull() as? MoveRefusedException
        val reason = refused?.code?.let(::refusalText)
        return inputFor(selected, epoch, offer, event?.name?.takeIf { event.target.hex == epoch.claimant })
            .copy(returnUnavailable = reason)
    }

    override suspend fun moveNow(agent: AgentId, target: CoreNodeId): Result<Unit> = runCatchingCancellable {
        check(agent == selected)
        val offered = checkNotNull(offer)
        val row = offered.targets.single { it.nodeId == target.hex }
        // After explicit profile assignment the cached row may still have the old refusal.
        // PairedHost.move always rechecks the live holder and refuses any remaining blocker.
        check(row.online && row.check?.reason in setOf(null, MISSING_PROFILES_CODE))
        val previous = route.update.value
        val move = MoveUpdate(agent, target, row.name, moving = true)
        check(previous?.moving != true && route.update.compareAndSet(previous, move))
        try {
            route.host().move(agent, target, offered)
        } finally {
            route.update.value = move.copy(moving = false)
        }
    }

    override suspend fun confirm(host: CoreNodeId): Result<Unit> = runCatchingCancellable {
        check(adopting.compareAndSet(false, true))
        try {
            check(offered.compareAndSet(host, null))
            val paired = route.host()
            check(paired.core == host)
            paired.adopt(selected)
            route.update.value = MoveUpdate(selected, host, null, moving = false)
        } finally {
            adopting.value = false
            refresh(selected)
        }
    }

    override fun refresh(agent: AgentId) = retries.update { it + 1 }

    override suspend fun runNextTurn(agent: AgentId, target: CoreNodeId): Result<Unit> =
        Result.failure(UnsupportedOperationException("No temporary placement"))
}

private const val MAX_MOVING_READS = 6
private const val MAX_RETRY_MS = 5_000L
