# Voice endpoint v2: host-mediated hands-free turns and live calls

Status: **PROPOSED contract, written first (epic letta-mobile-jmi80, stage H1).** Three workers build against this text:
the host handler, the client engines and the live call. Fixtures and per-method specs follow in later commits; until
then this document and the Kotlin wire types in `data/voice/host/v2/` are the contract.

Extends [voice endpoint v1](voice-endpoint-v1.md) under its coexistence rules: a **new capability family
`voice_endpoint_v2`**, new method names `voice.v2.*`, served beside v1 for at least one release. A client picks the
highest family both sides advertise. v1 (shared speech-server setup, `voice.transcribe`, `voice.speech`) is unchanged and
stays the cascade-mode and fallback path.

Kotlin: wire types and seam interfaces in `android-compose/sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/voice/host/v2/`
(core, settings, wake, device), `.../v2/turn/` (hands-free turn), `.../v2/live/` (live call, call-stream codec).

## Who owns what

| Owner | Owns |
| --- | --- |
| **Client** (phone, desktop) | Microphone and speaker, on-device wake detection over the armed phrases, endpointing (the ear), on-device speech recognition (Nucleus `speech-recognition`), playback, honest playback acks, gestures, ringing, per-device wake sensitivity and calibration. |
| **Host** (Iroh wrapper / App Server) | Device identity (the paired peer), active-device fencing (liveness is the connection), conversation binding, turn creation in the canonical journal, call lifecycle and auto-end, consent, voice-host credentials, busy arbitration, the wake-phrase catalog and assignments, primary agent. |
| **Voice host** (sidecar / duplex server) | Stateless engines behind a host-minted session: speech to text, typed decisions, fast lookup, grounding, speech synthesis, the duplex model, barge-in, the playback ledger, the guardrail. Never reached by a client. |

Consequences the contract enforces:

- The client never sends a device id, a lease epoch, a heartbeat, a persona, a voice-host URL or a credential. The host
  derives the device from the authenticated peer (`authenticated_endpoint_id`, the paired node id).
- No client timers in the alpha. English acknowledgement, confirmation and timer phrasing stays server-side (the host
  sends `text` and speech; the client never composes a sentence).
- Every voice turn is a turn in a conversation of the bound agent, recorded in the host's journal
  ([conversation feed v1](conversation-feed-v1.md)). There is no voice-only transcript store and no carry-over line.
- No sidecar internals reach a client: no sampling knobs, seeds, `0x09` seed frames, `/api/tune`, `/api/trace`,
  diagnostics, build info, internal tokens or voice-host addresses.

## Transport, discovery and auth

- Control and turn methods are `admin_rpc` methods with the v1 envelope. Streamed methods (`voice.v2.turn.start`,
  `voice.v2.turn.rejoin`, `voice.v2.wake.asset`) follow the `voice.speech` pattern: one `admin_rpc` frame, `admin_rpc_stream`
  frames with `seq` from 0 without gaps, a final `admin_rpc_response`; valid only on a request bi-stream of its own
  (`voice.invalid_request` on the control channel); the client keeps its send half open as the cancel channel
  (`admin_rpc_cancel`, finishing or resetting it, or a dropped connection all cancel).
- **Capability** `voice_endpoint_v2`, advertised through `AdminRpcRouter.featureCapabilities` by a host that serves every
  v2 method. Without it the client has no hands-free mode and uses v1 or its local setup; it never guesses.
- Fields are snake_case. Readers ignore unknown fields and map unknown enum values to the type's `UNKNOWN`; writers omit null
  optional fields. `contract_version` is `2` in status and write messages.
- **Authorisation** (the transport refuses before dispatch with `{"success":false,"error":"forbidden","capability":"<needed>"}`):

| Method | Capability | Streamed | Purpose |
| --- | --- | --- | --- |
| `voice.v2.settings.get` | `chat.read` | no | Primary agent, wake assignments, call and triage facts |
| `voice.v2.settings.set` | `admin.full` | no | Write primary agent and wake assignments (host-owned, every device agrees) |
| `voice.v2.wake.catalog` | `chat.read` | no | The wake-model catalog |
| `voice.v2.wake.asset` | `chat.read` | yes | Bytes of one catalog model |
| `voice.v2.device.state` | `chat.read` | no | This device's standing: active, standby or none |
| `voice.v2.device.select` | `chat.send` | no | Make this device the active one |
| `voice.v2.device.release` | `chat.send` | no | Stop being the active one |
| `voice.v2.turn.start` | `chat.send` | yes | One hands-free turn |
| `voice.v2.turn.cancel` | `chat.send` | no | Cancel a turn by id (from any stream of the same peer) |
| `voice.v2.turn.rejoin` | `chat.send` | yes | Re-attach to a turn after a reconnect |
| `voice.v2.live.start` | `chat.send` | no | Open a live call; returns where the audio stream is |
| `voice.v2.live.end` | `chat.send` | no | End a live call |
| `voice.v2.live.state` | `chat.read` | no | The current call of this device, if any (reconnect) |

Reads mirror v1 reads (`chat.read`); the two settings writes are `admin.full` like `voice.setup.set` because they change what
every device does. Everything that makes the agent act for the person is `chat.send`, the capability that already lets a
device send a message. A turn also requires the consent below.

## Settings (host-owned)

`voice.v2.settings.get` result:

```json
{"contract_version": 2, "revision": "s-7", "primary_agent_id": "agent-a",
 "wake_assignments": [{"agent_id": "agent-a", "model_id": "hey_alba"}, {"agent_id": "agent-b", "model_id": "computer_v2"}],
 "catalog_revision": "c-3",
 "triage": {"input": "text"},
 "live": {"available": true, "seed_audio": "when_requested"},
 "consent": {"audio_for_transcription": true, "text_for_synthesis": true}}
```

- **Primary agent** (`primary_agent_id`): the default wake target when no chat is open, user-configured. Null until set; with
  no primary agent and no resolvable target a turn is `voice.v2.no_target`.
- **Wake assignments**: `agent_id -> model_id`, a whole-list replace like `grants` in v1. **One phrase maps to at most one
  agent** (a repeated `model_id` is `voice.invalid_request`); an agent has at most one phrase. The generic default phrase maps
  to the primary agent: the host treats the catalog entry flagged as default (first non-dev-only entry, else the assignment of
  the primary agent) as the primary agent's if it has none. A `model_id` not in the catalog is `voice.invalid_request`.
  The client arms exactly the set of assigned `model_id`s (at most `MAX_PHRASES` = 8; more is `voice.invalid_request`).
- `settings.set` params: `{"primary_agent_id"?, "wake_assignments"?, "expected_revision"?}`; a missing field is unchanged,
  clearing the primary agent is the explicit `clear_primary_agent: true`. Stale revision is `voice.revision_conflict`.
  The result is the new settings. Writes push nothing; other devices re-read when they notice `revision` change on
  reconnect or via the device frame's `settings_revision`.
- **Per device, never on the host**: sensitivity, calibration and the armed on/off switch. The catalog's
  `default_sensitivity` is only a suggestion.
- `triage.input` says what the decision model needs: `"text"` (it reasons over the transcript; the default) or
  `"audio"` (it needs the audio of every turn, for example acoustic addressee detection). See *Which turns send audio*.
- `live.seed_audio`: `"none"`, `"when_requested"` (the host asks for the triaged turn's audio only when it escalates to a
  call) or `"always"`.

### Wake catalog (`voice.v2.wake.catalog`)

```json
{"contract_version": 2, "revision": "c-3",
 "entries": [{"model_id": "hey_alba", "label": "Hey Alba", "sha256": "<64 lowercase hex>", "size_bytes": 206975,
              "default_sensitivity": 0.2, "licence": "Community model (personal use)", "dev_only": true}]}
```

Entry fields: `model_id` (`[A-Za-z0-9][A-Za-z0-9_.-]{0,63}`, the stable identity; saved assignments use it, never the label),
`label`, `sha256` and `size_bytes` of the exact model bytes, `default_sensitivity` (0..1), `licence`, `dev_only` (true for
non-commercial models: a client offers them only in a dev build; the host never marks a non-commercial model `dev_only: false`).
This replaces the `<origin>/wakeword/catalog.json` document: the catalog is a host method, bytes are a host asset. The
client pins only the shared mel and embedding models; every phrase model is verified against `sha256` and `size_bytes`
before use. The session returns raw scores and the on-device listener gates by the per-device sensitivity.

### Wake model bytes (`voice.v2.wake.asset`, streamed)

Params `{"model_id": "hey_alba"}`. Frames: `{"event":"asset","offset":0,"bytes":"<base64>"}` of at most 64 KiB of model
bytes each, `offset` the byte position (gap-free), then a final response `{"model_id","size_bytes","sha256"}`. Unknown id:
`voice.v2.unknown_model`. The client resumes with `"from_offset"`. The host serves only catalog entries.

## Device: active-device fencing

Exactly one device per host user is active; the host keys it by the paired peer, never by a client-chosen id.

- `voice.v2.device.select` `{"takeover": true}` makes this peer the active device. Without `takeover`, selecting while
  another peer is active is `voice.v2.standby`. The alpha sends `takeover: true`. A device becomes active only through an
  explicit act (hands-free switched on, tap to ask, talk live), never by hearing a wake phrase first.
- A device that is not active must not start a turn or call: `voice.v2.standby` (retryable: no). Armed standby devices stay
  silent: no chime, no upload.
- **Liveness is the connection.** When the active peer's connection drops, the host marks no device active after
  `device_grace_ms` (host constant, 20 s) unless the peer reconnects. There is no heartbeat, lease epoch or renew call.
- Choosing another device fences the old one: its running turn is cancelled (`voice.cancelled` with reason `fenced` in its
  stream) and its live call is ended with `ended` reason `device_changed`.
- Push on the control channel, a frame the client ignores if it does not know:

```json
{"type": "voice_v2_device", "state": "standby", "reason": "taken_over", "settings_revision": "s-7"}
```

`state`: `active`, `standby`, `none`; `reason`: `selected`, `taken_over`, `disconnected`, `released`, `fenced`. `device.state` returns
the same fields (`{"state","settings_revision"}`) and is how a client learns its standing at connect. The frame never names
the other device.

## Hands-free turn

### Which turns send audio

Speech recognition stays **on the device that can do it**. The contract sends audio to the host only in these cases, and
says so in the settings the client already read:

| Case | Sends | Why |
| --- | --- | --- |
| Device has a local recogniser (Nucleus `speech-recognition` on Android; the platform recogniser elsewhere) and `triage.input` is `"text"` | **text** (`input.kind: "text"`) | No audio leaves the device. The decision model reasons over the transcript. |
| Device has no usable local recogniser | **audio** (`input.kind: "audio"`), needs the v1 audio grant | The host transcribes through the voice host. The device-side acknowledgement of v1 consent applies. |
| `triage.input` is `"audio"` | **audio**, optionally with the local `text` as a hint | The server's triage needs the audio. |
| The turn escalates to a live call and `live.seed_audio` is `when_requested` | text now; **audio in `live.start`** (`seed_audio`), only when the `decision` frame says `seed_audio_requested: true` | The duplex model is seeded with the utterance's audio. The ear still holds the capture (`CapturedAudioHandle`). |

Audio is a mono 16-bit PCM WAVE, at most 1 MiB and 30 s (the v1 transcribe limits), 24 kHz when it will seed a call. Follow-up
turns inside the bounded follow-up window (`follow_up.of_turn`) are the same rule. Audio is never persisted by the host
(see Privacy).

### `voice.v2.turn.start` (streamed)

Request params:

```json
{"turn_id": "voice-6f1c", 
 "target": {"wake_model_id": "hey_alba", "focus": {"agent_id": "agent-a", "conversation_id": "conv-1"}},
 "input": {"kind": "text", "text": "what's happening in Toronto this weekend", "language": "en"},
 "follow_up": {"of_turn": "voice-6f0a"}}
```

- `turn_id` is minted by the client (`voice-<uuid>`) and is **the idempotency key and the journal turn id** (the client
  message id of the prompt in the feed). Starting the same `turn_id` again while it is running or done within 5 minutes
  attaches to the first turn (`accepted.duplicate: true`); it never dispatches twice. Reusing an id with different input is
  `voice.invalid_request`.
- `target`: exactly one of `wake_model_id` (the phrase that fired; the host resolves it to an agent through the assignments,
  the generic default phrase to the primary agent) or `agent_id` (tap to ask: the named agent; none: the primary agent).
  `focus` is optional: the agent and conversation of the chat the client currently has focused. **Conversation binding** is the
  host's: if `focus.agent_id` equals the resolved agent the turn goes to `focus.conversation_id`; otherwise to that agent's
  **dedicated voice conversation**, created on first use and reused (PM default; revisit on device). A phrase that resolves to
  no agent is `voice.v2.unknown_phrase`.
- `input`: `{"kind":"text","text"}` or `{"kind":"audio","audio":"<base64 wav>","text"?}` plus optional `language`.
- Text is at most 4096 characters (v1 limit); audio per above, with `frame_part` continuation for large frames.

Stream frames (`admin_rpc_stream`, `seq` from 0), in this order where they occur:

| `event` | Fields | Meaning |
| --- | --- | --- |
| `accepted` | `turn_id`, `agent_id`, `conversation_id`, `duplicate` | The turn exists in the journal of that conversation. First frame, always. |
| `transcript` | `text` | Only for audio input: what the host recognised. Display; the journal already holds it. |
| `decision` | `route`, `seed_audio_requested`? | Typed outcome of triage: `ignore` (not addressed or no words), `answer` (direct), `lookup` (the grounded fast path), `quick_action`, `escalate` (live call). |
| `quick_action` | `action` | A typed result, see below. Replaces the reply for a quick action. |
| `reply_text` | `role`, `segment`, `text` | A piece of reply text, `role` `ack` (a short acknowledgement the host chose, English), `answer` or `confirmation`; `segment` counts sentences from 0. |
| `speech_format` | `sample_rate_hz`, `channels`, `sample_format` | Once before the first `speech_audio`: PCM s16le. |
| `speech_audio` | `segment`, `sample_position`, `pcm` | Whole sample frames of the reply speech (at most 64 KiB), `sample_position` the **integer** sample index of its first sample counted from the start of this turn's speech. |

`ignore` ends the turn with no audio and no journal reply row (the host closes the turn as ignored). For `escalate` the stream
ends after `decision` (and optionally an `ack`); the client then calls `voice.v2.live.start` with the same `turn_id`.

The final response:

```json
{"type": "admin_rpc_response", "request_id": "r1", "success": true,
 "result": {"turn_id": "voice-6f1c", "conversation_id": "conv-1", "agent_id": "agent-a", "outcome": "answered",
            "speech_samples": 96000}}
```

`outcome`: `answered`, `ignored`, `quick_action`, `escalated`, `agent_unavailable` (the bound agent did not answer in time; the
turn stays in the journal and its answer, if it arrives, is a normal journal row, not spoken). `speech_samples` totals the
`speech_audio` samples. The delegation path is host to voice host to the bound agent; **no client delegate frames exist**.

**Typed quick actions.** `action` is `{"kind": <enum>, "label"?, "seconds"?, "at_epoch_ms"?, "target_label"?}` with `kind`
`timer_set`, `timer_cancel`, `timer_status`, `alarm_set`, `reminder_set`. The spoken confirmation arrives as `reply_text`
`confirmation` plus speech, never composed by the client. Who *owns* the timer (host or device) is an open question; in the
alpha there are no client timers, so the host owns them and the typed result is informational.

**Cancel.** Any of: `admin_rpc_cancel` on the request stream, finishing or resetting the send half, a failed host write, a
dropped connection **with no rejoin within 10 s**, or `voice.v2.turn.cancel`. Within 250 ms the host stops writing audio,
cancels upstream work including the bound agent's run (`abort_message`), writes the final `voice.cancelled` response and
records the turn closed in the journal. The client stops playback at once and never plays frames after it cancelled.
A dropped connection does **not** cancel at once: the turn keeps running for 10 s so a rejoin can attach.

**Rejoin** (`voice.v2.turn.rejoin`, streamed): params `{"turn_id", "after_seq": n}`. The host replays the retained non-audio
frames with `seq` greater than `after_seq` (retained for the turn's life plus 5 minutes, at most 256 frames), then continues live.
Speech audio is **not replayed** (memory ring only, at most 60 s, then dropped; audio is never persisted): replayed audio
frames are replaced by a `speech_gap` event `{segment, from_position, to_position}` so the client knows what it missed. Unknown or
expired turn: `voice.v2.unknown_turn`. A turn of another peer is `voice.v2.unknown_turn` too.

**Busy arbitration.** One turn or call at a time per host user across devices. A turn start while another turn or a call runs
is `voice.busy` (retryable). A turn whose device is not active is `voice.v2.standby`. The voice host's own capacity limits also surface as
`voice.busy`.

## VoiceDecisionModel: the seam

The triage engine is replaceable. The shared interface `VoiceDecisionModel` (in `data/voice/host/v2/turn/`) is:

```kotlin
interface VoiceDecisionModel { suspend fun decide(request: VoiceDecisionRequest): VoiceDecisionOutcome }
```

`VoiceDecisionRequest` is the utterance text (and, only when `triage.input` is `audio`, a handle to the audio), the
bounded follow-up context, the bound agent and whether a live call is possible. `VoiceDecisionOutcome` is the typed route
(`Ignore`, `Answer`, `Lookup`, `QuickAction`, `Escalate`) the `decision` frame carries. The host implements it in front of the voice
host's typed-question model (today Jev: `addressed`, `needs_dialogue`, `needs_lookup`, `needs_agent`, and the action
decider); the route table (quick action first, then timer status, then addressed below 0.5 is ignore, then needs-dialogue
escalates, then lookup, then a self-contained question, otherwise small talk escalates) is host-internal. Clients never
implement it except as a test double; the client side of the seam is the engine that maps `decision` frames onto the voice
loop (`VoiceUtterance.immediateReply`, `VoiceDecision.AnsweredByEar` / `Act`, and a new escalate-to-call decision).

## Live call

A live call is a duplex speech-to-speech session with the bound agent's voice, started from a triaged turn or directly.

### `voice.v2.live.start` (control method)

Params `{"turn_id"?, "target"?, "seed_audio"?}`: `turn_id` seeds the call with the triaged turn (its transcript is already in the
journal; the host holds the decision); without it a `target` as in `turn.start` starts a call cold. `seed_audio` is the base64
24 kHz WAV of the utterance, sent **only** when the decision frame said `seed_audio_requested`. The host checks, in order:
the device is active (`voice.v2.standby`), consent, busy (`voice.busy` when a call or a turn runs, or the voice host holds its
single session: **busy result**), then mints the voice-host session. Result:

```json
{"call_id": "call-91", "agent_id": "agent-a", "conversation_id": "conv-1",
 "transport": {"alpn": "/letta/voice-call/1", "codec": "opus", "sample_rate_hz": 24000, "channels": 1, "frame_samples": 1920}}
```

The client then opens the audio stream (below) and sends `session.hello` with the `call_id`. If the stream does not open within 10 s the
host ends the call (`ended` reason `setup_failed`). A call is a turn source: what the user and the agent say becomes journal turns of the
bound conversation (the host writes them; the client does not).

`voice.v2.live.end` params `{"call_id", "reason"}` ends it (`ended` reason `client_end`); idempotent. `voice.v2.live.state`
returns `{"call_id"?, "state": "none"|"connecting"|"live"|"ending"}` for a client that restarted mid-call: it may re-open the
audio stream for the same `call_id` within `device_grace_ms` and gets `session.created` again.

### Audio stream: a dedicated ALPN

Call audio rides its own Iroh connection on ALPN **`/letta/voice-call/1`** (the existing ALPNs are `/letta/appserver/0`,
`/letta/a2a/0` and the `meridian/canvas-*` family; this one follows the `/letta/<name>/<n>` form). One bi-stream per call, the
connection accepted only from a peer with an authenticated App Server connection (the canvas rule), the peer must be the active
device that called `live.start`.

Why not an `admin_rpc` stream: audio is continuous and latency-bound, and the admin stream is JSON with base64 (a third
more bytes), one 1 MiB frame cap and shared head-of-line blocking with feed pushes and other control traffic; a dedicated
connection isolates a stalled control stream from the call and lets a call be torn down by closing one connection. Why not a v2
*stream type* on the App Server ALPN: it would need a new per-stream preamble inside the one protocol every host serves, whereas the ALPN is
negotiated by QUIC, refused cheaply by a host that lacks it (capability `voice_endpoint_v2` says it does not), and versioned in its own name
(`/1`). The Iroh frame codec is reused: each frame is length-delimited exactly as `IrohFrameCodec` plain frames (4-byte
big-endian length, then the payload), and the payload is `kind (1 byte) + body`:

| Kind | Dir | Body |
| --- | --- | --- |
| `0x01` audio up | C to H | `position` u64 BE (the sample index of the packet's first sample on the microphone timeline of this call) + one Opus packet (24 kHz mono, 80 ms = 1920 samples) |
| `0x02` audio down | H to C | `position` u64 BE (sample index on the **call stream**, from 0 at call start) + one Opus packet |
| `0x10` control | both | UTF-8 JSON object, see below |

Unknown kinds are ignored, never fatal. There is no application ping; QUIC keepalive and the connection are the liveness.
Raw PCM (`codec: "pcm_s16le"`, kind bodies identical with PCM in place of the packet) is the fallback when a platform lacks Opus; the codec is
named in `live.start`'s result and the client must support the named one or end the call (`voice.v2.unsupported_codec`).

**Positions are integers.** Every position, range and acknowledgement counts **samples at the call's sample rate**
(24 000 Hz), as JSON integers or u64s. There are no float seconds anywhere in the contract (the prototype's `frame_s: 0.08`,
`pos: 12.48` become `frame_samples: 1920`, `position: 299520`).

### Control messages (Realtime-shaped)

JSON objects on kind `0x10` with a `type`, named in the vocabulary of realtime speech APIs where one fits. Host to client:

| `type` | Fields | Meaning |
| --- | --- | --- |
| `session.created` | `call_id`, `epoch`, `sample_rate_hz`, `frame_samples` | Sent once the voice host's session is ready (after prompt load). **The client sends no audio before it.** `epoch` fences acks: an ack with another epoch is ignored. Sent again on a re-open. |
| `input_audio.speech_started` / `input_audio.speech_stopped` | `position` | The host's server-side detection of the user speaking, for the avatar; optional to act on. |
| `response.text.delta` | `turn`, `text` | A piece of text the agent is saying; display only. |
| `response.audio.flush` | `epoch`, `turn`, `from`, `to` | The user's interruption was confirmed: **discard buffered audio in the sample range `[from, to)` immediately** and count it dropped. |
| `conversation.item` | `item` | A typed timeline row (below). |
| `session.end_proposed` | `proposal_id`, `reason`, `grace_ms` | The host proposes ending the call (auto-end). The call ends after `grace_ms` unless the client sends `session.end_cancel`. |
| `session.ended` | `reason` | The call is over. Last message. |
| `error` | `code` | A closed code (below); the call ends after it unless the code says otherwise. |

Client to host:

| `type` | Fields | Meaning |
| --- | --- | --- |
| `session.hello` | `call_id` | First message on the stream. |
| `playback.ack` | `epoch`, `position`, `played`, `dropped`, `buffered` | About every 100 ms of consumed audio and at once on any drop or flush. `position`: samples consumed (played plus dropped or flushed) since call start; `played`: samples actually played; `dropped`: `[{"from","to"}]` sample ranges dropped (underrun, overflow, flush) since the previous ack; `buffered`: samples still buffered. Sent only after `session.created`. |
| `session.end_cancel` | `proposal_id` | The user kept talking or tapped "keep talking"; the proposal is void. |
| `session.end` | `reason` | The user ended the call. |

A client that sends no acks still has a working call; segments then stop at *sent* and interruption offsets are unknown. The
client reports **honestly**: audio cleared on a flush counts as dropped.

**Timeline rows** (`conversation.item`): `{"id": 12, "kind": "lookup"|"action", "phase": <enum>, "turn": 3, "text"?}` with
`phase` one of `checking`, `ready`, `spoken` (queued to the model), `played` (confirmed heard by acks; the only phase that
means the user heard it), `paused`, `resumed`, `interrupted`, `dropped`, `cancelled`, `failed`, `refused` (no evidence; the agent says so).
`turn` is a small integer ordinal in the call, not text; `text` is the answer, only on `ready` and `spoken`, at most 300 characters. A client
ignores kinds and phases it does not know. The host's guardrail activity is internal and has no row.

**Auto-end.** The host classifies the user's closing (typed probability, 0.8 confidence in the alpha), and applies the
conditions the prototype did (confident, not a question, nothing pending, speaker finished, 1.2 s after the goodbye) plus an idle backstop
of 20 s. It sends `session.end_proposed` with `grace_ms` (1750); the **client only cancels**. Reasons: `user_goodbye`, `idle`, `agent_unavailable`,
`device_changed` (these also appear in `session.ended`). The client keeps no end timer and sends no utterance to the host for it:
the host hears the same mic stream.

**Interruption** is entirely the host's decision (tentative pause, resume on a backchannel, confirm after sustained speech or a correction word);
the client keeps streaming the microphone, honours `response.audio.flush` and keeps acking. Hands-free direct answers have no voice barge-in (tap
to stop calls `voice.v2.turn.cancel`).

**Echo.** The client suppresses the wake detector while anything plays and for the **700 ms echo tail** after; Baken's tuned
capture constants apply (900 ms end silence, 160 ms pre-roll), re-tuned on device. On a live call, echo cancellation is the platform's; the contract
carries no echo knobs.

### Call error set

`error.code` on the call stream and the failures of `live.start` use codes from the one family table below; the ones a call can end with are
`voice.busy`, `voice.v2.standby`, `voice.consent_required`, `voice.v2.call_ended`, `voice.v2.unsupported_codec`, `voice.upstream_unreachable`,
`voice.upstream_timeout`, `voice.upstream_bad_response` and `internal`.

## Errors (closed set)

`error` is exactly one of these strings; nothing is appended. v1 codes keep their meaning and retryability
(`voice.not_configured`, `voice.consent_required`, `voice.invalid_request`, `voice.payload_too_large`, `voice.upstream_*`,
`voice.busy`, `voice.revision_conflict`, `voice.cancelled`, `forbidden`, `Unknown method`, anything else is `internal`). v2 adds:

| `error` | Retryable | Meaning |
| --- | --- | --- |
| `voice.v2.standby` | no | This device is not the active one (`select` it first). |
| `voice.v2.no_target` | no | No agent could be resolved: no primary agent set and no agent named. |
| `voice.v2.unknown_phrase` | no | `wake_model_id` is not assigned to any agent. |
| `voice.v2.unknown_model` | no | `model_id` is not in the catalog. |
| `voice.v2.unknown_turn` | no | `turn_id` is not (or no longer) known to this peer. |
| `voice.v2.call_ended` | no | The call is over. |
| `voice.v2.unsupported_codec` | no | The client cannot do the codec the call needs. |

Upstream bodies, voice-host addresses and credentials never appear in an error. Clients map an unknown string to `internal`
and never echo it. `HostVoiceV2ErrorCode.fromWire` mirrors v1's.

## Consent

The v1 grant record is the destination record and is unchanged: `text_for_synthesis` gates every spoken reply (the reply text
is already on the host), `audio_for_transcription` gates any audio the client sends (`input.kind: "audio"`, `seed_audio`, and
the live call's microphone stream, which is audio leaving the device). A turn or call without the needed grant is
`voice.consent_required` and sends nothing. The v1 one-time **device acknowledgement for audio** applies to a live call the first time it is
started from that device, and to any audio turn.

## Privacy and logging

The v1 rules apply and extend to v2: audio (microphone, seed, reply speech), transcripts, reply text and wake scores are never logged,
persisted, cached or put in telemetry; they live in memory for the request or call only. The journal records the turn text as it does for typed chat
(that is the conversation, not a voice store). Loggable: method, error code, request and call ids, durations (time to first
audio, time to decision), route, sample and frame counts, ack and flush counts, cancel reason, end reason. Never loggable:
words, the wake audio, the voice host's internal fields.

## Out of scope for this contract / later

- The host handler, the voice-host adapters (sidecar fixtures become host-side adapter test data) and the client engines: later stages of the epic.
- `voice.v2` **commands in the conversation feed** (send, stop, approve with idempotency keys) are the feed's later stage; v2 turns write
  the journal through the host's own turn producer and move to feed commands when those exist.
- Background listening with the app stopped (D3: foreground-only in the alpha); client-owned timers and alarms (A5 cut);
  training a wake model on the host; per-device settings sync; more than one live call; call recording or transcripts
  beyond the journal; web client; a host-to-client channel for device-owned tools.
- Transport for production beyond the alpha: measured duplex latency over Iroh and relay decides it; the contract's
  `transport` block lets the host name another carrier later without changing the control messages.

## Open questions for the PM

1. **Wake targeting.** Default target is the primary agent; collision rule is one phrase to one agent (built). Should a phrase
   assigned to an agent that is archived or hidden fall through to the primary agent (not built: it is `voice.v2.unknown_phrase`)?
2. **Voice conversation per agent**: a dedicated, reused conversation (built). Alternatives: one new conversation per day, or per call.
3. **Who owns timers**: the host (built for the alpha) or the device (phone alarms when backgrounded)? Typed `quick_action` supports both.
4. **`triage.input: "audio"`**: shipped as a possibility; today's decision model needs text only. Keep the option or drop it?
5. **Auto-end cancel path**: only on the call stream (built). Should `voice.v2.live.end_cancel` exist as a control-method fallback when the
   stream is down? Without it a dead stream means the call ends after `grace_ms`.
6. **Standby grace** `device_grace_ms` = 20 s (the prototype's lease TTL): right for a phone that backgrounds?
7. **Rejoin audio**: replay the last seconds from a memory ring or never (built: never, `speech_gap` instead).
8. **Takeover default**: the alpha always sends `takeover: true`; should production ask the user before taking over a live
   device? The contract allows both.
9. **Codec**: Opus mandatory on Android (MediaCodec, API 29+); is the PCM fallback worth keeping for desktop and web?
10. **Capability split**: one `voice_endpoint_v2` for hands-free and call, or `voice_endpoint_v2_live` so a host without the duplex server serves hands-free only
    (recommended; not built, it would be an additive capability in v2 itself).
