package ca.oculair.baken.data.voice.host.v2

import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2ErrorCode
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import ca.oculair.baken.data.voice.host.v2.base.VoiceTurnId
import ca.oculair.baken.data.voice.host.v2.live.LiveSession
import ca.oculair.baken.data.voice.host.v2.live.LiveEndRequest
import ca.oculair.baken.data.voice.host.v2.live.LiveStartRequest
import ca.oculair.baken.data.voice.host.v2.live.LiveStartResult
import ca.oculair.baken.data.voice.host.v2.live.LiveStateResult
import ca.oculair.baken.data.voice.host.v2.turn.TurnRejoinRequest
import ca.oculair.baken.data.voice.host.v2.turn.TurnStartRequest
import ca.oculair.baken.data.voice.host.v2.turn.TurnStreamFrame
import ca.oculair.baken.data.voice.host.v2.turn.TurnSummary
import kotlinx.coroutines.flow.Flow

/** One thing a streamed turn produced: a frame, then at the end the summary. */
internal sealed interface TurnStreamItem {
    /** A frame, in `seq` order. */
    data class Frame(
        /** The frame. */
        val frame: TurnStreamFrame,
    ) : TurnStreamItem

    /** The final response; the last item. */
    data class Done(
        /** The summary. */
        val summary: TurnSummary,
    ) : TurnStreamItem
}

/**
 * The client SPI for the v2 contract: what the hands-free engines and the live call use. The Iroh binding implements it over
 * `HostVoiceLink` (control and turn methods) and the call ALPN (audio); tests use a fake. Failures are `HostVoiceException`
 * (v1 codes) or [HostVoiceV2Exception] (v2 codes). Stopping a collection of a streamed call cancels the request.
 */
internal interface HostVoiceV2Endpoint {
    /** True when the connected host advertises [HostVoiceV2Wire.CAPABILITY]. */
    val isAvailable: Boolean

    /** Reads the host-owned settings. */
    suspend fun settings(): HostVoiceV2Settings

    /** Writes the host-owned settings (admin). */
    suspend fun writeSettings(write: HostVoiceV2SettingsWrite): HostVoiceV2Settings

    /** Reads the wake catalog. */
    suspend fun wakeCatalog(): WakeCatalog

    /** Streams the bytes of one catalog model in order; the caller verifies size and digest. */
    fun wakeAsset(request: WakeAssetRequest): Flow<ByteArray>

    /** This device's standing. */
    suspend fun deviceState(): DeviceState

    /** Makes this device the active one; [takeover] true fences another active device. */
    suspend fun selectDevice(takeover: Boolean): DeviceState

    /** Stops this device being the active one. */
    suspend fun releaseDevice(): DeviceState

    /** Pushed changes of this device's standing. */
    val deviceChanges: Flow<DeviceFrame>

    /** Starts a turn; the flow ends with [TurnStreamItem.Done]. Collecting twice with the same turn id attaches to the first. */
    fun startTurn(request: TurnStartRequest): Flow<TurnStreamItem>

    /** Cancels a turn by id. */
    suspend fun cancelTurn(turnId: VoiceTurnId)

    /** Re-attaches to a turn after a reconnect. */
    fun rejoinTurn(request: TurnRejoinRequest): Flow<TurnStreamItem>

    /** Opens a call: the control method, then the live stream; the session emits `session.created` when ready. */
    suspend fun startCall(request: LiveStartRequest): LiveSession

    /** The result of the control method alone, for a transport binding that opens the stream itself. */
    suspend fun startCallControl(request: LiveStartRequest): LiveStartResult

    /** Ends a call by id. */
    suspend fun endCall(request: LiveEndRequest)

    /** The current call of this device. */
    suspend fun callState(): LiveStateResult
}

/** A v2-only failure. The message names the code only. */
internal class HostVoiceV2Exception(
    /** Why the request failed. */
    val code: HostVoiceV2ErrorCode,
) : Exception("Host voice v2 request failed: ${code.wire}")
