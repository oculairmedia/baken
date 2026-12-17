# Voice Backend Plugin v1: the host relay and an out-of-process live-voice backend

Status: **proposed; contract and fixtures only.** Stage 1 of the pluggable live-voice backend work. No host, client or
adapter behaviour changes with this contract; stages 2 to 5 (host `BackendPlugin` port, PersonaPlex plugin,
AmphionLive plugin, conformance kit, `/opt/voice-live` under version control) build against it.

Fixtures: `docs/reference/contracts/voice-backend-plugin-v1/*.json` (this directory). Executable check:
`VoiceBackendFixtureTest` and `VoiceBackendRulesTest` (`:sharedLogic:jvmTest`, package `com.letta.mobile.data.voice.backend`) decodes every fixture frame through the models in
`android-compose/sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/voice/backend/` (`manifest/`, `wire/` and `timing/`),
re-encodes it to an equal JSON value, checks each frame's fields against the per-event shape table, and checks the
rules below that a fixture can prove (core versus extension gating, stage-clock ordering, context budget, persona identity,
sample contiguity, unknown tolerance).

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

**Size rule (owner decision, binding).** The core is small and event-based: a plugin that implements the core, and nothing
else, is a complete adapter, so a new model needs only the core. Delegation and tools, playback acknowledgements and
truncation, voice cloning, resume, typed input, mid-call updates, end proposals, diagnostics, host-supplied reply text and
paralinguistics are **optional extensions** the manifest offers and `session.open` names. Both duplex models (PersonaPlex,
AmphionLive) and cascade pipelines (speech recognition, then a language model, then speech synthesis) fit the same core.
Per-stage timestamps are part of the core from day one (section 5), so backends compare on latency, not by feel.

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
  only when the manifest says so (section 4, "Audio placement").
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
host   -> plugin   session.open   { ..., extensions: [names the host will use] }
plugin -> host     session.ready  { t_ms, effective: {...} }    (or: error, then ended)
   audio and events flow
either side        end / ended
```

- The plugin answers `hello` with the **highest** version both sides list, or with `error`
  `unsupported_contract_version` (fatal) then `ended`.
- `hello.ack.manifest` is the capability manifest (section 3). The host assembles the call against **this** manifest, so
  the plugin must wait at least `limits.setup_timeout_ms` after `hello.ack` for `session.open`. A plugin may also serve the
  same manifest at `GET /voice-backend/v1/manifest` so a host can preflight and cache it; the cache key is
  `plugin.name`, `plugin.version` and `manifest.revision`, and `session.open.manifest_revision` says which revision the
  host budgeted against.
- The plugin sends nothing between `hello.ack` and `session.open` except `error`/`ended`.
- `session.open` is also the instant the stage clock starts (section 5): `t_ms` is 0 when the plugin receives it.
- The host sends **no audio before `session.ready`**. A plugin ignores audio that arrives earlier (no error).
- `session.ready` or a fatal `error` answers `session.open` within `limits.setup_timeout_ms` (never more than 10 000 ms:
  the host's relay setup ceiling). Setup is **all-or-nothing**: a plugin never reports `session.ready` for a session it has
  silently degraded (trimmed context, substituted voice, dropped persona).
- `ended` is the plugin's last event; the plugin then closes the socket with code 1000. If the socket drops without
  `ended`, the host synthesizes `ended` with reason `error`. Events after `ended` or `end` are ignored.

## 2. Core and extensions

**The core** is the whole minimal adapter. Every plugin implements exactly these events and nothing else is required:

| Direction | Events |
| --- | --- |
| host to plugin | `hello`, `session.open`, `audio.in`, `input.commit` (only to a `turn_taking: host_vad` plugin), `reply.cancel`, `end` |
| plugin to host | `hello.ack`, `session.ready`, `user.speech_started`, `user.speech_ended`, `user.transcript.partial` (when `user_asr` is `partials`), `user.transcript.final`, `reply.started`, `reply.text`, `reply.audio`, `reply.done`, `barge_in`, `ended`, `error` |

That is: audio frames in; user transcript partial and final out; reply speech audio chunks out with the reply text deltas
alongside; an explicit barge-in/cancel signal (`barge_in` out, `reply.cancel` in); session open, end and typed errors; and, for a
backend whose turns the host decides, `input.commit`. Every plugin event carries the stage stamp `t_ms` (section 5).

**Extensions** are optional and negotiated. A plugin lists the ones it offers in `manifest.extensions` (an object: the
member is present exactly when offered, and carries that extension's parameters). The host names the ones it will use in
`session.open.extensions`, a subset of the manifest's; `session.ready.effective.extensions` echoes it. An event that belongs
to an extension is invalid unless the extension was offered **and** named. A plugin that receives one answers a non-fatal
`error` `capability_not_supported` and ignores the event. The host has no error frame to send, so a host that receives one
from a plugin ignores it and records the plugin's non-conformance in its own log. Unknown extension names are ignored on read.

| Extension | Adds | Events |
| --- | --- | --- |
| `tools` | The model calls host-offered tools; delegation to the real agent. Parameters: `delegation_tool`, `accepts_progress`, `max_tools`, `host_delegation` (optional, default `false`: the plugin takes host-originated results, section 7), `answer_progress` (optional, default `false`; requires `accepts_progress`: the plugin takes streamed answer chunks, section 7). | `tool.call`, `tool.status`, `tool.progress`, `tool.result`, `tool.error`, `tool.cancelled` (and `session.open.tools`) |
| `playback_feedback` | The honest playback ledger and truncation: what the user actually heard. | `playback.progress`, `item.truncate`, `item.truncated` |
| `barge_in_resume` | A tentative barge-in the host can decline; the plugin holds reply audio up to `hold_ms`. | `barge_in.declined` (and `barge_in.resumable`) |
| `voice_cloning` | `session.open.voice.clone_sample`; `sample` states the accepted sample. | none |
| `resume` | Reconnect within `window_ms` after a dropped socket. | `session.resume` (and `session.ready.resume_token`) |
| `input_control` | Typed text, a seeded opening and `input.clear`. Parameters: `text_input`, `seeded_opening`. | `input.text`, `input.clear` (and `session.open.opening`) |
| `session_update` | Mid-call changes; `fields` lists `turn_detection` and `voice`. (A `tools` update has no wire form in v1; a later revision defines it.) | `session.update`, `session.updated` |
| `end_proposals` | The plugin proposes ending (goodbye, idle). | `end.proposed`, `end.cancel` |
| `diagnostics` | Backend notices and periodic numbers. | `session.notice`, `stats` |
| `host_reply` | The host supplies the reply text and the plugin only speaks it: a cascade whose language model is the host's agent. | `reply.say` |
| `host_followup` | The host hands the plugin a short unprompted follow-up of the agent's (a reply in the call's own chat that no line of the call asked for) to say at the next natural pause. | `followup.say` (and `reply.started.followup_id`) |
| `paralinguistics` | Reserved: laughter, breaths and similar non-lexical output. Named in v1 so a plugin can advertise it; its events are defined in a later revision. | none yet |

Dependencies: an `opening` needs `input_control.seeded_opening`; resumable `barge_in` needs `barge_in_resume`. `turn_taking:
host_vad` needs nothing: `input.commit` is core.

### Minimal adapter checklist

A new model is done when it passes this list, with `extensions: {}`; `core-only-call.json` is a whole call that uses only it
and the contract test asserts a core-only plugin passes gating.

1. Serve one WebSocket per call on loopback, subprotocol `baken.voice-backend.v1`; answer `hello` with `hello.ack`
   (`contract_version`, `plugin`, `manifest`).
2. Publish a manifest: `pipeline`, `mode`, `turn_taking`, `barge_in`, `user_asr`, `timing`, `context` budget, `persona`,
   `audio_in`/`audio_out` formats, `voices`, `locales`, `limits`, and `extensions: {}`.
3. On `session.open`: start the stage clock at 0; measure persona and context against your budget and reject with
   `context_too_large` rather than truncate; reject an unknown voice, locale or format with its typed error; apply the persona
   as the call's instructions (no default identity); answer `session.ready` with `effective` echoing the request.
4. Take `audio.in` (convert to your model's format yourself). If `turn_taking` is `host_vad`, treat `input.commit` as the end of
   the user's turn.
5. Emit `user.speech_started` and `user.speech_ended` (`item_id`, positions in mic samples when you have them),
   `user.transcript.partial` (only if `user_asr: partials`) and `user.transcript.final`.
6. Emit a reply as `reply.started` (`in_reply_to` the user item), `reply.text` deltas, `reply.audio` chunks with contiguous
   `sample_offset`, and `reply.done` with `status` and `audio_samples`.
7. Barge-in: with `barge_in: native` emit `barge_in` when the user talks over a reply; with `barge_in: host` emit it with
   `source: host` on receiving `reply.cancel`. Either way stop audio and put `audio_stopped_ms` on the `reply.done`
   (`incomplete` or `cancelled`). `reply.cancel` is idempotent.
8. On `end`, answer `ended` and close; report failures as typed `error` events (`fatal` ones are followed by `ended`).
9. Stamp every event except `hello.ack` with `t_ms` (section 5).

## 3. Capability manifest

Returned in `hello.ack`. Every field is required unless marked optional. The model is `PluginManifest`.

| Field | Values | Meaning |
| --- | --- | --- |
| `revision` | string | Changes whenever any other field changes. |
| `pipeline` | `duplex` \| `cascade` | How the backend is built. Informational: it groups latency results; the host's behaviour never depends on it. |
| `mode` | `full_duplex` \| `turn_based` | Whether the backend listens while speaking, or alternates (a reply starts after a user turn ends). |
| `turn_taking` | `native` \| `host_vad` | `native`: the plugin decides turn boundaries and sends `user.speech_*` (its own model or VAD; the host does not care which). `host_vad`: the host decides and sends `input.commit` (core). |
| `barge_in` | `native` \| `host` | `native`: the plugin detects an interruption and sends `barge_in`. `host`: the host decides and sends `reply.cancel`; the plugin answers with `barge_in` `source: host` (section 6). |
| `user_asr` | `partials` \| `final` | Partials then a final, or a final only (a batch recogniser). A final is the minimum. |
| `timing` | `{clock, speech_boundaries}` | `clock` is `session_open_monotonic_ms`. `speech_boundaries` says what stamps `speech_start`/`speech_end`: `model`, `plugin_vad`, or `host_vad` (host-decided: section 5). |
| `context` | `{max_tokens, max_chars?, tokenizer}` | The context budget (section 8). `tokenizer` is `{family, name?, approx_chars_per_token, estimate_margin}`. |
| `persona` | `{max_chars?}` | Persona is core: the host always sends it. `max_chars` bounds it when the backend has a limit. |
| `audio_in`, `audio_out` | object | Section 4. |
| `voices` | `{presets: [{id, label?}], default?}` | Preset voices. Cloning is the `voice_cloning` extension. |
| `locales` | string[] | BCP-47 tags the plugin accepts in `session.open.locale`, or `["*"]`. |
| `limits` | `{max_sessions, setup_timeout_ms}` | Concurrent calls and the setup budget. |
| `extensions` | object | Section 2. |

Enumerated manifest values are closed sets with `unknown` on read. A host that reads `unknown` for a field it needs (`mode`,
`turn_taking`, `barge_in`) refuses the plugin at config time.

## 4. Audio, voices, locale

### Formats

An audio format is `{codec, sample_rate_hz, channels, frame_samples?, native?}`.

- `codec`: `pcm16` (signed 16-bit little-endian PCM, interleaved) or `opus_ogg` (an Ogg Opus stream; the first chunk of a
  stream carries the Ogg headers; a reply item's chunks are one continuous Ogg stream). Positions and lengths are always
  in **decoded samples**, for either codec.
- `frame_samples`: the codec's natural frame, informational (PersonaPlex 1 920 at 24 kHz = 80 ms).
- `native`: manifest only. `true` when the model runs at this format; `false` when the plugin converts to offer it.

`manifest.audio_in.formats` / `audio_out.formats` list what the plugin accepts from, and sends to, the host.
`session.open.audio_in` / `audio_out` is the host's choice from those lists; `session.ready.effective` confirms it. **The
plugin converts**: sample-rate conversion and any codec the model does not speak natively are plugin work. The host never
resamples. The host may transcode between `opus_ogg` and `pcm16` **at the same rate** (it already holds an Opus codec for
that), so a plugin that only offers `pcm16` at the client's 24 kHz still serves the unchanged client. A plugin that cannot
offer a usable format fails setup with `unsupported_audio_format`.

Sample positions count in the **negotiated** rate: mic positions in `audio_in.sample_rate_hz`, reply positions
(`sample_offset`, `audio_samples`, `played_samples`, drops) in `audio_out.sample_rate_hz`. The mic timeline starts at the first
sample of the first `audio.in` after `session.ready`. Each reply item's timeline starts at 0 and is contiguous: no gaps, no
overlap.

### Audio placement

Declared per direction by `manifest.audio_in.transport` / `audio_out.transport`:

- `base64`: the event carries `audio`, base64 of the chunk.
- `binary`: the event carries `bytes` (the chunk length) and **no** `audio`; the very next WebSocket frame is a binary frame
  of exactly that many bytes, with nothing interleaved.

`max_event_bytes` (65 536 for the reference plugins, the host's `MAX_LIVE_AUDIO_BYTES`) bounds one chunk decoded. A larger
chunk is `invalid_event` (non-fatal), not truncated.

### Voices, locale

- `session.open.voice` is `{id?, clone_sample?}`. `id` must be one of `voices.presets` (or absent: the default). A plugin
  **rejects** an unknown id with `unsupported_voice` instead of silently using the default (AmphionLive's `session.start`
  falls back silently today; its plugin must validate first). `clone_sample` is `{codec, sample_rate_hz, audio}` (base64),
  accepted only with the `voice_cloning` extension and within its `sample`; otherwise `unsupported_voice`. A voice id names
  a timbre, never an identity.
- `session.open.locale` must be in `manifest.locales`, else `unsupported_locale`.

## 5. Stage clock and timestamps (core)

Latency is compared on the same definitions or not at all. **Every plugin event carries `t_ms`** except `hello.ack`
(which precedes `session.open`); `error` and `ended` carry it too unless the plugin never received `session.open`.

- `t_ms` is an integer of a **monotonic** millisecond clock that is **0 at the instant the plugin receives `session.open`**
  (`manifest.timing.clock` is `session_open_monotonic_ms`). It never uses wall time and is never adjusted.
- The host's events carry no stamp. The host measures its own side against the same events' arrival; a plugin never
  needs the host's clock.
- A plugin stamps an event **when it writes it to the socket**, and writes an event **when its condition is established**, not
  batched later. `t_ms` is non-decreasing across the plugin's event stream. A stamp is therefore both "when it happened" and
  "when the host could first know".

### The stages

| Stage | Where it is stamped | Exact meaning |
| --- | --- | --- |
| `speech_start` | `user.speech_started.t_ms` | The instant the plugin **confirmed** the user began speaking (after any start-confirmation window it applies), not the onset. The onset's mic position is `audio_start_sample`; confirmation latency is `t_ms` minus the onset's mic time. |
| `first_partial` | `t_ms` of the first `user.transcript.partial` of the item | The first words of the user's turn were written. Absent when `user_asr` is `final`. |
| `speech_end` | `user.speech_ended.t_ms` | The instant the plugin **decided** the user finished (the endpoint decision, after its hangover), not when the sound stopped (`audio_end_sample`). With `speech_boundaries: host_vad` it is the instant the plugin received `input.commit`, and `speech_start` is the instant the first `audio.in` of the turn was received. |
| `final_transcript` | `user.transcript.final.t_ms` | The authoritative text of the turn was written. |
| `reply_started` | `reply.started.t_ms` | The first reply token was produced, or the backend decided to answer, whichever came first (a duplex model opening a reply; a cascade's language model emitting its first token). May precede `speech_end` for a model that answers early. |
| `first_audio_out` | `t_ms` of the first `reply.audio` of the item | The first chunk of reply audio was written. |
| `barge_in_received` | `barge_in.t_ms` | The plugin **has** the interruption: with `barge_in: native` the instant its detector confirmed the user talked over the reply; with `barge_in: host` the instant it received the host's `reply.cancel`. |
| `audio_stopped_after_barge_in` | `reply.done.audio_stopped_ms` | After this instant **no more audio of the item is written** (the last `reply.audio` written, or the instant buffered audio was discarded, whichever is later). Required on a `reply.done` of an interrupted or cancelled reply; absent on `completed`. |
| `end` | `ended.t_ms` | The plugin wrote `ended`. |

Further events (`reply.done`, `reply.text`, tool events) carry `t_ms` too; they are not stages.

### Derived latencies (all signed differences on the one clock)

| Metric | Definition |
| --- | --- |
| response latency | `first_audio_out - speech_end` of the reply that answers the turn (`reply.started.in_reply_to`). |
| decision latency | `reply_started - speech_end`; negative when the model began before the user finished. |
| first-partial latency | `first_partial - speech_start`. |
| transcript latency | `final_transcript - speech_end`. |
| interruption stop time | `audio_stopped_after_barge_in - barge_in_received`. |
| utterance | `speech_end - speech_start`. |

### Ordering invariants (the contract test asserts them on every fixture)

1. Stamps are non-negative integers and non-decreasing in event order.
2. Per user item: `speech_start <= speech_end`; `speech_start <= first_partial <= final_transcript`; `speech_end <= final_transcript`.
3. Per reply: `reply_started <= first_audio_out`; `first_audio_out <= reply.done`; the answered user item's `speech_start <= reply_started`.
4. Per interrupted reply: `reply_started <= barge_in_received <= audio_stopped_after_barge_in <= reply.done`, and
   `audio_stopped_after_barge_in >=` the stamp of the item's last `reply.audio`.
5. An interrupted or cancelled reply (`reply.done` `incomplete` or `cancelled` after a `barge_in`) has `audio_stopped_ms`.
6. `ended.t_ms` is at least every other stamp of the call.

`reply.started.in_reply_to` (optional) names the user item the reply answers; it is how a latency is attributed. A plugin that
cannot attribute a reply (a model that speaks unprompted) omits it, and no response latency is computed for that reply.

## 6. Core events

All events are text frames. **H→P** host to plugin; **P→H** plugin to host. The per-event field sets below are enforced by the
model's shape table (`BackendEventShapes`) and the contract test: a frame may carry only the listed fields plus `type`, and
must carry every required one. Every P→H event below also carries required `t_ms` (section 5) and is not repeated per row.

`hello` (H→P): `{"type":"hello","contract_versions":[1],"host":{"name":"baken-host","version":"1.0.0"}}`.
`hello.ack` (P→H): `{"type":"hello.ack","contract_version":1,"plugin":{"name":"...","version":"..."},"manifest":{...}}`.

`session.open` (H→P). Required: `binding`, `agent`, `persona`, `audio_in`, `audio_out`, `turn_taking`, `barge_in`,
`extensions`. Optional: `manifest_revision`, `context`, `voice`, `locale`, `opening`, `tools`.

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
  "extensions": ["tools", "playback_feedback", "barge_in_resume"],
  "tools": [{"name": "delegate_to_chat", "description": "...", "parameters": {"type": "object", "properties": {"request": {"type": "string"}}, "required": ["request"]}}]
}
```

- `binding` carries the call, agent, conversation and context revision the host authorized: the four values
  `X-Baken-Live-Context` carries today (`live-context-v1`). The plugin treats them as opaque ids and never puts them in
  model-visible text.
- `agent` is the agent's identity: `id` and an optional display `name`. Section 9: the name does not license introductions.
- `persona.introduce_by_name` is required and, in v1, **always false**.
- `persona.closing` is optional: host-written identity text the plugin places **last** in its model's instructions (section 9,
  rule 5). Absent, `null` or blank: there is none. A plugin that does not know the field ignores it (readers ignore unknown
  fields); a plugin that knows it and receives a non-string answers `invalid_session_open` with `detail.field` `persona`.
- `context` is absent for a call with no selected conversation. `recent_turns` is required inside it (may be empty); `summary`
  and `token_estimate` are optional. Roles are `user` | `assistant`.
- `extensions` is required (may be empty): the extensions the host will use. `opening` and `tools` are legal only with the
  extensions that carry them.
- `opening` is `{"kind":"reply_to_user_text","text":"..."}`: the agent answers this text first as if the user had said it
  (PersonaPlex `seed_prefill`, AmphionLive `input.text` role `user`). Absent: the agent waits for the user (today's held start).
- `turn_taking` and `barge_in` repeat the host's choice, which must equal the manifest's (v1 has no negotiation here; a
  mismatch is `invalid_session_open`).

`session.ready` (P→H). Required: `effective`, `t_ms`. Optional: `resume_token` (extension `resume`).
`effective` echoes what the plugin applies: `audio_in`, `audio_out`, `voice_id`, `locale`, `turn_taking`, `barge_in`, `tools`
(accepted tool names), `extensions`. It must equal what was asked (all-or-nothing), so it is the host's proof that nothing was
substituted.

`audio.in` (H→P): `{"type":"audio.in","audio":"<base64>"}` or `{"type":"audio.in","bytes":3840}` + one binary frame. Exactly one
of `audio`, `bytes`. Continuous mic audio including silence; the microphone is the clock.

`user.speech_started` (P→H): `{"type":"user.speech_started","t_ms":3380,"item_id":"item-u1","audio_start_sample":24000}`.
Required: `item_id`, `t_ms`. Optional: `audio_start_sample` (onset, first mic sample of the speech).
`user.speech_ended` (P→H): `{"type":"user.speech_ended","t_ms":5780,"item_id":"item-u1","audio_end_sample":72000}`.
Required: `item_id`, `t_ms`. Optional: `audio_end_sample`. The turn is now an item.

`user.transcript.partial` (P→H): `{"type":"user.transcript.partial","t_ms":3900,"item_id":"item-u1","delta":"what did we"}`. Append-only
and ordered, before the turn's `user.transcript.final`. Only when `user_asr` is `partials`. The host relays each to the client as
`conversation.item.input_audio_transcription.delta` (voice-endpoint-v2, *Live user words*).
`user.transcript.final` (P→H): `{"type":"user.transcript.final","t_ms":5990,"item_id":"item-u1","text":"What did we decide about the trip?"}`.
The authoritative text; it may differ from the deltas. Always sent.

`reply.started` (P→H): `{"type":"reply.started","t_ms":6120,"response_id":"resp-1","item_id":"item-a1","in_reply_to":"item-u1"}`. Required:
`response_id`, `item_id`, `t_ms`. Optional: `in_reply_to`, `followup_id` (only with `host_followup`, section 7: the reply speaks
that follow-up, and then carries no `in_reply_to`). The plugin mints ids when its backend does not.
`reply.text` (P→H): `{"type":"reply.text","t_ms":6130,"response_id":"resp-1","item_id":"item-a1","delta":"You leaned toward"}`. Display text of what the
agent is saying; not aligned to audio samples.
`reply.audio` (P→H): `{"type":"reply.audio","t_ms":6290,"response_id":"resp-1","item_id":"item-a1","sample_offset":0,"samples":1920,"audio":"<base64>"}`
or `"bytes": N` + binary frame. Required: `response_id`, `item_id`, `sample_offset`, `samples`, `t_ms`, exactly one of
`audio`/`bytes`. `sample_offset` equals the previous chunk's `sample_offset + samples`.
`reply.done` (P→H): `{"type":"reply.done","t_ms":6460,"response_id":"resp-1","item_id":"item-a1","status":"completed","audio_samples":5760,"text":"..."}`.
Required: `response_id`, `item_id`, `status` (`completed` | `cancelled` | `incomplete` | `failed`), `audio_samples` (total
delivered), `t_ms`. Optional: `text` (the whole reply text), `audio_stopped_ms` (section 5; required after an interruption).

`barge_in` (P→H): `{"type":"barge_in","t_ms":9400,"reply_item_id":"item-a1","user_item_id":"item-u2","audio_start_sample":168480,"source":"plugin","resumable":true}`.
Required: `reply_item_id`, `source` (`plugin` | `host`), `t_ms`. Optional: `user_item_id` (the user item the speech will become, when
known), `audio_start_sample`, `resumable` (default false).

- `source: plugin` (`barge_in: native`): the plugin detected the user talking over a reply. `resumable: false` (default): the plugin
  has already stopped the reply (a model-native yield); the reply ends with `reply.done` `incomplete`.
  `resumable: true` needs `barge_in_resume`: the plugin withholds reply audio, waits up to `hold_ms` for the host
  (`reply.cancel` or `item.truncate` confirms; `barge_in.declined` resumes), and confirms the cut itself when the hold lapses.
- `source: host` (`barge_in: host`): the host sent `reply.cancel`; the plugin answers with `barge_in` stamped at receipt, then
  stops, and ends the reply `cancelled` with `audio_stopped_ms`. The host relays a native `barge_in` to the client as a
  confirmed interruption (`input_audio_buffer.speech_started`) so the client clears playback.

`input.commit` (H→P): `{"type":"input.commit"}`. Only to a `turn_taking: host_vad` plugin: the host decided the user's turn ended. The plugin
stamps `speech_end` on receipt (`speech_boundaries: host_vad`) and then transcribes, thinks and speaks.

`reply.cancel` (H→P): `{"type":"reply.cancel","response_id":"resp-1"}` (`response_id` optional: the current reply). Idempotent: on a
reply that already stopped it answers nothing. With `barge_in: host` it **is** the barge-in signal.

`end` (H→P): `{"type":"end","reason":"client_end"}`; `reason` is `client_end` | `app_stopped` | `device_changed` |
`agent_unavailable` | `error`. Idempotent; the plugin answers `ended` and closes.
`ended` (P→H): `{"type":"ended","t_ms":15000,"reason":"client_end"}`. Last event. `reason` is the closed set `client_end`,
`app_stopped`, `device_changed`, `agent_unavailable`, `user_goodbye`, `idle`, `setup_failed`, `error`, `unknown`; it equals the host's
`end.reason` when the host ended the call. `setup_failed` for anything that fails before `session.ready`.

`error` (P→H): `{"type":"error","t_ms":35,"error":{"code":"context_too_large","fatal":true,"retryable":false,"detail":{"field":"context","max_tokens":375,"measured_tokens":590}}}`.
`error.code`, `error.fatal`, `error.retryable` are required; `detail` is optional and typed (`field`, `event`, `max_tokens`,
`measured_tokens`, `max_chars`, `measured_chars`). `fatal: true` is followed by `ended`. Free text never rides an error: the host
never forwards a plugin string to a client.

| `error.code` | Fatal | Retryable | Meaning | Today's host / wire code |
| --- | --- | --- | --- | --- |
| `unsupported_contract_version` | yes | no | No common version. | `voice.upstream_bad_response` |
| `unsupported_audio_format` | yes | no | No usable `audio_in`/`audio_out` pair. | `voice.v2.unsupported_codec` |
| `unsupported_voice` | yes | no | Unknown preset, or cloning unsupported / sample out of bounds. | `voice.upstream_rejected` |
| `unsupported_locale` | yes | no | Locale not in the manifest. | `voice.upstream_rejected` |
| `invalid_session_open` | yes | no | Malformed or inconsistent `session.open` (missing field, mismatch with the manifest, an unoffered extension named). | `voice.upstream_bad_response` |
| `context_too_large` | yes | no | `persona` + `context` exceed the plugin's exact measurement. `detail` says by how much. | new: stage 2 maps it (see below) |
| `busy` | yes | yes | At `limits.max_sessions`. | `voice.busy` |
| `backend_unavailable` | yes | yes | Model not loaded/ready, or the subprotocol was refused. | `voice.upstream_unreachable` |
| `setup_timeout` | yes | yes | Setup did not finish in `limits.setup_timeout_ms`. | `voice.upstream_timeout` |
| `backend_error` | yes | yes | The backend failed or answered something unexpected. | `voice.upstream_bad_response` |
| `capability_not_supported` | no | no | The host sent an event of an extension not offered or not named (plugin to host only; the host answers nothing in the other direction). Ignored. | none (host bug) |
| `invalid_event` | no | no | A known event was malformed, out of range or too large. Ignored. | none |
| `resume_unavailable` | yes | no | A resume token the plugin cannot honour (extension `resume`). | `voice.upstream_bad_response` |
| `internal` | yes | yes | Anything else. | `internal` |
| `unknown` | per `fatal` | per `retryable` | A code this reader does not know: act on `fatal`. | `internal` |

`context_too_large` has no client code today. Until stage 2 adds one (additive: v1 clients map an unknown code to `internal`),
the host fails the call with `voice.context_unavailable`, which it already uses for "context could not be provided".

## 7. Extension events

Each event is legal only when its extension (section 2) was offered and named. Plugin events carry `t_ms`.

- **`tools`.** `tool.call` (P→H) `{call_id, name, arguments}`; `arguments` is a JSON object, for `delegate_to_chat` `{request: string}`,
  1 to 8 192 UTF-16 code units, else the host answers `invalid_request`. A `call_id` is dispatched at most once per call, at most
  256 per call. `tool.status` (P→H) `{call_id, name, phase, text?}`: a timeline row for backend-internal helper work; `phase` is the
  client's `ItemPhase` closed set; `text` (the answer) only on `ready`/`spoken`, at most 300 characters. `tool.progress` (H→P)
  `{call_id, text, phase?, in_reply_to?}`: only when `accepts_progress`, else ignored; `in_reply_to` only on a host-originated
  one. When the manifest also has `answer_progress: true`, `phase: "answer"` marks an answer chunk. The host may send any number
  of answer chunks before the terminal event; each is the next non-overlapping suffix of the agent's reply, never a cumulative
  prefix, and the aggregate of answer chunks plus the final result is capped at 16 384 UTF-16 code units. A successful
  `tool.result` then carries only the remaining suffix; with no answer chunks it carries the whole reply as before. A plugin
  without `answer_progress` receives no answer chunks and gets exactly that legacy behaviour. `tool.result` (H→P) `{call_id, text}`
  and `tool.error` (H→P) `{call_id, code}` with `code` in `invalid_request`, `busy`, `upstream_unreachable`,
  `delegation_timeout`, `delegation_failed`, `unknown`; never free text. Exactly one of `tool.result`/`tool.error` answers a
  `call_id`, including after answer chunks; an error closes the call id without withdrawing chunks already delivered. The host
  times a delegation out after 60 000 ms. `tool.cancelled` (P→H) `{call_id, cause}` (`upstream_timeout` |
  `dropped` | `superseded`): the backend stopped waiting; a later result for that id is ignored. The delegated work runs on in the
  chat: v1 has no per-delegation cancel.
- **`tools`, host-originated delegation** (only when the manifest's `tools.host_delegation` is `true` and the call named `tools`).
  The host may delegate a user line to the agent by its own decision, with no `tool.call` before it (the Baken host asks its
  decision model, in parallel with the voice's own reply, whether the line needs a lookup or the agent). When it starts the
  delegation it sends `tool.progress` `{call_id, text, in_reply_to}` at once, so the model knows a result is coming and says it
  is looking instead of improvising: `text` is host-written, short, in the voice's own words (the Baken host sends "Looking that
  up now; the answer will come in a moment."), and names no other party. It answers with
  `tool.result` `{call_id, text, in_reply_to}`: `call_id` starts with `host_` (the prefix is reserved for the host: a plugin never
  issues a `call_id` that starts with `host_`), and `in_reply_to` is the `item_id` of the user line (its `user.transcript.final`)
  the result answers. `in_reply_to` rides only on a host-originated progress, result or error. The plugin hands the progress to its
  model as an interim tool note and the result as the tool output for that line, exactly as it hands over the progress and
  result of the model's own call, and the model speaks it (`reply.*` as for any reply). The lookup-started progress is sent once,
  before any answer chunk or terminal event. With `answer_progress`, repeated `phase: "answer"` chunks may follow it with the same
  host `call_id` and `in_reply_to`; the terminal result carries the remaining suffix. Without it, the single lookup progress and
  full result behave exactly as before. Each host `call_id` is answered once; a repeated or malformed result or lookup-started
  progress, or an answer chunk for an unknown line or after its result, is a non-fatal `invalid_event` and is ignored.
  Rules the host keeps: **one delegation per user line.** A model `tool.call` is attributed to the user item of the latest
  `user.*` event before it. The host does not delegate a line the model already delegated; if the model calls the delegation tool
  for a line the host is already delegating, the host answers the model's `call_id` with that delegation's result (a `tool.result`
  without `in_reply_to`, or `tool.error`) and sends no host-originated result for it. With `answer_progress`, a visibly started
  host delegation is always closed under its own id first, even when model ids joined it: `tool.result` `{call_id, text,
  in_reply_to}` with the remaining suffix, or on failure `tool.error` `{call_id, code, in_reply_to}` after any chunks already sent;
  every joined model id is then answered with the full reply (early or late join alike), or the same error, so a plugin that has
  already handed that full reply over under the host id (the same text, in the same user turn) closes the model's call as
  complete without repeating it. Without `answer_progress`, a failed host delegation sends nothing and a joined line sends no
  host result, as before. The delegated request is the user's line,
  preceded by the last few turns of the call when there are any, so references ("that", "same with Vancouver") resolve.
  `answer-progress.json` covers both streamed delegation directions and a streamed host delegation that fails;
  `answer-progress-legacy.json` covers a plugin without the new capability.
- **`playback_feedback`.** `playback.progress` (H→P) `{item_id, played_samples, dropped, buffered_samples}`: `played_samples` is
  cumulative, `dropped` is half-open `[from, to)` ranges of the item since the previous report (cleared audio counts as
  dropped). `item.truncate` (H→P) `{item_id, played_samples}`: how much the user heard; the rest is discarded; idempotent, clamps to
  the item's length. `item.truncated` (P→H) `{item_id, played_samples, text?}`: clamped; `text` is the item's text up to the heard
  position, present only when the plugin can attribute text to audio. A plugin that does not offer it still ignores nothing
  silently: the host never sends these events to it.
- **`barge_in_resume`.** `barge_in.declined` (H→P) `{item_id?}`: the speech was not the enrolled user; resumes a held reply.
- **`resume`.** `session.ready.resume_token` is an opaque string; after a socket drop the host may, within `window_ms`, run
  `hello`/`hello.ack` and send `session.resume` `{resume_token}` instead of `session.open`; the plugin answers `session.ready` (same
  `effective`) or fatal `resume_unavailable`. Sample counters continue; unplayed reply audio is not replayed. Without the extension a
  dropped socket ends the call.
- **`input_control`.** `input.text` (H→P) `{role, text}`: typed user text (`text_input`). `input.clear` (H→P) `{}`: drop uncommitted input.
  (`input.commit` is core, not here.)
- **`session_update`.** `session.update` (H→P) `{turn_detection?, voice_id?}` (`auto` | `manual`; a preset voice id string, the same name as `effective.voice_id`); `session.updated` (P→H) echoes
  the applied fields. A rejected update is a non-fatal `error` (`invalid_event` or `capability_not_supported`) and the call goes on.
- **`end_proposals`.** `end.proposed` (P→H) `{proposal_id, reason, grace_ms}` with `reason` `user_goodbye` | `idle`; `end.cancel`
  (H→P) `{proposal_id}`.
- **`diagnostics`.** `session.notice` (P→H) `{notice, context_tokens?}` (the backend continued the session in place, e.g. AmphionLive
  `session.continued`); `stats` (P→H) `{values}`: numbers the host may log, never act on.
- **`host_reply`.** `reply.say` (H→P) `{in_reply_to, text, done}`: after `user.transcript.final` the host streams the reply text for the user
  item `in_reply_to`; `done: true` ends it. The plugin speaks it and reports `reply.started`, `reply.text` and `reply.audio` as for
  any reply; its `reply.text` deltas are the host's text. The language model is the host's agent, so the plugin owns no model.
- **`host_followup`.** `followup.say` (H→P) `{followup_id, text}`: an unprompted follow-up of the agent's, for the plugin to say at
  the next natural pause. It answers no user item, so it has no `in_reply_to` (unlike `reply.say` and a host-originated
  `tool.result`). `followup_id` matches `[A-Za-z0-9_-]{1,128}`; `text` is 1 to 280 characters and is the agent's own words (the
  first sentence or two of a reply the agent wrote in the call's own conversation that no line of the call asked for, such as the
  answer to a mailbox request landing later), never system, tool, reminder or mailbox text. The host sends it only to a plugin
  whose manifest offered `host_followup` and whose call named it, each `followup_id` once, at most **256** follow-ups per call
  (the one per-call limit: the host sends no more, and a plugin may refuse one past it as a non-fatal `invalid_event`), and
  nothing after `end`.
  The plugin speaks it **only at a natural pause**: never while the user is speaking and never while a reply is playing; it holds
  the follow-up until such a pause (several are said in the order received), and drops every follow-up not yet spoken when the
  call ends. It speaks it as any reply: `reply.started` (with `followup_id` echoed and no `in_reply_to`), `reply.text`,
  `reply.audio`, `reply.done`, and a barge-in cuts it like any reply (`barge_in`, `reply.done` `incomplete` with
  `audio_stopped_ms`); a cut follow-up is not said again. Each `followup_id` is spoken at most once: a repeated id, an empty or
  over-long `text` or a malformed id is a non-fatal `invalid_event` and is ignored. A plugin whose voice is its own model
  (AmphionLive) may let the model say the follow-up in its own words, but **must not add content**: no new facts, offers,
  questions or commentary beyond what `text` says. A cascade speaks `text` as given.

## 8. Context rules

The host owns the prompt's content and its size; the plugin owns how that content is rendered into its backend.

1. **The manifest is the budget.** `context.max_tokens` is the most tokens the host may spend on `persona.text` plus
   `persona.closing` plus `context.summary` plus every `recent_turns[].text`, **net of the plugin's own fixed overhead** (system tags, voice prompt
   frames, silence frames, its wrapper text). `context.max_chars`, when present, is a second bound over the same text (the
   sum of their characters); the host satisfies both. This replaces the 1 KB / 8-row constants in `LiveContext.kt` and
   `live-context-v1`; stage 2 removes them from the host.
2. **The tokenizer hint** (`family`, optional `name`, `approx_chars_per_token`, `estimate_margin`) lets the host budget
   without the plugin's tokenizer: host estimate = `ceil(chars / approx_chars_per_token * (1 + estimate_margin))`, and the
   host fits under `max_tokens` by that estimate. `session.open.context.token_estimate` is the host's estimate (optional).
3. **Host assembly order when over budget:** the host never shortens `persona.text` or `persona.closing`. It drops the oldest `recent_turns`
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

## 9. Persona and identity

The plugin must not decide who the agent is.

1. `persona.text` is **required and non-empty**, written by the host from the agent. A plugin **must not substitute a default
   persona** when it is missing: it answers `invalid_session_open`. A plugin must not wrap, prepend or append any text that
   names an identity. Identity rules written by the host from the agent being called (its name, the name it answers to when
   asked, what it never calls itself) are part of `persona.text`, usually its first paragraph; they count in the persona's
   budget and the host trims the rest of the persona, never them, to fit.
2. **No hard-coded identity.** Nothing in a plugin, its configuration or its prompt templates may name the agent. The
   PersonaPlex adapter's default persona (`You are Alba, a warm, easygoing AI companion...`, `VOICE_LIVE_TEXT_PROMPT`) is
   exactly what this forbids; the PersonaPlex plugin removes it. A voice preset id such as `alba` names a timbre only.
3. **The agent does not introduce itself by name unprompted** (owner decision). The host's `persona.text` states it;
   `persona.introduce_by_name` is `false` to make it checkable. `agent.name` may be used so the agent can answer when
   asked who it is, and for plugins whose backend has a name or display field; it is never a reason for the model to
   volunteer it, and a plugin must not add it to the model's text on its own.
4. The fixtures' personas carry the instruction and none contains the agent name or a hard-coded one; the contract test
   asserts both.
5. **Identity opens and closes the instructions.** A small duplex model weighs the start and the end of its prompt over the
   middle, so identity written only at the start of `persona.text` is far from the conversation by the time the plugin has
   added its style, tool rules and the prior chat. `persona.closing` is the host's identity again, and a plugin that knows the
   field renders it **verbatim, as the final part of the model's instructions**, after the prior chat and every block of its
   own, separated as its other parts are. It is the only text a plugin places after the context, and like `persona.text` it is
   the host's, not the plugin's: rule 1's ban on adding identity text is unchanged. Budget: `persona.closing` counts in the
   persona (`persona.max_chars` bounds `persona.text` plus `persona.closing`) and in `context.max_tokens`/`max_chars`
   (section 8); the plugin reserves its separator in its fixed overhead and measures the text, refusing with
   `context_too_large` rather than cutting it. The host writes it from the agent: the agent's own short `identity` memory
   block when it has one (the same text that opens `persona.text`), else a one-paragraph restatement of its identity rules.
   Within the persona's share the host reserves the identity and the closing first and never trims them; the agent's longer
   persona is cut, then the chat (rule 3 of section 8). A plugin whose backend has no instructions to append to (PersonaPlex's
   pinned prompt, the legacy adapter) ignores it.

## 10. Backend mappings

Columns were read from code. **PersonaPlex** through the current adapter `/opt/voice-live/server.py` (`/v1/realtime` toward the
host, the PersonaPlex socket behind it; this is what plugin 1 wraps). **AmphionLive** from `model_serving/amphionlive1/server.py`
and `batched_server.py`. **Cascade** is the existing Baken speech path built from its servers: Fluid Speech Pro
(`/opt/voice-server/fluid_server.py`, `POST /v1/audio/transcriptions`, 16 kHz, batch, final text only), the agent (the host's own
turn path, `VoiceTurns`, text in and text out), and Reverb TTS (`/opt/voice-server/reverb_server.py`, `POST /v1/audio/speech`
`response_format: pcm`, streamed 24 kHz pcm16 chunks, one clip per sentence piece). A cascade plugin would own the microphone loop
the app runs on device today (`VadVoiceEar`, Silero VAD) and call those servers.

### Core events only

| Core event | PersonaPlex | AmphionLive | Cascade (Fluid + agent + Reverb) |
| --- | --- | --- | --- |
| `hello`/`hello.ack`, manifest | none: `GET /healthz`; unversioned WebSocket `/v1/realtime`. Wrapper adds both. | none: `GET /healthz`, `/status`; `session.ready` carries rates, `user_asr`, `model`. Wrapper adds both. | `GET /health` of each server; the plugin aggregates and reports its own manifest (`pipeline: cascade`, `mode: turn_based`, `user_asr: final`). |
| `session.open` (persona, context, voice, locale, audio) | first frame is a seed or `baken.live_context.v1`; persona and voice are adapter process config; prompt rides in the URL | `session.start {instructions, base_prompt:false, voice, prompt_language, ...}`; `instructions` up to 12 000 characters | Persona and context go to the plugin's own language model call (or stay with the host's agent: see gaps). Voice id selects a Reverb preset (`/v1/audio/voices`). Locale: `en`. |
| `input.commit` (host_vad only) | `input_audio_buffer.commit`, honoured only with `turn_detection: none` | none (the model owns turns): `turn_taking native` only | **the cascade's native mode**: the host (or the app's on-device `VadVoiceEar`) decides the turn; `mode turn_based`, `turn_taking host_vad` |
| `audio.in` | `input_audio_buffer.append` base64 Ogg/Opus 24 kHz mono | binary PCM16 16 kHz mono, any packet size | pcm16 16 kHz (Fluid's rate), or 24 kHz resampled by the plugin; buffered per turn. |
| `user.speech_started` / `user.speech_ended` | `input_audio_buffer.speech_started` `{item_id, audio_start_sample}` / `speech_stopped {audio_end_sample}` (adapter VAD) | **none** in the native protocol (no turn events); derived by the wrapper from `user.text` captions, or the wrapper's own VAD | With `host_vad`: `speech_start` is receipt of the turn's first `audio.in`, `speech_end` is receipt of `input.commit` (the host's VAD decides). |
| `user.transcript.partial` | `conversation.item.input_audio_transcription.delta` (external STT service, `VOICE_LIVE_STT_PARTIAL_S`) | `user.text {delta, final:false}`, only with `--user-asr` | **none**: Fluid is batch. `user_asr: final`, no `first_partial` stage. (A plugin may re-transcribe the growing buffer like PersonaPlex's adapter does.) |
| `user.transcript.final` | user `conversation.item.done` transcript | `user.text {final:true, text}` | Fluid's `text` for the finished turn. `final_transcript - speech_end` is Fluid's decode and ASR time (`asr_ms`). |
| `reply.started` | `response.created` + assistant `conversation.item.created` (ids `resp_N`, `item_aN`) | `reply.started {frame, forced?}`; no ids: the wrapper mints them | The first token of the language model (or the decision to answer). |
| `reply.text` | `response.audio_transcript.delta` | `reply.text {frame, delta}` | The language model's text deltas, sentence by sentence as the synthesiser receives them. |
| `reply.audio` | `response.audio.delta {sample_offset, delta}` (one fresh Ogg stream per item) | binary PCM16 48 kHz, one 160 ms patch per message; wrapper computes offsets and resamples | Reverb's streamed 24 kHz pcm16 chunks, in order; the first sentence is synthesised alone so playback starts after one short pass. |
| `reply.done` | `response.audio.done` + `response.done {status}` | `reply.done {frame, reason, text}`; `eos` -> completed, `yield`/`next_reply`/`context_limit`/`tool_rejected`/`session_end` -> incomplete | After the last Reverb chunk. |
| `barge_in` (native) | `speech_started` over a reply (adapter VAD rules, or an upstream `flush`), reply audio withheld: `resumable: true` | `yield {frame, prob}`: the model already stopped: `resumable: false` | `source: plugin` from the plugin's VAD over playback, or `host` (below). |
| `reply.cancel` | `response.cancel` -> playback acks to PersonaPlex | **none**: the wrapper stops forwarding audio; the model still believes it spoke | Abort the Reverb HTTP stream and the model call; the host-detected barge-in (`barge_in: host`) is this event. |
| `audio_stopped_ms` | wrapper's last audio write after the cut | wrapper's last audio write after `yield` | Last chunk written; bounded by Reverb's chunk granularity, since a clip already generated is dropped, not recalled. |
| `end`/`ended` | `voice.end` -> `voice.ended {reason}` | `session.end` or close; **no end event**: wrapper synthesizes `ended` | The plugin closes its streams and emits `ended`. |
| `error` | `error {type, code, message?}`: `voice.busy`, `voice.upstream_*`, `voice.v2.unsupported_codec`, `internal` | free-text `error {message}` mostly (`server full`, ...) plus a few `code`s | Fluid/Reverb HTTP failures map to `backend_error`/`backend_unavailable`; model 503 while loading is `backend_unavailable`. |
| stage stamps | adapter's `turn {...}` log line has speech start/stop, STT ms, first reply text/audio, reply cut reasons; wrapper adds `t_ms` | `frame` numbers on an 80 ms clock (frame f = f x 80 ms); wrapper adds `t_ms` | The plugin owns the whole loop, so all nine stages are directly measurable. |

Core-only is enough for all three. The two duplex models need no extension to hold a call; the cascade needs none either **when
its language model lives in the plugin**.

### Extensions the existing backends use

| Extension | PersonaPlex | AmphionLive | Cascade |
| --- | --- | --- | --- |
| `tools` | yes: `response.function_call_arguments.done` `delegate_to_chat`, answered by the `0x0A` frame; `helper` events -> `tool.status`; `delegate_cancel` -> `tool.cancelled` (adapter forgets it, emits nothing today); no progress; no `host_delegation` | yes: `tool_call` `delegate` kinds `task`/`interrupt`/`cancel` (only `task` maps to `delegate_to_chat`); progress via `input.text` role `tool`; `host_delegation`: a host-originated result is `input.text` role `tool` `result done` with no `tool_call_frame` | not needed: the agent is the model |
| `playback_feedback` | yes: `output_audio_buffer.progress`, `conversation.item.truncate` -> acks in seconds | no: accepted and ignored; the wrapper answers `item.truncated` itself, clamped, no text | optional; a cascade can trim the spoken-text record to what was heard |
| `barge_in_resume` | yes: pause, then confirm / decline / 1.5 s timeout | no: the yield is not holdable | no |
| `voice_cloning` | no | yes: `voice_sample` (16 kHz pcm16, 1.5 to 12 s) | no (Reverb has presets) |
| `input_control` | `input.clear`, seed opening; no typed text (`input.commit` is core: its `turn_detection: none` mode) | `input.text` typed text, seed opening | none needed (`input.commit` is core) |
| `session_update` | `turn_detection` | `voice` (`session_tools` updates are deferred: no v1 wire form) | optional |
| `end_proposals` | yes: goodbye regex, 120 s idle | no | optional |
| `diagnostics` | none | `stats`, `session.continued` | per-stage service timings |
| `host_reply` | no | no | **yes, for the existing path**: the language model is the host's agent |
| `host_followup` | no | yes: `followup.say` becomes a `result done` tool note (no `tool_call_frame`) the model says in its own words without additions, held by the plugin until the user is quiet and no reply plays; the model's next `reply.started` echoes `followup_id` | not needed on the existing path (the host's voice loop speaks follow-ups itself) |
| `resume` | no | no (in-place continuation is not a reconnect) | no |

### Gaps, honestly

- **Existing cascade needs `host_reply`.** The core carries transcripts out and audio out; it has no event for the host to hand
  the plugin text to speak. Today's Baken path uses the **host's real agent** as the language model, so a plugin wrapping Fluid and
  Reverb with that agent needs `host_reply` (one host-to-plugin event), or its own language model call to the agent, which a plugin
  cannot make (no credentials, by design). Decision for the owner: keep `host_reply` an extension (current text) or promote it to core.
- **AmphionLive: no user-turn events** (derived from captions at best), **no `reply.cancel`**, **non-resumable yield**, **no
  playback or truncation input**, **no end event**, no reply ids, free-text errors, a silent voice fallback, 24 kHz client audio
  needs a plugin resampler. `interrupt` and `cancel` delegation kinds have no v1 counterpart.
- **PersonaPlex:** persona and voice are process config today (default persona "Alba": exactly what section 9 forbids); context is
  dropped on seeded starts; the prompt rides in the URL (not certified); no typed text; `delegate_cancel` is swallowed; an oversized
  prompt fails as `Cannot pin 727 frames` -> setup timeout.
- **Cascade, plugin-owned stopping:** Reverb generates a whole clip per sentence piece (about 0.5 s on the 3090), so
  `audio_stopped_after_barge_in` after a cancel is bounded by dropping the stream, not by stopping generation; the GPU finishes the clip.
  The contract measures this honestly instead of hiding it.
- **Relay transcoding.** A `pcm16`-only plugin makes the relay an Opus-to-PCM bridge at one rate: stage 2 work, today the relay never
  touches audio bytes.
- **Stage stamps on duplex models** depend on the plugin's own VAD or the model's heads: `speech_start`/`speech_end` are the
  plugin's decisions, so they compare backends only together with `timing.speech_boundaries`.
- **`context_too_large`** is detected by neither backend today (sections 6 and 8).

## 11. Registration (host side, stage 2)

A plugin is registered by host configuration: `{name, endpoint, kind?, contract_version?}`. The endpoint is loopback (`ws://127.0.0.1:<port>/voice-backend/v1`),
`kind` is `contract` (default) or, until stage 3, `legacy_realtime` (the existing PersonaPlex adapter behind the host's translating shim), and
`contract_version` is the version the host expects (1). The manifest is not configured: the handshake returns it and the host reads it
from there. The host selects one registered backend by name. On the host: `BAKEN_VOICE_BACKEND` names the selection (default `personaplex`),
`BAKEN_VOICE_BACKENDS` is a JSON array of entries that adds to (or, by name, replaces) the built-in `personaplex` entry, and
`LETTA_VOICE_LIVE_URL` still points that built-in entry (default `ws://127.0.0.1:8999/v1/realtime`). A host with none of these set has no live
voice, as before. Swapping backends is a configuration change plus a restart. No host or client code names a backend, and no backend-specific
constant (context size, sample rate, frame) lives in host code: the relay reads the manifest the plugin returned. The host records
every plugin stage stamp (`speech_start` through `ended`) into its voice telemetry as one `VoiceBackend/live.stage` event per stage per call.

## 12. Fixtures

| File | Shows |
| --- | --- |
| `handshake-personaplex.json` | `hello`, `hello.ack` with the PersonaPlex manifest, `session.open` naming three extensions, `session.ready`. |
| `handshake-amphionlive.json` | The same for AmphionLive, plus binary audio placement and a seeded opening. |
| `handshake-cascade.json` | A **core-only** cascade (Fluid, agent, Reverb path): `mode turn_based`, `turn_taking host_vad`, no extensions, batch recogniser; the host's `input.commit` ends the turn. One full turn and end. |
| `host-reply.json` | The existing Baken path: speech in and out only, language model = the host's agent (`host_reply`). |
| `core-only-call.json` | **The minimal adapter**: a duplex model with `extensions: {}`, a whole call with a barge-in and a typed non-fatal error, using only core events. |
| `happy-call.json` | A full PersonaPlex call: partials, final, one reply, playback report, end. |
| `latency-trace.json` | **All nine stage stamps** of one interrupted turn and the derived latencies the test asserts. |
| `barge-in.json` | Resumable barge-in confirmed by `item.truncate`. |
| `barge-in-declined.json` | Resumable barge-in the client declines; the reply resumes. |
| `barge-in-model-yield.json` | A non-resumable native yield (AmphionLive), core only. |
| `cancel-host-barge-in.json` | Host-detected barge-in on a core-only cascade: `reply.cancel`, `barge_in` `source: host`, `cancelled`. |
| `delegation.json` | Tool call, progress and result round trip (AmphionLive). |
| `delegation-failure.json` | Tool call answered by `tool.error`; one dropped by the backend (PersonaPlex). |
| `host-followup.json` | An unprompted follow-up on a duplex call (`host_followup`): a `followup.say` that arrives while a reply plays is held until it ends, then spoken with `followup_id` echoed and no `in_reply_to`; a second one is cut by a barge-in like any reply. |
| `host-delegation.json` | Host-originated delegation (AmphionLive, `tools.host_delegation`): the voice answers a lookup line without calling the tool, the host's `tool.progress` (the lookup has started) and then its `tool.result`, both with a `host_` id and `in_reply_to`, arrive, and the model speaks the answer. |
| `context-too-large.json` | A stale-manifest `session.open` rejected with `context_too_large` and `ended` `setup_failed`. |
| `unknown-event-tolerance.json` | Unknown event type, field, enum value, error code and end reason: all tolerated. |

A fixture is `{contract, version, case, description, scope, manifest_from?, steps}`. `scope` is `call` (starts at `hello` or
`session.open` and ends with `ended`), `handshake`, or `slice` (a stretch of an open call). A step is `{from: "host"|"plugin", frame}`
(one text frame), `{from, binary: {bytes}}` (the binary frame that follows an audio header with `bytes`), and may carry `expect` for the
unknown-tolerance cases. `manifest_from` names the fixture whose `hello.ack` manifest the case runs against. Audio payloads are
synthetic bytes (not real Opus or PCM): fixtures prove framing, not codecs.
