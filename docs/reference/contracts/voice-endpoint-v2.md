# Voice endpoint v2: host-mediated hands-free turns and live calls

Status: **PROPOSED contract, written first (epic letta-mobile-jmi80, stage H1).** Three workers build against this text:
the host handler, the client engines and the live session. Fixtures and per-method specs follow in later commits; until
then this document and the Kotlin wire types in `data/voice/host/v2/` are the contract.

Extends [voice endpoint v1](voice-endpoint-v1.md) under its coexistence rules: a **new capability family
`voice_endpoint_v2`**, new method names `voice.v2.*`, served beside v1 for at least one release. A client picks the
highest family both sides advertise. v1 (shared speech-server setup, `voice.transcribe`, `voice.speech`) is unchanged and
stays the cascade-mode and fallback path.

Kotlin: wire types and seam interfaces in `android-compose/sharedLogic/src/commonMain/kotlin/ca/oculair/baken/data/voice/host/v2/`
(settings, wake catalog, device), `.../v2/base/` (names, id and sample types, error codes), `.../v2/turn/` (hands-free turn, decision seam),
`.../v2/live/` (live session: Realtime-shaped events).

## Who owns what

| Owner | Owns |
| --- | --- |
| **Client** (phone, desktop) | Microphone and speaker, on-device wake detection over the armed phrases, endpointing (the ear), on-device speech recognition (Nucleus `speech-recognition`), playback, honest playback acks, gestures, ringing, per-device wake sensitivity and calibration. |
| **Host** (Iroh wrapper / App Server) | Device identity (the paired peer), active-device fencing (liveness is the connection), conversation binding, turn creation in the canonical journal, call lifecycle and consent, the `device_changed` end proposal (other auto-end is the voice server's), voice-host credentials, busy arbitration, the wake-phrase catalog and assignments, primary agent. |
| **Voice host** (speech server, decision model, duplex server) | Stateless engines behind a host-minted session: speech to text, the decision model, fast lookup, grounding, speech synthesis, the duplex adapter, barge-in, the playback ledger, the guardrail. Never reached by a client. |

Consequences the contract enforces:

- The client never sends a device id, a lease epoch, a heartbeat, a persona, a voice-host URL or a credential. The host
  derives the device from the authenticated peer (`authenticated_endpoint_id`, the paired node id).
- No client timers in the alpha. English acknowledgement, confirmation and timer phrasing stays server-side (the host
  sends `text` and speech; the client never composes a sentence). A host that sends a reply's `text` without speech leaves
  the voice to the device: a client with one of its own reads those words aloud as they are.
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
| `voice.v2.live.start` | `chat.send` | no | Open a live call; returns where its Realtime-shaped stream is |
| `voice.v2.live.end` | `chat.send` | no | End a live call |
| `voice.v2.live.state` | `chat.read` | no | The current call of this device, if any (reconnect) |

Reads mirror v1 reads (`chat.read`); the two settings writes are `admin.full` like `voice.setup.set` because they change what
every device does. Everything that makes the agent act for the person is `chat.send`, the capability that already lets a
device send a message. A turn also requires the consent below.

## Settings (host-owned)

`voice.v2.settings.get` result:

```json
{"contract_version": 2, "revision": "s-7", "primary_agent_id": "agent-a",
 "wake_assignments": [{"agent_id": "agent-a", "model_id": "wake_a"}, {"agent_id": "agent-b", "model_id": "wake_b"}],
 "catalog_revision": "c-3",
 "triage": {"input": "text"},
 "live": {"available": true, "seed_audio": "when_requested"}}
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
 "entries": [{"model_id": "wake_a", "label": "Wake phrase A", "sha256": "<64 lowercase hex>", "size_bytes": 206975,
              "default_sensitivity": 0.2, "licence": "Community model (personal use)", "dev_only": true}]}
```

Entry fields: `model_id` (`[A-Za-z0-9][A-Za-z0-9_.-]{0,63}`, the stable identity; saved assignments use it, never the label),
`label`, `sha256` and `size_bytes` of the exact model bytes, `default_sensitivity` (0..1), `licence`, `dev_only` (true for
non-commercial models: a client offers them only in a dev build; the host never marks a non-commercial model `dev_only: false`).
This replaces the `<origin>/wakeword/catalog.json` document: the catalog is a host method, bytes are a host asset. The
client pins only the shared mel and embedding models; every phrase model is verified against `sha256` and `size_bytes`
before use. The session returns raw scores and the on-device listener gates by the per-device sensitivity.

### Wake model bytes (`voice.v2.wake.asset`, streamed)

Params `{"model_id": "wake_a"}`. Frames: `{"event":"asset","offset":0,"bytes":"<base64>"}` of at most 64 KiB of model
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
 "target": {"wake_model_id": "wake_a", "focus": {"agent_id": "agent-a", "conversation_id": "conv-1"}},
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

## Pipeline, not a mode

Hands-free and live voice are **not a new mode or screen**. They are the existing voice mode with a different pipeline selected
behind the existing seams: a server-triage ear and a triage-aware responder on `VoiceLoop` (`VoiceEar`, `VoiceResponder`,
`VoiceMouth`), and a live session behind `AudioCapture` / `AudioPlayer`. The contract names everything by role (pipeline,
decision model, live session), never by a persona. The persona and voice of the agent's speech are the host's business and are
never sent by a client.

## VoiceDecisionModel: the pluggable decision seam

Whether an utterance is for the agent, how to answer it and whether it needs a live call is decided by a **decision model**
behind one seam, `VoiceDecisionModel` (`data/voice/host/v2/turn/`): **typed questions in, probabilities out**.

```kotlin
interface VoiceDecisionModel { suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement }
```

A `VoiceJudgementRequest` is the utterance, the bounded follow-up context and a list of `VoiceQuestion`s (`score`, `choice` or
`yes_no`, each with an id, instructions and criteria); a `VoiceJudgement` maps each question id to a probability (or, for a choice,
a probability per criterion). A pure `VoiceTriagePolicy` turns the probabilities into a `VoiceDecisionOutcome`
(`Ignore`, `Answer`, `Lookup`, `QuickAction`, `Escalate`), which the `decision` frame carries as its `route`, and
`VoiceDecisionOutcome.toVoiceDecision()` maps onto the existing `VoiceDecision` (`Respond`, `Act`) for the loop; ignore and escalate
have no `VoiceDecision` today, and the escalate-to-call decision is a loop addition for the engines worker.

**Host-internal, documented here but not exposed.** The default implementation is **TypeSafe Jev**, reached by the host with the
API key the host already stores as the `typesafe-jev` service credential (see `TypeSafeJevAdapter`, `POST /v1/systemone`,
`servicecredentials`). The key never leaves the host, no client calls Jev, no method of this contract names it, and a missing
or refused credential surfaces to the client only as a `decision` of `answer` with the turn continuing through the agent (the
host's `VoiceJudgement.Unavailable`), never as a Jev error. Another model (a local classifier, another provider) plugs in
by implementing the seam on the host. The default question set and truth table (quick action first, then timer status, then
not-addressed below 0.5 ignores, then needs-dialogue escalates, then lookup, then a self-contained question, otherwise small
talk escalates) is the host's tuning, not a wire fact.

## Live session (Realtime-shaped)

A live call is a duplex speech session with the bound agent. **The client-facing live session is the OpenAI Realtime API's event
shape**, not a bespoke protocol of ours: the host relays Realtime-shaped JSON events over Iroh, so a client engine written for
that shape works against any backend the host puts behind it. The PersonaPlex/Moshi duplex server is the **first adapter** behind
it on the host; its own frames are an adapter concern (see *Adapter notes*), never part of this contract.

### `voice.v2.live.start`, `live.end`, `live.state` (control methods)

`live.start` params `{"turn_id"?, "target"?, "seed_audio"?}`: `turn_id` seeds the call with the triaged turn (its transcript is
already in the journal and the host holds the decision); without it a `target` as in `turn.start` starts a call cold. `seed_audio` is
the base64 24 kHz mono 16-bit WAVE of the utterance, sent **only** when the `decision` frame said `seed_audio_requested`. The host
checks, in order: the device is active (`voice.v2.standby`), the v1 audio consent grant, busy (`voice.busy` while a call or a turn runs, or the adapter
holds its single session), then mints the backend session.

An unseeded call listens first: the host discards only the first model response if it starts before
`input_audio_buffer.speech_started`, including trailing events for that response and its items. Later responses pass
immediately even if speech detection is delayed. Session, error, speech and call lifecycle events still flow immediately.
A seeded call can answer the handoff immediately.

For a cold `live.start`, the client always names the agent in `target.agent_id`,
including before the first reply: use the open chat's agent when there is no reply agent.
If the client omits the agent, the host falls back to its configured `primaryAgentId`;
without either, it refuses with `voice.v2.unknown_phrase`. A seeded call uses the
triaged turn's agent. The JVM contract pins the fresh-chat payload in
[`voice-v2-fresh-live-start.json`](../../../android-compose/sharedLogic/src/jvmTest/resources/voice-v2-fresh-live-start.json).

Result:

```json
{"call_id": "call-91", "agent_id": "agent-a", "conversation_id": "conv-1",
 "transport": {"alpn": "/letta/voice-live/1", "audio_format": "opus", "sample_rate_hz": 24000, "channels": 1}}
```

The client then opens the stream and waits for `session.created`. If the stream does not open within 10 s the host ends the call
(`voice.ended` reason `setup_failed`). What the user and the agent say becomes journal turns of the bound conversation, written
by the host.

`live.end` params `{"call_id", "reason"}` ends the call; idempotent. `live.state` returns `{"call_id"?, "state": "none"|"connecting"|"live"|"ending"}`
for a client that restarted mid-call; it may re-open the stream for the same `call_id` within `device_grace_ms` and gets
`session.created` again.

### The stream: a dedicated ALPN carrying Realtime events

One Iroh connection on ALPN **`/letta/voice-live/1`** (existing ALPNs: `/letta/appserver/0`, `/letta/a2a/0`, `meridian/canvas-*`), one
bi-stream per call, accepted only from a peer with an authenticated App Server connection (the canvas rule), and only from the
active device that called `live.start`. Every frame is one **Realtime event as a UTF-8 JSON object**, length-delimited exactly like
`IrohFrameCodec` plain frames (4-byte big-endian length, then the JSON; at most 1 MiB; audio events carry at most 64 KiB of decoded
audio). There is no other framing, no kind byte and no binary audio: audio travels base64 inside events, as in Realtime.

Why a dedicated ALPN and not an `admin_rpc` stream or a stream type on the App Server ALPN: a call is continuous and latency-bound
and must not share head-of-line blocking, flow control or teardown with feed pushes and control traffic; a separate QUIC connection
isolates it, a host without it refuses it cheaply (it also does not advertise `voice_endpoint_v2`), and its version is in its name.
Only the *carrier* is ours; the *payload* is Realtime's.

Unknown event types and fields are ignored, never fatal. There is no application ping, heartbeat or lease: the connection is the
liveness. The pass-through host advertises `opus` and relays Realtime events to the external voice server without decoding or encoding audio. Set `LETTA_VOICE_LIVE_URL` to the server’s Realtime WebSocket URL (`wss`, or `ws` on loopback). It must accept and emit the same Opus event payloads; the host does not adapt a PCM16-only server.

**Positions are integer samples.** Every position, offset and range counts samples at the session's sample rate from the start of
the stream it belongs to, as JSON integers (`*_sample` fields). Realtime's millisecond fields (`audio_start_ms`, `audio_end_ms`)
become `audio_start_sample` and `audio_end_sample`; this is the one deliberate deviation from Realtime's field names. There are no
float seconds anywhere.

### Events

Client to host:

| Event | Fields | Meaning |
| --- | --- | --- |
| `session.update` | `session: {input_audio_format?, output_audio_format?, turn_detection?}` | Sent once, after `session.created`. Only the audio format (`pcm16`) and `turn_detection` (`{"type":"server_vad"}`, the default, or `{"type":"none"}` for manual commit) are honoured; `instructions`, `voice`, `model`, `tools` and anything else are **ignored**: persona, voice and tools are host-owned. Answered by `session.updated`. |
| `input_audio_buffer.append` | `audio` (base64 pcm16) | Microphone audio in the negotiated format. Sent only after `session.created`. |
| `input_audio_buffer.commit` | none | Manual turn end when `turn_detection` is `none`. |
| `input_audio_buffer.clear` | none | Drop uncommitted audio. |
| `conversation.item.truncate` | `item_id`, `content_index`, `audio_end_sample` | **Barge-in.** The reply item was interrupted: `audio_end_sample` is how many samples of that item's audio the client actually played. The host discards the rest and ends the item there. |
| `response.cancel` | `response_id`? | Stop the current response. |
| `output_audio_buffer.progress` (extension) | `item_id`, `content_index`, `played_sample`, `dropped`: `[{"from","to"}]`, `buffered_sample` | Honest playback report, about every 100 ms of consumed audio and at once on any drop or clear. Optional: without it timeline rows stop at `spoken` and truncation offsets are the client's `audio_end_sample` alone. `dropped` ranges count audio cleared on barge-in as dropped. |
| `voice.end_cancel` (extension) | `proposal_id` | Cancel the host's end proposal. |
| `voice.barge_in.declined` (extension) | `item_id`? | **Not the user.** The speech behind the last `speech_started` was not the enrolled user (another voice, a TV); the client kept playing and did not truncate or cancel. The host lets the response continue (see *Verified barge-in*). |
| `voice.end` (extension) | `reason` | The user ended the call. |

Host to client:

| Event | Fields | Meaning |
| --- | --- | --- |
| `session.created` | `session: {call_id, input_audio_format, output_audio_format, sample_rate_hz, turn_detection}` | The backend session is ready. **No audio before it.** Sent again on a re-open. |
| `session.updated` | `session` | The effective configuration. |
| `input_audio_buffer.speech_started` | `item_id`, `audio_start_sample` | Server VAD heard the user. **A confirmed interruption: clear local playback now and send `conversation.item.truncate`** with the samples played. Adapters relay only confirmed interruptions (a backchannel the backend resumes through is invisible to the client). A client with an enrolled voice may first verify the speaker; see *Verified barge-in*. |
| `input_audio_buffer.speech_stopped` | `item_id`, `audio_end_sample` | Server VAD end. |
| `input_audio_buffer.committed` | `item_id`, `previous_item_id`? | The user's turn became an item. |
| `conversation.item.input_audio_transcription.delta` | `item_id`, `content_index`, `delta` | The user's words as they are recognised (display only): append-only and ordered within the item, sent only by a backend that recognises as it hears (`user_asr: partials`), possibly after `speech_stopped`. The item's `conversation.item.done` `transcript` is authoritative and replaces them; deltas for an item after its `conversation.item.done` are ignored. See *Live user words*. |
| `conversation.item.created` / `conversation.item.done` | `item` | A timeline row; see items. |
| `conversation.item.truncated` | `item_id`, `content_index`, `audio_end_sample` | The host applied the truncation. |
| `response.created` | `response: {id}` | The agent starts a reply. |
| `response.audio.delta` | `response_id`, `item_id`, `content_index`, `sample_offset`, `delta` (base64 pcm16) | Reply audio. `sample_offset` is the integer index of the delta's first sample within that item's audio, so a client can truncate exactly. |
| `response.audio_transcript.delta` | `response_id`, `item_id`, `delta` | Text of what the agent is saying (display only). |
| `response.text.delta` | `response_id`, `item_id`, `delta` | Reply text of a text-only response. |
| `response.audio.done` | `response_id`, `item_id`, `content_index`, `audio_samples` | The item's audio is complete. |
| `response.done` | `response: {id, status}` | `status`: `completed`, `cancelled`, `incomplete` (barge-in or failure), `failed`. |
| `voice.end_proposed` (extension) | `proposal_id`, `reason`, `grace_ms` | The voice server (or, for `device_changed`, the host) proposes ending the call (auto-end); it ends after `grace_ms` unless cancelled. The client keeps no timer and only cancels. |
| `voice.ended` (extension) | `reason` | The call is over; the last event. |
| `error` | `error: {type, code}` | A failure; `code` is from the closed set below. The call ends after it unless the code says otherwise. |

**Items.** `item` is `{"id", "type", ...}`. A spoken turn is a Realtime `message` item (`role` `user` or `assistant`, `content`
with `transcript`). **Helper and tool activity are typed timeline rows**: a `function_call` item with `name` `lookup` or `action`
and a `phase` (an extension field), one of `checking`, `ready`, `spoken` (queued to the model), `played` (confirmed heard by the
progress reports; the only phase that means the user heard it), `paused`, `resumed`, `interrupted`, `dropped`, `cancelled`, `failed`,
`refused` (no evidence; the agent says so). `text` (the answer, at most 300 characters) appears only on `ready` and `spoken`. A
client ignores item types and phases it does not know. The backend's guardrail and routing activity is internal and has no row.

**Auto-end** belongs to the voice server (Emmanuel, 2026-12-05): the host is a pass-through and never sees the words, while the
server already has the transcript and VAD. The server classifies the user's closing, applies its conditions and an idle backstop, and
proposes with `voice.end_proposed` (reasons `user_goodbye`, `idle`, `agent_unavailable`); the host relays it unchanged and may itself
propose only `device_changed`, which it alone can see. The client sends no utterance for it. A server that never proposes is valid;
the call then ends when the user ends it. (Revisit: a host-side Jev check on relayed transcript events.) Barge-in decisions (pause, resume, confirm, stale-answer drop) are the backend's.

**Verified barge-in** (extension). A client whose user enrolled their voice (on-device speaker verification; the voice
never leaves the device) does not clear playback on a `speech_started` heard while reply audio is still playing. It keeps
playing, judges about 1 s of its own microphone (pre-roll included, waiting at most 640 ms after the event, or less when
`speech_stopped` arrives first), and then either
- treats it as the user: clears playback and sends `response.cancel`, `output_audio_buffer.progress` and
  `conversation.item.truncate` exactly as above; or
- treats it as someone else: sends `voice.barge_in.declined` with the playing reply's `item_id` and nothing else.

On `voice.barge_in.declined` the host must not cancel or truncate the response on account of that speech: an adapter whose
backend already paused or flushed for it resumes it; one whose backend cannot resume ignores the event, and the client then
receives no more audio for that reply (the reply ends with `response.done` as usual). The event is idempotent and is never
sent for a `speech_started` while nothing plays. A host that does not know it ignores it (unknown events are never fatal),
which is today's behaviour. Fixture: `fixtures/voice-endpoint-v2/barge-in-declined.json`.

**Live user words** (added 2026-12-10). The host relays each `user.transcript.partial` of a Voice Backend Plugin v1 backend
as Realtime's `conversation.item.input_audio_transcription.delta` (`content_index` 0), the name the Realtime-shaped adapter
always used. A client shows the item's deltas joined, in order, as the words being heard, from the first delta until the
item's `conversation.item.done`, whose `transcript` replaces them. A client that does not know the type ignores it (unknown
events are never fatal), so a client older than this addition behaves exactly as before: it shows the person's words only
when the turn is final. Fixture: `fixtures/voice-endpoint-v2/user-transcript-delta.json`.

**Echo.** The client suppresses the wake detector while anything plays and for the **700 ms echo tail** after; capture constants are
Baken's tuned ones (900 ms end silence, 160 ms pre-roll). Echo cancellation on a call is the platform's; the contract has no echo knobs.

### Delegating work to the originating chat

On the host–adapter WebSocket only, the adapter may complete a function call with
`response.function_call_arguments.done`, `name: "delegate_to_chat"`, a `call_id`, and
`arguments` (a JSON-encoded string containing `{ "request": "…" }`). `call_id` is unique
for this WebSocket, is 1–64 ASCII letters/digits/underscores/hyphens, and is not the live
call's ID. The request must be nonblank and at most 8,192 UTF-16 code units. Only the
adapter may initiate this exchange; the host does not forward executable events from the client.

The host submits a regular App Server user turn to the agent and conversation resolved
at `live.start` (including a seeded call's target). Adapter arguments never select a target.
The originating chat shows the normal turn; the call UI receives a `function_call` item
named `delegate_to_chat`, with `checking` on creation and `ready` or `failed` on completion.
The status item does not contain request or reply text.

The host collects assistant text in order and sends one `conversation.item.create` with
`item.type: "function_call_output"`, the same `call_id`, and `output` (a JSON-encoded string).
Success is `{ "text": "…" }`, capped at 16,384 UTF-16 code units; errors are
`{ "error": "<code>" }`. The adapter consumes the output and continues the conversation;
no separate `response.create` is required. Neither the delegation nor a refusal stops audio.

Only one delegation may run at a time. A second distinct ID gets `voice.busy`; retries
with a previously seen ID are ignored, so they cannot create more turns. A call allows
up to 256 distinct IDs, after which new requests receive `voice.busy`. Invalid arguments
get `voice.invalid_request`; events without a valid ID are dropped. The turn has 60 seconds
from acceptance into the delegation slot, then returns `voice.delegation_timeout`.
App Server refusals are `voice.busy` or `voice.upstream_unreachable`; a failed run returns
`voice.delegation_failed`. On call end or transport loss, cancel the running turn via the
App Server and stop returning results on that connection; completed chat history remains.

See [the shared exchange fixture](fixtures/live-voice-delegation.json).

### Adapter notes: Realtime event <-> current duplex server frame

Not our contract; for the host's first adapter, the PersonaPlex/Moshi duplex server (its WebSocket frames are a first byte kind,
then the payload).

| Realtime event (client facing) | Duplex server frame (adapter side) |
| --- | --- |
| `session.created` | kind `0x00` handshake, plus the first `0x07` event `playback` (its `epoch` is kept by the adapter and stamped on acks; the client never sees it) |
| `input_audio_buffer.append` | kind `0x01`, Ogg/Opus 24 kHz mono 80 ms: the adapter re-encodes the pcm16 |
| `response.audio.delta` | kind `0x01` downstream, decoded to pcm16; `sample_offset` counted by the adapter per item from its segment ledger |
| `response.audio_transcript.delta` | kind `0x02` text piece |
| `input_audio_buffer.speech_started` (+ client clears) | `0x07` `flush` `{epoch, turn, from, to}` (confirmed interruption); frame seconds converted to samples at 24 kHz (`frame_s` 0.08 = 1 920 samples) |
| `conversation.item.truncate` / `output_audio_buffer.progress` | kind `0x08` ack `{epoch, pos, played, drops, buf}`, seconds computed from samples |
| `conversation.item.created` (`function_call`, `phase`) | `0x07` `helper` `{id, what, kind, turn, answer}`: `what` becomes `phase`, `kind` becomes `name`, `turn` text becomes an ordinal (never forwarded) |
| `error` | kind `0x05` |
| `voice.end_proposed` | the adapter's auto-end classifier on the server's transcript and VAD; no PersonaPlex frame |
| seed (`live.start` `turn_id` / `seed_audio`) | kind `0x09`, sent by the adapter, never by a client |
| (none) | kinds `0x03` control (reserved) and `0x06` ping: internal to the adapter |

The adapter also owns, and never exposes: sampling knobs (`/api/tune`), traces, `build-info`, the seed query parameters, the persona
`text_prompt` and `voice_prompt`, and the carry-over line.

### Call error set

`error.error.code` and the failures of `live.start` use codes from the one family table below; a call can end with `voice.busy`,
`voice.v2.standby`, `voice.consent_required`, `voice.v2.call_ended`, `voice.v2.unsupported_codec` (a format the client cannot do),
`voice.upstream_unreachable`, `voice.upstream_timeout`, `voice.upstream_bad_response`, `voice.context_unavailable` and `internal`.
`voice.context_unavailable` means the selected conversation could not be loaded and the call did not start; retrying can resolve a transient read failure.

## Errors (closed set)

`error` is exactly one of these strings; nothing is appended. v1 codes keep their meaning and retryability
(`voice.not_configured`, `voice.consent_required`, `voice.invalid_request`, `voice.payload_too_large`, `voice.upstream_*`,
`voice.context_unavailable`, `voice.busy`, `voice.revision_conflict`, `voice.cancelled`, `forbidden`, `Unknown method`, anything else is `internal`). v2 adds:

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

The v1 grant record is the destination record and is unchanged; consent is not duplicated in v2 settings. `text_for_synthesis`
gates every spoken reply (the reply text is already on the host), and `audio_for_transcription` gates any audio the client sends
(`input.kind: "audio"`, `seed_audio`, and the live call's microphone stream, which is audio leaving the device). A turn or call
without the needed grant is `voice.consent_required` and sends nothing. The v1 one-time **device acknowledgement for audio** applies
to a live call the first time it is started from that device, and to any audio turn.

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
5. **Auto-end cancel path**: only on the live stream (built, `voice.end_cancel`). Should a control-method fallback exist when the
   stream is down? Without it a dead stream means the call ends after `grace_ms`.
6. **Standby grace** `device_grace_ms` = 20 s (the prototype's lease TTL): right for a phone that backgrounds?
7. **Rejoin audio**: replay the last seconds from a memory ring or never (built: never, `speech_gap` instead).
8. **Takeover default**: the alpha always sends `takeover: true`; should production ask the user before taking over a live
   device? The contract allows both.
9. **Live audio format**: Realtime's `pcm16` at 24 kHz is about 384 kbit/s each way as base64 JSON. Over relay that may be too much; an Opus `audio_format` is an additive value (Android MediaCodec, API 29+). Decide after the alpha's latency and bandwidth measurement.
10. **Capability split**: one `voice_endpoint_v2` for hands-free and call, or `voice_endpoint_v2_live` so a host without the duplex server serves hands-free only
    (recommended; not built, it would be an additive capability in v2 itself).
11. **Realtime extensions**: three events are ours (`output_audio_buffer.progress`, `voice.end_proposed`/`voice.end_cancel`/`voice.end`/`voice.ended`) and one field (`phase`) because Realtime has no equivalents; `*_sample` replaces its millisecond fields. Acceptable deviations, or lobby for neither?
12. **Decision model**: the contract fixes the seam and keeps the default (TypeSafe Jev with the host's `typesafe-jev` credential) host-internal. Should a host without that credential serve hands-free through a rule-based fallback instead of `answer`-always?
