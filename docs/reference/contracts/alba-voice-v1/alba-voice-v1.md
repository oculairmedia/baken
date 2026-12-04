# Alba voice v1: hands-free sidecar and full-duplex call

Status: **frozen as observed**; this documents what the voice host serves today, so the client
can be built against it. It is a consumer-side contract: Baken does not own the server. Where the
server is expected to change, the section says so under **Open items**.

Fixtures: one JSON file per endpoint or frame, `android-compose/sharedLogic/src/commonTest/resources/contracts/alba-voice-v1/<name>.json`.
Every fixture names its `source` (the server file and function it was read from) and carries
named `cases`. Client wire types and codecs:
`android-compose/sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/voice/alba/`.
Contract test: `AlbaVoiceContractTest` (commonTest) decodes and re-encodes every case through the
client types.

Server code read for this contract (repository `oculairmedia/personaplex`, voice host working
copy, branch `alba-int` at `c8f40ea`):

| What | Where |
| --- | --- |
| Sidecar routes, lease, triage, jobs, speech streams, relay | `handsfree/sidecar.py` |
| Duplex server frames, seed, playback events | `moshi/moshi/server.py` |
| Helper events (`helper`, `flush`), segment summary | `moshi/moshi/helper.py`, `moshi/moshi/playback.py` |
| Web client (state machine, defaults, chunked WAV) | `client/handsfree/engine.ts`, `stream.ts`, `client/src/protocol/encoder.ts` |
| Client delegation (`delegate=client`), **not merged** | branch `alba-mobile-delegate`, commit `c756643` |
| Real event shapes (no user words) | `wt-handsfree/handsfree/sidecar.log` |

## Decision this implements

Alba is an opt-in alternative to the cascade voice mode. A wake word on the device starts a
capture; the sidecar triages the utterance (`ignore`, `direct`, `escalate`); a direct route is a
spoken lookup, an escalation is a live full-duplex call. Exactly one device per group is active
at a time (the lease). On any sidecar failure the client falls back to the cascade (see Fallback).

## Transport, versioning, errors

- Two origins' worth of paths on one host: the sidecar (`/hf/*`, and `/api/chat` as a relay to
  the duplex server) and the duplex server behind it. A Baken client talks only to the sidecar
  origin. Plain HTTP(S) plus one WebSocket; JSON in snake_case, readers ignore unknown fields,
  writers omit nothing the server reads.
- There is **no authentication** on either service (tailnet only). The device id is a client-chosen
  string matching `^[A-Za-z0-9_-]{6,64}$`; anything else counts as the one device `anon`. It is
  not an identity.
- **Versioning.** The server does not advertise a version. v1 is "the shapes in the fixtures".
  Additive changes (new optional fields, new `helper.what` values, new event `type`s, new frame
  kinds) stay v1: a client must ignore what it does not know. A breaking change ships under new
  paths (`/hf/v2/...`) or a new WebSocket sub-protocol; a client that cannot reach v1 falls back
  to the cascade.
- **Errors.** Failures are HTTP status codes with a small JSON body (`{"error": "lease"}`) or a
  plain-text body; the table lists every code the server uses. Clients map by status first, body
  second, and never show a body to the user.

| Status | Meaning |
| --- | --- |
| 200 | success (also a denied lease turn and a `busy` or `ignore` triage: the decision is in the body) |
| 400 | `/hf/tts` with empty text |
| 404 | unknown job (`{"status":"unknown"}`) |
| 409 | the lease is not held by this `(device, epoch)`: `/hf/partial`, `/hf/live_turn`, `/hf/tts` in a turn, `/hf/job/<id>/speech`, `/hf/lease` renew (`{"error":"lease"}`; renew returns the lease state with `ok:false`) |
| 502 | upstream failure: triage (`{"route":"error","error":"..."}`), live_turn (`{"error":"<ExceptionType>"}`), TTS (plain text) |
| 504 | the worker produced no first sentence within 60 s on a job speech stream (`{"status":"<job status>"}`) |

## Endpoints

### Device lease: `POST /hf/lease`

Request (JSON): `{"op": "select"|"turn"|"renew"|"release"|"state", "device": "<id>", "epoch": <int>?}`.
An unknown `op` is answered as `state`. Response bodies are listed per op. `ttl_s` is the server
TTL (20 s, `HF_LEASE_TTL_S`), `expires_in` the seconds left, `active` is `"you"`, `"other"` or
`null`, and `epoch` is the caller's epoch only while the caller holds the lease (else `null`).

| Op | When | Response |
| --- | --- | --- |
| `select` | an explicit user act on this device: hands-free turned on, "Tap to ask", "Talk live" | `{"granted":true,"epoch":N,"ttl_s","changed":bool, ...state}`. A new owner bumps the epoch by one and **fences** the previous owner |
| `turn` | a wake or follow-up on this device; never changes the owner | granted: `{"granted":true,"epoch":N,"ttl_s", ...state}`; denied (HTTP 200): `{"granted":false,"reason":"standby"|"no_active_device", ...state}`. An `epoch` that is not the current one is denied as `standby` |
| `renew` | heartbeat | 200 `{ok:true, ...state}`; **409** `{ok:false, ...state}` when stale (taken over, expired or never held) |
| `release` | hands-free turned off on the active device | always 200 `{"ok":bool,"stale":bool}`; a stale release is a no-op |
| `state` | a standby device polling | the state: `{"ok","epoch","active","ttl_s","expires_in"}` |

**Lease semantics.**
1. One owner per group, set only by `select` (or `takeover=1` on triage), never by hearing a wake word.
2. The epoch is a fencing token. A job, a speech stream and a duplex relay are bound to the
   `(device, epoch)` that created them. When the owner changes (select by another device, expiry
   after 20 s without a heartbeat, release) the server cancels the old owner's jobs and closes its
   relays with WebSocket code **4409**; every later request with the old epoch gets 409.
3. Renew every 1 s while a turn or call is in progress and every 5 s while only armed. The server
   renews on its own while a call's socket is open.
4. If the owner goes silent for the TTL nobody is active until a user picks a device again.
5. A client that sees 409 on renew, or 4409 on a socket, must stop its audio at once, drop its
   epoch and return to armed (or standby).

### Speculative capture: `POST /hf/partial?rid&device&epoch[&pause=1][&spec=0|1][&tf][&wk]`

Body: raw 24 kHz mono int16 little-endian, the next piece of the capture (not a WAV). Sent about
every 0.5 s while capturing, and at once, with `pause=1`, after a 300 ms pause. 200 `{"ok":true,"spec":bool}`
(`spec:false` when speculation is off for this request); 409 `{"error":"lease"}` without the lease or
without `rid`. The server keeps at most 15 s of a capture and purges partials after 60 s. Speculation
applies to plain lookups only.

### Triage: `POST /hf/triage?rid&device&epoch&takeover=0|1`

Multipart: `audio` (WAV; **24 kHz mono 16-bit** is required for seeding), optional `context` (the
previous exchange, on follow-ups only; the server keeps the first 1200 characters). `takeover=1` selects
this device first. Response (200):

| Field | Type | Notes |
| --- | --- | --- |
| `route` | `ignore`\|`direct`\|`escalate`\|`busy`\|`error` | closed by the server today; unknown values are treated as a failed triage |
| `why` | string | `no_request_words`, `not_addressed`, `quick_action`, `timer_status`, `lookup`, `self_contained_question`, `needs_dialogue`, `small_talk`, `standby`, `no_active_device`, `lost_lease` (open set) |
| `transcript` | string | the user's words: **never log it** |
| `probs` | object | `addressed`, `needs_dialogue`, `needs_lookup`, `needs_agent`, `explanation_needed` (0..1), `action` (`none`\|`alarm`\|`timer`\|`reminder`\|`cancel`) |
| `timing` | object | `stt_s`, `jev_s`, `total_s` (seconds; keys may be missing) |
| `lease` | object | `{"epoch","ttl_s"}`, present on non-busy decisions |
| `job` | string | direct lookups only; the id for `/hf/job/<id>` |
| `ack` | string | the short line to speak first: `Let me check.`, `One sec.`, `Looking that up.`, or the action's confirmation; **empty** for `timer_status` and named cancels |
| `mode` | string | `caller`\|`toolfirst`\|`normal`, direct lookups only |
| `speculative` | bool | the answer began before the utterance ended |
| `action` | object | quick actions and timer status, see below |
| `seed` | `prefill`\|`replay` | escalations only: `prefill` means `/api/chat?hf_turn=<rid>` seeds the call; `replay` means the device must replay its own audio |
| `replayed` | bool | the response is the stored first decision of a retried `rid` |
| `error` | string | only with `route:"error"` (HTTP 502) |

`action` is `actions.to_event`: for `timer`, `alarm`, `reminder` it carries `type:"action.set"`, `kind`, `label`,
`fire_at` (epoch seconds), `seconds`, `recurs` (`"weekdays"` or null), `say`, and may carry `label` as
`"<name> timer"`; for a cancel `type:"action.cancel"`, `cancel_kind`, and `cancel_label` for a named timer;
for timer status `{"type":"action.status","kind":"alarm"|"timer"|"reminder"|"all"}` and nothing else. Unknown keys are ignored.

**Idempotency.** Triage is idempotent per `(device, rid)` for 300 s. A retry with the same `rid` gets the
first stored decision back with `replayed:true` and never dispatches a second job (and an in-flight retry waits
for the first). A 502 is not stored, so retrying after one runs the triage again. The lease is checked before
speech-to-text and again before dispatch; a turn fenced meanwhile answers `busy`/`lost_lease`.

### Job: `GET /hf/job/{id}?wait=25`

Long-poll (wait is capped at 30 s). 200 with the job record: `id`, `status` (`queued`|`working`|`done`), `answer`, `parts`,
`refused` (reason string), `error`, `mode`, `worker_s`, `speculative`, and diagnostic fields (`searches`,
`first_part_s`, `first_token_s`, `stop_reason`, ...) the client ignores. Poll until `status` is `done`; 404 `{"status":"unknown"}`
means the job is lost (the client speaks the text it has or fails the turn). Idempotent: retry up to 6 times with growing delay.

### Job speech: `GET /hf/job/{id}/speech?device&epoch`

The answer as streamed speech. `Content-Type: audio/wav`, chunked, `X-Text-Chars` (length of the text, for estimating the
clip), 16-bit mono PCM at 24 kHz. The RIFF and `data` sizes are the placeholder `0xFFFFFFFF`; samples run to the end of the
stream. Sentences follow one another with the later WAV headers already stripped. Open it right after triage returns a job,
before the answer exists: synthesis starts the moment the first sentence passes grounding. **Closing the connection is the
cancel**: the server abandons the job and aborts the Letta run. 409 when the lease is lost (before or during the stream),
404 unknown job, 504 if no first sentence arrived within 60 s. A cached pre-rendered line comes back as one whole WAV with
real sizes and `X-TTS-Cache: hit`.

### Speak a line: `POST /hf/tts`

JSON `{"text":"...", "device"?, "epoch"?}`; text is trimmed and cut to 400 characters. With `epoch` the request is
lease-guarded (409 on a stale lease; an in-flight stream is cut if the lease moves); without it (a device's own reminders)
it is not. 200 is the same chunked WAV as job speech; 400 empty text; 502 `TTS HTTP <n>` as plain text. Idempotent: retry.

### Auto-end classifier: `POST /hf/live_turn?device&epoch`

Multipart `audio` (24 kHz mono WAV, one finished user utterance) and `assistant_last` (the tail of Alba's last words, up to
600 characters). 200 `{"ending":0..1,"words":n,"question":bool,"stt_ms":n,"jev_ms":n}` (`jev_ms` absent when no words); the
words themselves are never returned. 409 stale lease, 502 `{"error":"<Type>"}`.

### Auto-end counters: `POST /hf/auto_end`

JSON `{"what":"ended"|"cancelled","reason":"<=40 chars","ms":n}` → 200 `{"ok":true}`. Counters only; not lease-guarded.

### Not part of the client contract

`/hf/metrics` (open counters), `/hf/caller/lookup` and `/hf/caller/tool` (server-internal, token-protected), `/api/tune`,
`/api/trace` and `/api/playback` (debug), `/api/inject` (409 without a call), `/build-info.json`, `/api/features`.

## The call: `GET /api/chat` (WebSocket)

Query: the model knobs the web client sends (`text_temperature=0.7`, `text_topk=25`, `audio_temperature=0.8`, `audio_topk=250`,
`pad_mult=0`, `text_seed`, `audio_seed`, `repetition_penalty_context=64`, `repetition_penalty=1.0`), **`text_prompt`** (must be
present; empty means no persona; keep it under about 1,600 characters or the server cannot pin the system prompt and sends a
`0x05` error), `voice_prompt=alba.wav`, and the sidecar's own `hf_device`, `hf_epoch`, and for a seeded call `hf_turn=<triage rid>`.
The sidecar strips `hf_*` before forwarding and refuses `seed_prefill`. With the lease invalid at connect time it closes the
socket at once with **4409** `another device owns the conversation`, before touching the duplex server. While open it renews the
lease; when the lease moves it closes with 4409 `another device is active`. A seeded call carries the triage's audio, transcript and
decision upstream; the device must not replay the utterance.

### Frames

Every message is binary; the first byte is the kind. Unknown kinds must be ignored, never fatal.

| Kind | Direction | Payload | Fixture |
| --- | --- | --- | --- |
| `0x00` | S→C | handshake, no payload. Send no audio before it | `frame.handshake` |
| `0x01` | both | Ogg/Opus bytes, 24 kHz mono, 80 ms frames. C→S begins with the encoder's header pages | `frame.audio` |
| `0x02` | S→C | UTF-8 text piece, display only | `frame.text` |
| `0x03` | C→S | reserved control byte; the server ignores it. Clients must not send it | `frame.control` |
| `0x04` | S→C | JSON metadata (known to the web decoder; not sent by `alba-int`) | `frame.metadata` |
| `0x05` | S→C | UTF-8 error. The exact text `busy` (delegate branch only) means another call is active | `frame.error` |
| `0x06` | S→C | ping | `frame.ping` |
| `0x07` | S→C | JSON event, `type` is `playback`, `flush`, `helper`, `seed`, `segment`, or (delegate branch) `delegate` | `frame.event.*` |
| `0x08` | C→S | JSON playback ack | `frame.ack` |
| `0x09` | **collision** | on `alba-int`: sidecar→server seed. On `alba-mobile-delegate`: C→S delegate answer | `frame.seed`, `frame.delegate-answer` |

**Handshake.** The server sends `0x00` once the voice and persona prompts are loaded (a few seconds; 0.7-1.5 s for seeded
calls in the host's log). Then `0x07 playback` follows, and for seeded calls `0x07 seed`. A client that has not seen the
handshake sends no mic audio. A seeded call whose `seed` event has `ok:false` replays the utterance itself (real time) and
opens its mic gate only after the model has caught up; with `ok:true` the mic gate opens immediately and speech captured during
triage and setup (up to 12 s) is sent after the seed. A client uses a handshake timeout because, on `alba-int`, a second
concurrent call waits on a server lock instead of being refused.

**Playback epoch and ledger (`0x07 playback`, `0x08` ack).** `{"type":"playback","epoch":N,"frame_s":0.08}` comes once per call
after the handshake. Store `epoch`; every ack carries it; acks with another epoch are stale and ignored. Stream seconds count
decoded server audio from the start of the call (80 ms per frame), not wall clock. The ack is
`{"epoch","pos","played","drops":[[from,to],...],"buf"}`: `pos` stream seconds consumed (played + dropped + flushed), `played`
seconds actually played, `drops` ranges dropped (underrun, overflow) or flushed since the previous ack, `buf` seconds buffered. Send
one about every 100 ms of consumed audio and **immediately** on any drop or flush, and only after the playback event. The server
rejects an ack as `stale` (wrong epoch, or `pos` going backwards) or `invalid` (`pos` more than 1 s beyond what it sent, or
`played > pos`) without an error frame. A client that sends no acks still works; segments then stop at `sent`.

**Flush (`0x07 flush`).** `{"type":"flush","epoch":N,"turn":T,"from":s,"to":s}`: when `epoch` matches, discard buffered audio in the
stream-second range `[from, to)` at once and count it as dropped in the next ack. `turn:-1` is the server's guardrail correcting
itself. A range that has not arrived yet is applied when it does.

**Helper events (`0x07 helper`).** `{"type":"helper","id","what","kind":"lookup"|"action","turn","answer","detail"?}`. `what`
is an open set: `checking`, `ready`, `spoken`, `played`, `paused`, `resumed`, `interrupted`, `dropped`, `cancelled`, `failed`,
`refused`, `action`, `guard`. Only `played` means the user heard the answer. `turn` is the user's request text (at most 120 characters)
and `answer` is set only for `ready`, `spoken`, `action`: both are user content, never logged.

**Interruption.** All barge-in decisions are the server's: tentative pause (`paused`), resume on a backchannel (`resumed`), confirm
after 1.5 s of speech or a correction word (`interrupted` plus a `flush` for the unheard audio). The client keeps streaming the mic,
honours `flush` and keeps acking.

### Client delegation (`delegate=client`, branch `alba-mobile-delegate`, `c756643`)

Opt-in via the query parameter `delegate=client`. Instead of the server's voice worker, a turn that needs outside help is sent to
the client: `0x07 {"type":"delegate","id":N,"turn":"<request>","kind":"lookup"|"action","question":"<request>"}`. The client answers
with a JSON frame `{"id":N,"turn":"<exactly the turn string>","answer":"<text>"}` or `{"id":N,"turn":"...","error":"<reason>"}`.
An answer is delivered like a worker answer (normalised for speech, injected at a quiet moment, accounted by acks); if the turn was
superseded or interrupted meanwhile it is dropped, never spoken; an unknown `id`, a non-matching `turn`, or a frame with neither
`answer` nor `error` is ignored; no answer within 45 s is the failed path. The server does not check grounding in this mode: the
client's agent owns it. `0x05 busy` is sent to a second concurrent call, which is then closed.

## Fallback to the cascade (R2)

The client leaves Alba and returns to the cascade voice mode, with a short notice, when: the sidecar is unreachable (connection error or
timeout on lease, triage or the WebSocket); `/hf/triage` answers 502 / `route:"error"` after the retries; the WebSocket fails before the
handshake or the handshake times out; the call closes with **4409** and the lease cannot be re-selected; or a `0x05 busy` error arrives.
A 409 or `route:"busy"` during hands-free is **not** a fallback: it is a lease loss, handled silently (return to armed or standby).

## Client retry rules

- R21: `/hf/triage` retries (up to 3 attempts, growing delay) reuse the same `rid`; the server replays the first decision.
- R22: idempotent fetches (`/hf/tts`, `/hf/job/<id>`) retry up to 6 times with a growing delay; a 409 is never retried.
- A request cancelled by the user is not retried. Non-idempotent: `/hf/lease` select/release are safe to repeat but a failed
  `renew` is not retried within the same tick.

## Open items

1. **Kind byte `0x09` collision.** On `alba-int` the sidecar sends the seed to the duplex server as `0x09` (sidecar to server,
   before the handshake); the unmerged `alba-mobile-delegate` branch reuses `0x09` for the client's delegate answer (client to
   server, relayed by the sidecar). One byte, two meanings, told apart only by direction and timing. The client models the delegate
   answer as its own typed frame and takes its kind byte as a codec parameter (default `0x09`) until the server reconciles it.
   **Decision needed from the server owner** before the delegate branch merges: a fresh byte (suggested `0x0A`) for the delegate answer.
2. The `busy` rejection exists only on the unmerged delegate branch; until it lands the handshake timeout is the only signal.
3. The device id is a random client string, not a user identity, and the services have no authentication (tailnet only).
4. The `seed` query parameter is read incorrectly by `handle_chat` (known server bug, not client-visible).
5. `helper.what`, `triage.why` and event `type` are open sets; the client treats unknown values as inert.
