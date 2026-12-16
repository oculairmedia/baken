package com.letta.mobile.data.voice.alba

import com.letta.mobile.data.voice.alba.client.AlbaException
import com.letta.mobile.data.voice.alba.client.AlbaSidecar
import com.letta.mobile.data.voice.alba.client.AlbaSpeechPart
import com.letta.mobile.data.voice.alba.client.LeaseReply
import com.letta.mobile.data.voice.alba.wire.AlbaDeviceId
import com.letta.mobile.data.voice.alba.wire.AlbaJobId
import com.letta.mobile.data.voice.alba.wire.AutoEndReport
import com.letta.mobile.data.voice.alba.wire.JobResponse
import com.letta.mobile.data.voice.alba.wire.LeaseEpoch
import com.letta.mobile.data.voice.alba.wire.LeaseOp
import com.letta.mobile.data.voice.alba.wire.LeaseResponse
import com.letta.mobile.data.voice.alba.wire.LiveTurnResponse
import com.letta.mobile.data.voice.alba.wire.PartialResponse
import com.letta.mobile.data.voice.alba.wire.TriageResponse
import com.letta.mobile.data.voice.alba.wire.TriageRid
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.time.Duration

/** The sidecar's lease, modelled as the real server does (`Lease` in sidecar.py): one owner, a fencing epoch, a TTL. */
class FakeLeaseServer(private val ttlSeconds: Double = 20.0) {
    var owner: AlbaDeviceId? = null
    var epoch = 0L
    private var expiresAt = 0.0
    var now = 0.0
    val log = mutableListOf<String>()

    fun advance(seconds: Double) {
        now += seconds
        if (owner != null && now > expiresAt) owner = null
    }

    private fun state(device: AlbaDeviceId): LeaseResponse {
        val mine = owner == device
        val active = if (mine) "you" else if (owner != null) "other" else null
        return LeaseResponse(
            ok = mine, epoch = if (mine) LeaseEpoch(epoch) else null, active = active,
            ttlSeconds = ttlSeconds, expiresInSeconds = if (owner != null) maxOf(0.0, expiresAt - now) else 0.0,
        )
    }

    fun handle(op: LeaseOp, device: AlbaDeviceId, sent: LeaseEpoch?): LeaseReply {
        log += "${op.wire}:${device.value.takeLast(2)}:${sent?.value}"
        advance(0.0)
        return when (op) {
            LeaseOp.SELECT -> {
                val changed = owner != device
                if (changed) {
                    owner = device
                    epoch += 1
                }
                expiresAt = now + ttlSeconds
                LeaseReply(200, state(device).copy(granted = true, ttlSeconds = ttlSeconds, changed = changed))
            }
            LeaseOp.TURN -> {
                val ok = owner == device && (sent == null || sent.value == epoch)
                if (!ok) {
                    LeaseReply(200, state(device).copy(granted = false, reason = if (owner != null) "standby" else "no_active_device"))
                } else {
                    expiresAt = now + ttlSeconds
                    LeaseReply(200, state(device).copy(granted = true))
                }
            }
            LeaseOp.RENEW -> {
                val ok = owner == device && sent?.value == epoch
                if (ok) expiresAt = now + ttlSeconds
                LeaseReply(if (ok) 200 else 409, state(device).copy(ok = ok))
            }
            LeaseOp.RELEASE -> {
                val ok = owner == device && sent?.value == epoch
                if (ok) owner = null
                LeaseReply(200, LeaseResponse(ok = ok, stale = !ok))
            }
            LeaseOp.STATE -> LeaseReply(200, state(device))
        }
    }
}

/** An [AlbaSidecar] backed by [FakeLeaseServer], with scriptable everything else. */
class FakeSidecar(val lease: FakeLeaseServer = FakeLeaseServer()) : AlbaSidecar {
    var leaseFailure: AlbaException? = null
    var triage: (TriageRid) -> TriageResponse = { TriageResponse(route = "ignore", why = "not_addressed") }
    var triageFailure: AlbaException? = null
    val triaged = mutableListOf<TriageRid>()
    val partials = mutableListOf<Pair<TriageRid, Boolean>>()
    val autoEnds = mutableListOf<AutoEndReport>()
    var liveTurn: LiveTurnResponse = LiveTurnResponse(ending = 0.0)
    val liveTurns = mutableListOf<String>()
    var speech: (String) -> Flow<AlbaSpeechPart> = { emptyFlow() }
    var jobSpeech: Flow<AlbaSpeechPart> = emptyFlow()
    var job: JobResponse = JobResponse(status = "done", answer = "An answer.")
    val spoken = mutableListOf<String>()

    override suspend fun lease(op: LeaseOp, device: AlbaDeviceId, epoch: LeaseEpoch?): LeaseReply {
        leaseFailure?.let { throw it }
        return lease.handle(op, device, epoch)
    }

    override suspend fun partial(rid: TriageRid, device: AlbaDeviceId, epoch: LeaseEpoch, pcm: ByteArray, pause: Boolean): PartialResponse {
        partials += rid to pause
        return PartialResponse(ok = true, spec = true)
    }

    override suspend fun triage(
        rid: TriageRid,
        device: AlbaDeviceId,
        epoch: LeaseEpoch?,
        wav: ByteArray,
        context: String?,
        takeover: Boolean,
    ): TriageResponse {
        triaged += rid
        triageFailure?.let { throw it }
        return triage(rid)
    }

    override suspend fun job(job: AlbaJobId, wait: Duration): JobResponse = this.job

    override fun jobSpeech(job: AlbaJobId, device: AlbaDeviceId, epoch: LeaseEpoch): Flow<AlbaSpeechPart> = jobSpeech

    override fun tts(text: String, device: AlbaDeviceId?, epoch: LeaseEpoch?): Flow<AlbaSpeechPart> {
        spoken += text
        return speech(text)
    }

    override suspend fun liveTurn(device: AlbaDeviceId, epoch: LeaseEpoch, wav: ByteArray, assistantLast: String): LiveTurnResponse {
        liveTurns += assistantLast
        return liveTurn
    }

    override suspend fun autoEnd(report: AutoEndReport) {
        autoEnds += report
    }
}
