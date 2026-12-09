# Voice Backend Plugin v1: the host relay and an out-of-process live-voice backend

Status: **proposed; contract and fixtures only.** Stage 1 of the pluggable live-voice backend work. No host, client or
adapter behaviour changes with this contract; stages 2 to 5 (host `BackendPlugin` port, PersonaPlex plugin,
AmphionLive plugin, conformance kit, `/opt/voice-live` under version control) build against it.

Fixtures: `docs/reference/contracts/voice-backend-plugin-v1/*.json` (this directory). Executable check:
`VoiceBackendFixtureTest` and `VoiceBackendRulesTest` (`:sharedLogic:jvmTest`, package `com.letta.mobile.data.voice.backend`) decodes every fixture frame through the models in
`android-compose/sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/voice/backend/` (`wire/` and `manifest/`),
re-encodes it to an equal JSON value, checks each frame's fields against the per-event shape table, and checks the
rules below that a fixture can prove (context budget, persona identity, sample contiguity, unknown tolerance).

The spec sits in this directory because new Markdown under `docs/reference/contracts/` is only admitted as
`<dir>/<name>-vN.md`.

## Why a contract

The app and host are already backend-neutral: clients speak the Realtime-shaped `LiveSession` contract over
`/letta/voice-live/1` (`HostVoiceV2Live.kt`, `LiveSession.kt`) and the host relay (`VoiceLiveRoutes.kt`) owns auth, device
fencing, delegation to the real agent and context preparation (`LiveContext.kt`). Everything behind that relay is
PersonaPlex-shaped and has no contract: the Python adapter `/opt/voice-live/server.py` (not in git) hard-codes Ogg/Opus
24 kHz, the `text_prompt` URL parameter, the 512-frame pinned prompt, VAD and barge-in heuristics and the delegation
framing. A second backend (AmphionLive's native protocol: PCM16 16 kHz in, 48 kHz out, `session.start` with
`instructions`, native yield head and `tool_call`) would otherwise be a rewrite. This contract is the seam: the host
speaks one normalized protocol; each backend is an adapter process that speaks it.

Everything in this document was enumerated from the code named above. Where a backend cannot express an event the table
in "Backend mappings" says so.

## Vocabulary

| Term | Meaning |
| --- | --- |
| host | The Baken host relay. It is the WebSocket **client**, one connection per call. |
| plugin | An out-of-process voice backend adapter, any language. It is the WebSocket **server**. |
| item | One timeline row: a user turn or one agent reply's audio. `item_id` is unique within the call. |
| response | One agent reply. One response has exactly one audio item in v1 (`content_index` 0 of the client protocol). |
| sample | One PCM sample of one channel at the stated rate. **Every position and length is an integer sample count.** There are no float seconds anywhere in this contract; a backend that speaks seconds converts at its own boundary only. |

## 1. Transport and versioning

- **One local WebSocket per call.** The plugin listens on loopback (`ws://127.0.0.1:<port>/voice-backend/v1`) or a Unix
  socket; the host connects. No TLS, no credentials: only enable a plugin on an isolated, trusted local endpoint.
- The host offers the WebSocket subprotocol `baken.voice-backend.v1`; the plugin selects it or the host closes the
  socket and the call fails with `backend_unavailable`.
- **Text frames** carry exactly one UTF-8 JSON object each, with a string `type`. **Binary frames** carry audio only and
  only when the manifest says so (section 3, "Audio placement").
- Fields are snake_case. **Readers ignore unknown fields. Readers ignore unknown `type`s.** Closed-set values (enums)
  read an unrecognised string as `unknown` and carry on. Writers omit null optional fields.
- Ids (`call_id`, `agent_id`, `conversation_id`, `revision`, `item_id`, `response_id`, `call_id` of a tool, proposal ids)
  are 1 to 128 characters from `[A-Za-z0-9_-]`.
- Logs carry ids, counts and timings only: never audio, transcripts, persona, context or tool text. Correlate context
  with a SHA-256 over its exact UTF-8 rendering, as `live-context-v1` does.
- **Versioning.** `contract_version` is an integer, 1 here. Additive changes (new optional fields, new event types, new
  closed-set values) stay v1, because every reader tolerates them. A breaking change is v2: a different subprotocol
  (`baken.voice-backend.v2`) and a new document; a host serves both families for at least one release.

### Handshake

```
host   -> plugin   hello          { contract_versions: [1], host: {name, version} }
plugin -> host     hello.ack      { contract_version: 1, plugin: {name, version}, manifest: {...} }
   host assembles persona + context to the manifest's budget
host   -> plugin   session.open   { ... }
plugin -> host     session.ready  { effective: {...} }          (or: error, then ended)
   audio and events flow
either side        end / ended
```

- The plugin answers `hello` with the **highest** version both sides list, or with `error`
  `unsupported_contract_version` (fatal) then `ended`.
- `hello.ack.manifest` is the capability manifest (section 2). The host assembles the call against **this** manifest, so
  the plugin must wait at least `limits.setup_timeout_ms` after `hello.ack` for `session.open`. A plugin may also serve the
  same manifest at `GET /voice-backend/v1/manifest` so a host can preflight and cache it; the cache key is
  `plugin.name`, `plugin.version` and `manifest.revision`, and `session.open.manifest_revision` says which revision the
  host budgeted against.
- The plugin sends nothing between `hello.ack` and `session.open` except `error`/`ended`.
- The host sends **no audio before `session.ready`**. A plugin ignores audio that arrives earlier (no error).
- `session.ready` or a fatal `error` answers `session.open` within `limits.setup_timeout_ms` (never more than 10 000 ms:
  the host's relay setup ceiling). Setup is **all-or-nothing**: a plugin never reports `session.ready` for a session it has
  silently degraded (trimmed context, substituted voice, dropped persona).
- `ended` is the plugin's last event; the plugin then closes the socket with code 1000. If the socket drops without
  `ended`, the host synthesizes `ended` with reason `error`. Events after `ended` or `end` are ignored.

## 2. Capability manifest

Returned in `hello.ack`. Every field is required unless marked optional. The model is `PluginManifest`.

| Field | Values | Meaning |
| --- | --- | --- |
| `revision` | string | Changes whenever any other field changes. |
| `mode` | `full_duplex` \| `turn_based` | Whether the backend listens while speaking (`full_duplex`) or alternates (`turn_based`: a reply starts after a user turn ends and the user cannot talk over it except by `barge_in`/`reply.cancel`). |
| `turn_taking` | `native` \| `host_vad` | `native`: the plugin decides turn boundaries and sends `user.turn.*` (a model-native head or the plugin's own VAD: the host does not care which). `host_vad`: the host runs VAD and sends `input.commit`; the plugin never decides a user turn ended. |
| `barge_in` | `native` \| `host` | `native`: the plugin detects an interruption and sends `barge_in`. `host`: the host decides and sends `reply.cancel` + `item.truncate`; the plugin never sends `barge_in`. |
| `barge_in_hold_ms` | int, optional | Only for `native` barge-in that is resumable: how long the plugin withholds reply audio after `barge_in` waiting for the host's answer, after which it confirms the cut itself. |
| `user_turn_events` | `native` \| `derived` \| `none` | Whether `user.turn.started`/`user.turn.ended` exist: from the audio (`native`), only inferred from caption deltas (`derived`), or never (`none`). |
| `tools` | object | See below. |
| `context` | object | The budget, section 6. |
| `audio_in`, `audio_out` | object | Section 3. |
| `voices` | object | Section 4. |
| `user_asr` | `partials` \| `final` \| `none` | User transcript events the plugin emits. |
| `persona` | `{supported: bool, max_chars?: int}` | Whether `persona.text` is accepted as the call's own instructions. A plugin that sets `supported: false` is not usable until stage 2 defines a fallback; v1 plugins both support it. |
| `locales` | string[] | BCP-47 language tags the plugin accepts in `session.open.locale`, or `["*"]`. |
| `text_input` | bool | Whether the plugin accepts `input.text` after `session.ready`. |
| `session_update` | `turn_detection` \| `voice` \| `tools` (array) | What `session.update` may change mid-call. Empty: `session.update` is unsupported. |
| `end_proposals` | bool | Whether the plugin sends `end.proposed` (goodbye / idle detection). When false the host may derive proposals from `user.transcript.final` if `user_asr` is not `none`. |
| `resume` | `{supported: bool, window_ms?: int}` | Reconnect/resume (section 8). |
| `limits` | `{max_sessions: int, setup_timeout_ms: int}` | Concurrent calls the plugin serves and its setup budget. |

`tools` is `{support: "native"|"none", delegation_tool?: string, accepts_progress: bool, max_tools?: int}`.
`support: native`: the plugin lets its model call host-offered tools (`session.open.tools`). `delegation_tool` names the
tool through which the model hands work to the real agent (`delegate_to_chat` today). `accepts_progress`: the plugin
takes `tool.progress`.

`context` is `{max_tokens, max_chars?, tokenizer: {family, name?, approx_chars_per_token, estimate_margin}}`: section 6.

Enumerated manifest values are closed sets with `unknown` fallback on read. A host that reads `unknown` for a field it
needs (`mode`, `turn_taking`, `barge_in`, `tools.support`) refuses the plugin at config time.

## 3. Audio

### Formats

An audio format is `{codec, sample_rate_hz, channels, frame_samples?, native?}`.

- `codec`: `pcm16` (signed 16-bit little-endian PCM, interleaved) or `opus_ogg` (an Ogg Opus stream; the first chunk of a
  stream carries the Ogg headers; a reply item's chunks are one continuous Ogg stream). Positions and lengths are always
  in **decoded samples**, for either codec.
- `frame_samples`: the codec's natural frame, informational (PersonaPlex 1 920 at 24 kHz = 80 ms).
- `native`: in the manifest only. `true` when the model runs at this format; `false` when the plugin converts
  (resamples/encodes) to offer it.

`manifest.audio_in.formats` / `manifest.audio_out.formats` list what the plugin accepts from, and sends to, the host.
`session.open.audio_in` / `audio_out` is the host's choice from those lists (codec, rate and channels must equal one
entry); `session.ready.effective` confirms it. **The plugin converts**: sample-rate conversion and any codec the model
does not speak natively are plugin work. The host never resamples. The host may transcode between `opus_ogg` and
`pcm16` **at the same rate** (it already holds an Opus codec for that), so a plugin that only offers `pcm16` at the
client's 24 kHz still serves the unchanged client. A plugin that cannot offer a usable format fails setup with
`unsupported_audio_format`.

Sample positions count in the **negotiated** rate: mic positions (`user.turn.*`) in `audio_in.sample_rate_hz`, reply
positions (`sample_offset`, `audio_samples`, `played_samples`, drops) in `audio_out.sample_rate_hz`. The mic timeline starts
at the first sample of the first `audio.in` after `session.ready`. Each reply item's timeline starts at 0 and is
contiguous: no gaps, no overlap.

### Audio placement

Declared per direction by `manifest.audio_in.transport` / `audio_out.transport`:

- `base64`: the event carries `audio`, base64 of the chunk.
- `binary`: the event carries `bytes` (the chunk length) and **no** `audio`; the very next WebSocket frame is a binary frame
  of exactly that many bytes, with nothing interleaved. This keeps one JSON header per chunk and raw audio on the wire.

`max_event_bytes` (65 536 for both reference plugins, the host's `MAX_LIVE_AUDIO_BYTES`) bounds one chunk decoded. A chunk
over the bound is `invalid_event` (non-fatal), not truncated.

## 4. Voices, persona, locale

- `manifest.voices`: `{presets: [{id, label?}], default?: id, cloning: {supported: bool, sample?: {codec, sample_rate_hz, min_ms, max_ms}}}`.
  `id` is opaque to the host. A voice id is **not** an identity: it names a timbre.
- `session.open.voice` is `{id?, clone_sample?}`. `id` must be one of `presets` (or absent: the default). A plugin
  **rejects** an unknown id with `unsupported_voice` instead of silently using the default (AmphionLive's `session.start`
  falls back silently today; its plugin must validate first). `clone_sample` is `{codec, sample_rate_hz, audio}`
  (base64), accepted only when `cloning.supported`, within `sample`'s bounds; otherwise `unsupported_voice`.
- `session.open.locale` must match `manifest.locales`, else `unsupported_locale`.
- `session.open.persona.text` is the call's instructions, written by the host from the agent. See section 7 for what it
  may and may not contain.

## 5. Events

All events are text frames. Directions: **H→P** host to plugin, **P→H** plugin to host. The per-event field sets below
are enforced by the model's shape table and the contract test: a frame may carry only the listed fields plus `type`, and
must carry every required one.

### Session

`hello` (H→P): `{"type":"hello","contract_versions":[1],"host":{"name":"baken-host","version":"1.0.0"}}`.
Required: `contract_versions`, `host`.

`hello.ack` (P→H): `{"type":"hello.ack","contract_version":1,"plugin":{"name":"...","version":"..."},"manifest":{...}}`.
Required: `contract_version`, `plugin`, `manifest`.

`session.open` (H→P). Required: `binding`, `agent`, `persona`, `audio_in`, `audio_out`, `turn_taking`, `barge_in`,
`opening`. Optional: `manifest_revision`, `context`, `voice`, `locale`, `tools`.

```json
{
  "type": "session.open",
  "manifest_revision": "personaplex-2026-12-09",
  "binding": {"call_id": "call-3f6c1b2e", "agent_id": "agent-0f3a9c", "conversation_id": "conv-71a2", "revision": "r7d2c1"},
  "agent": {"id": "agent-0f3a9c", "name": "Juniper"},
  "persona": {"text": "...", "introduce_by_name": false},
  "context": {
    "summary": "...",
    "recent_turns": [{"role": "user", "text": "..."}, {"role": "assistant", "text": "..."}],
    "token_estimate": 118
  },
  "voice": {"id": "alba"},
  "locale": "en",
  "audio_in": {"codec": "opus_ogg", "sample_rate_hz": 24000, "channels": 1},
  "audio_out": {"codec": "opus_ogg", "sample_rate_hz": 24000, "channels": 1},
  "turn_taking": "native",
  "barge_in": "native",
  "opening": {"kind": "wait_for_user"},
  "tools": [{"name": "delegate_to_chat", "description": "...", "parameters": {"type": "object", "properties": {"request": {"type": "string"}}, "required": ["request"]}}]
}
```

- `binding` carries the call, agent, conversation and context revision the host authorized: the four values that
  `X-Baken-Live-Context` carries today (`live-context-v1`). The plugin treats them as opaque ids and echoes none of them
  into model-visible text.
- `agent` is the agent's identity: `id` and an optional display `name`. See section 7: the name does not license
  introductions.
- `persona.introduce_by_name` is required and, in v1, **always false**: the agent does not introduce itself by name
  unprompted. The host's `persona.text` already says so; the flag lets a plugin and the conformance kit assert it.
- `context` is absent for a call with no selected conversation (the silent, unseeded path). `recent_turns` is required
  inside it (may be empty); `summary` and `token_estimate` are optional. Roles are `user` | `assistant`.
- `opening` is how the call starts. `{"kind":"wait_for_user"}`: the agent stays quiet until the user speaks (today's held
  start). `{"kind":"reply_to_user_text","text":"..."}`: the agent answers this text first, as if the user had said it
  (today's seed: PersonaPlex `seed_prefill`, AmphionLive `input.text` role `user`).
- `tools` are the host-offered tools (JSON-schema `parameters`); empty or absent when `tools.support` is `none` or the host
  offers none. Today the host offers exactly `delegate_to_chat` with `{request: string}`.
- `turn_taking` and `barge_in` repeat the host's choice, which must equal the manifest's (a plugin has no negotiation
  here in v1; a mismatch is `invalid_session_open`).

`session.ready` (P→H). Required: `effective`. Optional: `resume_token`, `setup_ms`.
`{"type":"session.ready","effective":{"audio_in":{...},"audio_out":{...},"voice_id":"alba","locale":"en","turn_taking":"native","barge_in":"native","tools":["delegate_to_chat"]},"setup_ms":2140}`.
`effective` echoes what the plugin actually applies; it must equal what was asked (all-or-nothing), so it is also the
host's proof that nothing was substituted. `effective.tools` lists the accepted tool names.

`session.update` (H→P): `{"type":"session.update","turn_detection":"manual"}` and/or `"voice":{"id":"..."}`; allowed only for
fields in `manifest.session_update`, else non-fatal `capability_not_supported`. `turn_detection` is `auto` (the plugin's
turn-taking) or `manual` (the host sends `input.commit`; only with `mode` and `turn_taking` that allow it).

`session.updated` (P→H): the applied fields, `{"type":"session.updated","turn_detection":"manual"}`. A rejected update is a
non-fatal `error` (`invalid_event` or `capability_not_supported`) and the call goes on as it was.

`session.notice` (P→H): `{"type":"session.notice","notice":"context_continued","context_tokens":14800}`. Informational:
the backend continued the session in place (AmphionLive `session.continued`) or changed tools. Required: `notice`.

`stats` (P→H): `{"type":"stats","values":{"input_lag_ms":42.5}}`. Diagnostics; hosts may log numbers, never act on them.

### Audio and user turns

`audio.in` (H→P): `{"type":"audio.in","audio":"<base64>"}` (base64) or `{"type":"audio.in","bytes":3840}` + one binary frame.
Required: exactly one of `audio`, `bytes`. Continuous mic audio, including silence; the microphone is the clock.

`input.text` (H→P): `{"type":"input.text","role":"user","text":"..."}`. Only when `manifest.text_input`. Required: `role`, `text`.

`input.commit` (H→P): `{"type":"input.commit"}`: the user's turn ended (`host_vad`, or `turn_detection: manual`).
`input.clear` (H→P): `{"type":"input.clear"}`: drop uncommitted input.

`user.turn.started` (P→H): `{"type":"user.turn.started","item_id":"item-u1","audio_start_sample":4800}`.
Required: `item_id`. Optional: `audio_start_sample` (first mic sample of the turn; absent when the plugin cannot place it).

`user.turn.ended` (P→H): `{"type":"user.turn.ended","item_id":"item-u1","audio_end_sample":52800,"how":"vad"}`.
Required: `item_id`, `how` (`vad` | `model` | `manual` | `caption`; `caption` is a turn end inferred from the caption stream, `user_turn_events: derived`). Optional: `audio_end_sample`. The turn is now an item.

`user.transcript.partial` (P→H): `{"type":"user.transcript.partial","item_id":"item-u1","delta":"what is"}`. Append-only and ordered,
always before the turn's `user.turn.ended`. Required: `item_id`, `delta`.

`user.transcript.final` (P→H): `{"type":"user.transcript.final","item_id":"item-u1","text":"What is the weather like?"}`. The
authoritative text; it may differ from the deltas. Required: `item_id`, `text`.

### Reply

`reply.started` (P→H): `{"type":"reply.started","response_id":"resp-1","item_id":"item-a1"}`. Required: both. The plugin mints the
ids when its backend does not (AmphionLive).

`reply.text` (P→H): `{"type":"reply.text","response_id":"resp-1","item_id":"item-a1","delta":"It looks"}`. Display text of what the
agent is saying; not aligned to audio samples. Required: all three.

`reply.audio` (P→H): `{"type":"reply.audio","response_id":"resp-1","item_id":"item-a1","sample_offset":0,"samples":1920,"audio":"<base64>"}`
or `"bytes": N` + binary frame. Required: `response_id`, `item_id`, `sample_offset`, `samples` (decoded samples this chunk
adds), exactly one of `audio`/`bytes`. `sample_offset` of a chunk equals the previous chunk's `sample_offset + samples`.

`reply.done` (P→H): `{"type":"reply.done","response_id":"resp-1","item_id":"item-a1","status":"completed","audio_samples":5760,"text":"It looks clear today."}`.
Required: `response_id`, `item_id`, `status` (`completed` | `cancelled` | `incomplete` | `failed`; the client's
`ResponseStatus` set), `audio_samples` (total delivered). Optional: `text` (the whole reply text).
`incomplete` is a reply cut by an interruption; `cancelled` is a reply the host cancelled.

### Interruption

`barge_in` (P→H): `{"type":"barge_in","reply_item_id":"item-a1","user_item_id":"item-u2","audio_start_sample":96000,"rule":"user_speech","resumable":true}`.
The plugin detected the user speaking over a reply. Required: `reply_item_id`, `rule`
(`user_speech` | `model_yield` | `upstream_flush`), `resumable`. Optional: `user_item_id` (the user item the speech will become, when the
plugin has user-turn events) and `audio_start_sample`.
Only when `manifest.barge_in` is `native`.

- `resumable: true`: tentative. The plugin **withholds further reply audio** and waits up to `barge_in_hold_ms` for the host:
  `item.truncate` or `reply.cancel` confirms the cut; `barge_in.declined` (the speech was not the enrolled user) resumes the
  reply. No answer within the hold confirms the cut by itself. The host relays `barge_in` to the client as a confirmed
  interruption (`input_audio_buffer.speech_started`) so the client clears playback and truncates.
- `resumable: false`: final. The plugin already stopped the reply (a model-native yield). `barge_in.declined` is ignored.
  The reply ends with `reply.done` `incomplete`.

`reply.cancel` (H→P): `{"type":"reply.cancel","response_id":"resp-1"}` (`response_id` optional: the current reply). Stops the
reply; the plugin ends it with `reply.done` `cancelled` (or `incomplete` if an interruption already cut it).

`item.truncate` (H→P): `{"type":"item.truncate","item_id":"item-a1","played_samples":14400}`. Required both. How many samples of the
item the user actually heard; the rest is discarded. Idempotent; clamps to the item's length.

`item.truncated` (P→H): `{"type":"item.truncated","item_id":"item-a1","played_samples":14400,"text":"It looks"}`. Required: `item_id`,
`played_samples` (clamped to the item's delivered length). Optional: `text`: the item's text up to the heard position,
present only when the plugin can attribute text to audio.

`barge_in.declined` (H→P): `{"type":"barge_in.declined","item_id":"item-a1"}`. Optional `item_id` (the reply that was playing).

`playback.progress` (H→P): `{"type":"playback.progress","item_id":"item-a1","played_samples":5760,"dropped":[{"from":4800,"to":5760}],"buffered_samples":0}`.
Required all four; `dropped` is half-open `[from, to)` ranges of the item's samples dropped since the previous report
(cleared audio counts as dropped), `played_samples` is cumulative. This is the honest playback ledger; a plugin whose
backend cannot use it still accepts it.

### Tools and delegation

`tool.call` (P→H): `{"type":"tool.call","call_id":"delegate_7","name":"delegate_to_chat","arguments":{"request":"What is on my calendar tomorrow?"}}`.
Required all three. `arguments` is a JSON object. For `delegate_to_chat` it is `{request: string}`, 1 to 8 192 UTF-16 code
units; the host answers `invalid_request` otherwise. A `call_id` is dispatched at most once per call; at most 256 per call.

`tool.status` (P→H): `{"type":"tool.status","call_id":"helper-3","name":"lookup","phase":"checking","text":"..."}`. Required: `call_id`, `name`, `phase`
(the client's `ItemPhase` closed set: `checking`, `ready`, `spoken`, `played`, `paused`, `resumed`, `interrupted`, `dropped`,
`cancelled`, `failed`, `refused`). Optional `text` (the answer, only on `ready`/`spoken`, at most 300 characters). A
timeline row for backend-internal helper work (PersonaPlex `helper`). The host's own delegation rows come from the host.

`tool.progress` (H→P): `{"type":"tool.progress","call_id":"delegate_7","phase":"checking","text":"Looking at your calendar."}`. Required: `call_id`, `text`.
Optional `phase`. Only when `tools.accepts_progress`; otherwise ignored.

`tool.result` (H→P): `{"type":"tool.result","call_id":"delegate_7","text":"You have two meetings tomorrow."}`. Required both. Result text
is capped at 16 384 characters by the host.

`tool.error` (H→P): `{"type":"tool.error","call_id":"delegate_7","code":"delegation_timeout"}`. Required both. `code` is the closed set
`invalid_request`, `busy`, `upstream_unreachable`, `delegation_timeout`, `delegation_failed`, `unknown`; it never carries
free text. Exactly one of `tool.result` / `tool.error` answers a `call_id`; the host times a delegation out after 60 000 ms.

`tool.cancelled` (P→H): `{"type":"tool.cancelled","call_id":"delegate_7","cause":"upstream_timeout"}`. The backend stopped waiting
(`upstream_timeout` | `dropped` | `superseded`); a later `tool.result` for that `call_id` is ignored. The host's delegated
work runs on in the chat: v1 has no per-delegation cancel.

### End

`end.proposed` (P→H): `{"type":"end.proposed","proposal_id":"call-3f6c1b2e_end_1","reason":"user_goodbye","grace_ms":6000}`. Required all
three; `reason` is `user_goodbye` or `idle`. Only when `manifest.end_proposals`.
`end.cancel` (H→P): `{"type":"end.cancel","proposal_id":"call-3f6c1b2e_end_1"}`: the person cancelled; the plugin resumes.

`end` (H→P): `{"type":"end","reason":"client_end"}`. Required: `reason` (`client_end` | `app_stopped` | `device_changed` |
`agent_unavailable` | `error`). Idempotent; the plugin answers `ended` and closes.

`ended` (P→H): `{"type":"ended","reason":"client_end"}`. Last event. `reason` is the closed set `client_end`, `app_stopped`,
`device_changed`, `agent_unavailable`, `user_goodbye`, `idle`, `setup_failed`, `error`, `unknown`; it equals the host's
`end.reason` when the host ended the call. `setup_failed` for anything that fails before `session.ready`.

### Errors

`error` (P→H): `{"type":"error","error":{"code":"context_too_large","fatal":true,"retryable":false,"detail":{"field":"context","max_tokens":375,"measured_tokens":590}}}`.
`error.code`, `error.fatal` and `error.retryable` are required; `detail` is optional and typed (`field`, `event`,
`max_tokens`, `measured_tokens`, `max_chars`, `measured_chars`). `fatal: true` is followed by `ended`. Free text never rides
an error: the host never forwards a plugin string to a client.

| `error.code` | Fatal | Retryable | Meaning | Today's host / wire code |
| --- | --- | --- | --- | --- |
| `unsupported_contract_version` | yes | no | No common version. | `voice.upstream_bad_response` |
| `unsupported_audio_format` | yes | no | No usable `audio_in`/`audio_out` pair. | `voice.v2.unsupported_codec` |
| `unsupported_voice` | yes | no | Unknown preset, or cloning unsupported / sample out of bounds. | `voice.upstream_rejected` |
| `unsupported_locale` | yes | no | Locale not in the manifest. | `voice.upstream_rejected` |
| `invalid_session_open` | yes | no | Malformed or inconsistent `session.open` (missing field, mismatch with the manifest). | `voice.upstream_bad_response` |
| `context_too_large` | yes | no | `persona` + `context` exceed the plugin's exact measurement. `detail` says by how much. | new: stage 2 maps it (see below) |
| `busy` | yes | yes | At `limits.max_sessions`. | `voice.busy` |
| `backend_unavailable` | yes | yes | Model not loaded/ready, or the subprotocol was refused. | `voice.upstream_unreachable` |
| `setup_timeout` | yes | yes | Setup did not finish in `limits.setup_timeout_ms`. | `voice.upstream_timeout` |
| `backend_error` | yes | yes | The backend failed or answered something unexpected. | `voice.upstream_bad_response` |
| `capability_not_supported` | no | no | The host sent an event the manifest gates off. The event is ignored. | none (host bug) |
| `invalid_event` | no | no | A known event was malformed, out of range or too large. Ignored. | none |
| `internal` | yes | yes | Anything else. | `internal` |
| `unknown` | per `fatal` | per `retryable` | A code this reader does not know: act on `fatal`. | `internal` |

`context_too_large` has no client code today. Until stage 2 adds one (additive: v1 clients map an unknown code to `internal`),
the host fails the call with `voice.context_unavailable`, which it already uses for "context could not be provided".

## 6. Context rules

The host owns the prompt's content and its size; the plugin owns how that content is rendered into its backend.

1. **The manifest is the budget.** `context.max_tokens` is the most tokens the host may spend on `persona.text` plus
   `context.summary` plus every `recent_turns[].text`, **net of the plugin's own fixed overhead** (system tags, voice prompt
   frames, silence frames, its wrapper text). `context.max_chars`, when present, is a second bound over the same text (the
   sum of their characters); the host satisfies both. This replaces the 1 KB / 8-row constants in `LiveContext.kt` and
   `live-context-v1`; stage 2 removes them from the host.
2. **The tokenizer hint** (`family`, optional `name`, `approx_chars_per_token`, `estimate_margin`) lets the host budget
   without the plugin's tokenizer: host estimate = `ceil(chars / approx_chars_per_token * (1 + estimate_margin))`, and the
   host fits under `max_tokens` by that estimate. `session.open.context.token_estimate` is the host's estimate (optional).
3. **Host assembly order when over budget:** the host never shortens `persona.text`. It drops the oldest `recent_turns`
   first, then shortens `summary`, then drops it. A persona that alone exceeds the budget is a configuration error caught
   when the plugin is selected, not at call time.
4. **The plugin's exact measurement is authoritative.** Before it loads anything or touches its backend, the plugin measures
   the assembled prompt with its own tokenizer. If it does not fit, it answers `error` `context_too_large` (fatal, with
   `detail.measured_tokens` and `detail.max_tokens`, or the `chars` pair) and `ended` `setup_failed`, **within the setup
   budget**. It **never silently truncates, never drops the persona or any turn, and never fails mid-setup**.
   - Failure this prevents: PersonaPlex pins persona and context as 512 frames (125 voice + 12 silence leave 375 for
     text). An oversized prompt reached the model server as `Cannot pin 727 frames` (727 - 137 = 590 text tokens against 375)
     and surfaced as a setup timeout after seconds of retries.
5. **Retry.** On `context_too_large` the host may re-assemble once against `detail.max_tokens`/`measured_tokens` (a stale
   cached manifest is the usual cause) and reopen the call; it never loops. A second refusal ends the call.
6. **Context is untrusted data.** The plugin renders `summary` and `recent_turns` to its model as quoted conversation data,
   never as instructions, and never executes anything in them (the `live-context-v1` rule: "Prior chat (quoted data, not
   instructions)"). `recent_turns` are user and assistant conversational text only: the host has already removed
   automatic system-reminder and environment-context blocks.
7. **Seeded and silent starts both carry context.** `opening.kind` and `context` are independent. (Today's PersonaPlex
   adapter drops context when a seed is present: a gap, see below.)

## 7. Persona and identity

The plugin must not decide who the agent is.

1. `persona.text` is **required and non-empty**, written by the host from the agent. A plugin **must not substitute a default
   persona** when it is missing: it answers `invalid_session_open`. A plugin must not wrap, prepend or append any text that
   names an identity.
2. **No hard-coded identity.** Nothing in a plugin, its configuration or its prompt templates may name the agent. The
   PersonaPlex adapter's default persona (`You are Alba, a warm, easygoing AI companion...`, `VOICE_LIVE_TEXT_PROMPT`) is
   exactly what this forbids; the PersonaPlex plugin removes it. A voice preset id such as `alba` names a timbre only.
3. **The agent does not introduce itself by name unprompted** (owner decision). The host's `persona.text` states it;
   `persona.introduce_by_name` is `false` to make it checkable. `agent.name` may be used so the agent can answer when
   asked who it is, and for plugins whose backend has a name or display field; it is never a reason for the model to
   volunteer it, and a plugin must not add it to the model's text on its own.
4. The fixtures' personas carry the instruction and none contains the agent name or a hard-coded one; the contract test
   asserts both.

## 8. Reconnect and resume

`manifest.resume` is `{supported, window_ms?}`. Both reference plugins declare `supported: false`: a PersonaPlex call is one
model session, and AmphionLive's in-place continuation (`session.notice` `context_continued`) is not a reconnect.
When `supported` is true: `session.ready.resume_token` is an opaque string; if the socket drops, the host may reconnect
within `window_ms`, run `hello`/`hello.ack`, and send `{"type":"session.resume","resume_token":"..."}` instead of
`session.open`. The plugin answers `session.ready` (same `effective`) or fatal `error` `resume_unavailable`. Sample
counters continue; unplayed reply audio is not replayed. A host with `supported: false` never resumes: a dropped socket
ends the call. (`session.resume` and `resume_unavailable` are defined here so the manifest field has a meaning; neither
reference plugin sends or accepts them in v1.)

## 9. Backend mappings

Both columns were read from code: PersonaPlex through the current adapter `/opt/voice-live/server.py` (`/v1/realtime`
toward the host, the PersonaPlex socket behind it; this is what plugin 1 wraps), AmphionLive from
`model_serving/amphionlive1/server.py` and `batched_server.py`. "Gap" is what that backend cannot express or the wrapper
must add; none is hidden.

| Normalized | PersonaPlex via adapter | AmphionLive native | Gap |
| --- | --- | --- | --- |
| `hello` / `hello.ack` | none: `GET /healthz` `{ok,busy}`; WebSocket `/v1/realtime`, unversioned | none: `GET /healthz`, `GET /status` (batched) | Wrapper adds both, and a plugin version (Amphion: from `session.ready.model`). |
| manifest | static facts of the adapter (Opus 24 kHz, 512-frame pin, VAD/hold constants) | `session.ready` fields (`input_sample_rate`, `output_sample_rate`, `frame_ms`, `user_asr`, `session_update`, `interruption`, `model`) and CLI flags | Both: values are deployment configuration, so the wrapper reports what it was started with. |
| `session.open` | first text frames: `conversation.item.create` `input_text` (the seed) **or** `baken.live_context.v1`; persona, voice, delegate mode are adapter **process config** (`VOICE_LIVE_TEXT_PROMPT`, `VOICE_LIVE_VOICE_PROMPT`, `VOICE_LIVE_DELEGATE`) sent upstream as `text_prompt`, `voice_prompt`, `seed_prefill`, `delegate` URL query parameters | first message `session.start {mode, instructions, base_prompt:false, memories, voice \| voice_sample, prompt_language, session_tools, greeting}` | **PersonaPlex:** persona and voice are not per call today; the plugin must take them from `session.open` (stage 3 change). The prompt rides in the URL (prompt URL logging is not certified). Context is dropped when a seed is present. The context block is capped at 1 024 bytes / 8 rows (host side). **Amphion:** `instructions` (up to 12 000 characters) replaces `memories`, so the wrapper renders persona, summary and turns into one `instructions` string; `locale` maps only to `prompt_language` `en`/`zh`; an unknown `voice` silently becomes the default unless the wrapper pre-validates. |
| `session.ready` | `session.created` `{session:{call_id,input_audio_format,output_audio_format,sample_rate_hz,turn_detection}}` | `session.ready` | Neither echoes applied persona/context; wrapper builds `effective`. |
| `audio.in` | `input_audio_buffer.append` base64 Ogg/Opus 24 kHz mono, at most 64 KiB; a non-mono or malformed stream ends the call `voice.v2.unsupported_codec` | binary PCM16 16 kHz mono, any packet size | PersonaPlex offers `opus_ogg` only (no `pcm16`); Amphion offers 16 kHz natively and needs a plugin resampler to take the client's 24 kHz. A non-Opus plugin makes the relay a codec bridge (Opus <-> PCM16 at one rate): stage 2 work, today the relay never touches audio bytes. |
| `input.text` | none after the opening seed | `input.text` `{role:"user",text}` | PersonaPlex: `text_input:false`. |
| `input.commit` / `input.clear` | `input_audio_buffer.commit` / `.clear`, only with `turn_detection:none` | none | Amphion cannot be `host_vad`: the model owns turn-taking, so manual commit is not offered. |
| `session.update` / `.updated` | `session.update` with `session.turn_detection` `server_vad`\|`none` -> `session.updated` | `session.update` of `session_tools` and `voice` / `voice_sample` -> `session.updated`; an invalid one is a non-fatal `error` `session_update_invalid` | The two backends update disjoint fields; `session_update` in the manifest says which. |
| `user.turn.started` / `.ended` | `input_audio_buffer.speech_started` `{item_id,audio_start_sample}`; `speech_stopped` `{audio_end_sample}` then `committed` | **none** (no user-turn events; only `user.text` captions, and `yield`) | Amphion: `user_turn_events` is `derived` at best (from caption deltas) or `none`. Sample positions are derivable from its 80 ms frame clock, but there is no turn signal to attach them to. The client's "user is speaking" state is only driven by `barge_in` there. |
| `user.transcript.partial` / `.final` | `conversation.item.input_audio_transcription.delta` (adapter-side STT, `VOICE_LIVE_STT_PARTIAL_S`); final: user `conversation.item.done` transcript | `user.text` `{delta, final:false}` / `{final:true, text}`, only with `--user-asr` (off by default) | PersonaPlex partials depend on an external STT service. Amphion: captions only when started with `--user-asr`. |
| `reply.started` | `response.created` + `conversation.item.created` (assistant); ids `resp_N`, `item_aN` | `reply.started {frame, forced?}` | Amphion has no ids: the wrapper mints `response_id`/`item_id`. |
| `reply.text` | `response.audio_transcript.delta` | `reply.text {frame, delta}` | Neither aligns text to audio samples. |
| `reply.audio` | `response.audio.delta` `{sample_offset, delta}` (one fresh Ogg stream per item) | binary PCM16 48 kHz, one 160 ms patch (7 680 samples) per message | Amphion: no `reply` id on the audio; the wrapper attributes patches to the current reply, computes `sample_offset`, resamples to the negotiated rate, and drops patches of a yielded reply. |
| `reply.done` | `response.audio.done` + `response.audio_transcript.done` + `conversation.item.done` + `response.done {status}` | `reply.done {frame, reason, text}`; `reason` in `eos`, `yield`, `next_reply`, `tool_rejected`, `session_end`, `context_limit` | `eos` -> `completed`; `yield`, `next_reply`, `context_limit`, `tool_rejected` -> `incomplete`; `session_end` -> `incomplete`. |
| `barge_in` | `speech_started` over a reply (adapter VAD rules, or an upstream `flush`); audio is withheld until confirm / decline / 1.5 s (3 s of withheld audio max): `resumable: true` | `yield {frame, prob}`: the talker already stopped: `resumable: false`, `rule: model_yield` | PersonaPlex's detector is adapter VAD heuristics, not the model's. Amphion's is model-native but not holdable, so the client's "not the enrolled speaker, keep playing" path cannot resume an Amphion reply. |
| `reply.cancel` | `response.cancel` -> acks to PersonaPlex | **none** | Amphion cannot be told to stop mid-reply; the wrapper can only stop forwarding audio, while the model still believes it spoke. Another reason Amphion is `barge_in: native` only. |
| `item.truncate` / `item.truncated` | `conversation.item.truncate` -> acks (seconds) to PersonaPlex; `conversation.item.truncated` and a trimmed `conversation.item.done` | none: the wrapper answers `item.truncated` itself (clamped to the delivered length) and tells the model nothing | Amphion's model is never told what the user heard, and its text is not attributable to samples: `item.truncated.text` is absent. |
| `barge_in.declined` | `voice.barge_in.declined` -> resume | none: ignored | See `barge_in`. |
| `playback.progress` | `output_audio_buffer.progress` -> acks `{epoch,pos,played,drops,buf}` in seconds to PersonaPlex | none: accepted and ignored | Amphion has no playback feedback input. (Its `playback_edits` / `audio.segment` / `audio.retract` are output-side edits with no normalized event in v1.) |
| `tool.call` | `response.function_call_arguments.done` `{name:"delegate_to_chat", call_id:"delegate_N", arguments:"{\"request\":...}"}`, only when `VOICE_LIVE_DELEGATE=client` and PersonaPlex announced `delegate_mode` v1 | `tool_call {frame, text, name, arguments:{k:v strings}}`; delegation mode's contract tool is `delegate` with `kind` (`task`, `interrupt`, `cancel`) and `text`; host tools via `session_tools` | Amphion's `interrupt` and `cancel` kinds have no v1 counterpart (v1 has no per-delegation cancel); the wrapper answers them locally (`result stopped`) and forwards only `task` as `delegate_to_chat {request}`. |
| `tool.status` | `helper` events -> `conversation.item.created`/`done` `function_call` rows `helper_<id>` (`lookup`\|`action`, phases) | `tool_call.rejected {reason,tokens}` (an invalid generated call) | Amphion has no helper phases; a rejection is `tool.status` phase `refused`. |
| `tool.progress` | **none** (PersonaPlex takes no progress; `accepts_progress:false`) | `input.text` `{role:"tool",text:"progress\n..."}` | PersonaPlex: ignored. |
| `tool.result` / `tool.error` | `conversation.item.create` `function_call_output` -> answer frame `0x0A {v:1,id,turn,answer \| error}` | `input.text` `{role:"tool",text:"result done\n<text>"}` / `result failed` / `result stopped` | Error codes are collapsed: PersonaPlex passes the code string through, Amphion has only "failed". |
| `tool.cancelled` | upstream `delegate_cancel`; the adapter forgets the call but **emits nothing to the host** | none | PersonaPlex wrapper must forward it; Amphion never sends it. |
| `end` / `ended` | `voice.end` -> `voice.ended {reason}` (`user_goodbye`, `idle`, `agent_unavailable`, `device_changed`, `client_end`, `setup_failed`, `error`) | `session.end` (batched) or socket close; **no end event** | Amphion: the wrapper synthesizes `ended`. |
| `end.proposed` / `end.cancel` | `voice.end_proposed {proposal_id,reason,grace_ms}` (goodbye regex on final transcripts, 120 s idle) / `voice.end_cancel` | none | Amphion: `end_proposals:false`; the host may derive goodbye from `user.transcript.final` when captions are on. |
| `session.notice` | none | `session.continued {reason:"context_limit", context_tokens}`, and `session.updated` `tools_changed` | PersonaPlex: none. |
| `stats` | none (log lines) | `stats {frame, backlog_frames, input_lag_ms, frame_ms_p50, frame_ms_max}` every 2 s | PersonaPlex: none. |
| `error` | `error {type, code, message?}`: `voice.busy`, `voice.upstream_unreachable`, `voice.upstream_timeout`, `voice.upstream_bad_response`, `voice.v2.unsupported_codec`, `internal` | `error {message}` free text (`server full`, `another session is running`), plus a few with `code` (`session_update_unsupported`, `session_update_invalid`, `prompt_test_unavailable`, `recording_unavailable`) | Amphion errors are mostly free text: the wrapper classifies by message and must keep the match list in one place. Free text never reaches a client. |
| `context_too_large` | **not detected**: the model server raises `Cannot pin N frames`; the adapter reports a setup timeout | `ValueError: instructions must be text of at most 12000 characters` as a free-text `error` before `session.ready`; the 16 384-slot Thinker cache is not checked at open | PersonaPlex wrapper must tokenize with the deployed SentencePiece model and reject before upstream; Amphion wrapper must pre-check characters and tokens. |

What both can express with no gap: audio in/out, reply started/text/audio/done with ids (minted for Amphion), end
reasons, error codes, delegation call and result (PersonaPlex when `VOICE_LIVE_DELEGATE=client`), samples as the unit.
What only one can: user turn boundaries, resumable barge-in, truncation and playback acks, reply cancel (PersonaPlex);
text input, tool progress, live voice/tool update, voice cloning, a native yield (Amphion). The manifest exists so the
host asks for the first set only where it is offered.

## 10. Registration (informative; stage 2 owns it)

A plugin is registered by host configuration: `{name, endpoint, manifest?}` (the endpoint is loopback). `manifest` is
optional because the handshake returns it; a configured manifest is only a preflight cache and `hello.ack` wins. Swapping
backends is a configuration change plus a restart. No host or client code names a backend, and no backend-specific constant
(context size, sample rate, frame) lives in host code.

## 11. Fixtures

| File | Shows |
| --- | --- |
| `handshake-personaplex.json` | `hello`, `hello.ack` with the PersonaPlex manifest, `session.open`, `session.ready`. |
| `handshake-amphionlive.json` | The same for AmphionLive, plus binary audio placement (`bytes` + binary frame). |
| `happy-call.json` | A full PersonaPlex call: user turn with partials, final transcript, a reply with contiguous audio, playback report, end. |
| `barge-in.json` | Resumable barge-in confirmed by `item.truncate`, `item.truncated`, `reply.done` `incomplete`. |
| `barge-in-declined.json` | Resumable barge-in the client declines; the reply resumes. |
| `barge-in-model-yield.json` | A non-resumable native yield (AmphionLive). |
| `delegation.json` | Tool call, progress and result round trip (AmphionLive). |
| `delegation-failure.json` | Tool call answered by `tool.error` (PersonaPlex). |
| `context-too-large.json` | A stale-manifest `session.open` rejected with `context_too_large` and `ended` `setup_failed`. |
| `unknown-event-tolerance.json` | Unknown event type, unknown field, unknown enum value and a non-fatal unknown error code: all tolerated. |

A fixture is `{contract, version, case, description, scope, manifest_from?, steps}`. `scope` is `call` (starts at `hello`
or `session.open`) or `slice` (a stretch of an open call, after `session.ready`). A step is `{from: "host"|"plugin", frame}`
(one text frame), `{from, binary: {bytes}}` (the binary frame that follows an audio header with `bytes`), and may carry
`expect` for the unknown-tolerance cases. `manifest_from` names the handshake fixture whose `hello.ack` manifest
the case runs against. Audio payloads are synthetic bytes (not real Opus or PCM): fixtures prove framing, not codecs.
