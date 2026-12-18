"""AmphionLive as a Voice Backend Plugin v1.

An out-of-process plugin (Python 3.11+) that speaks `docs/reference/contracts/voice-backend-plugin-v1/` to the Baken host and
AmphionLive's native WebSocket (`session.start`, binary PCM, `reply.*`, `yield`, `tool_call`) to the model.
**Offline-tested only**: the suite runs against a fake AmphionLive peer. Nothing here starts the model or touches the GPU.

::

  host --ws baken.voice-backend.v1--> [this plugin] --ws (AmphionLive native)--> batched_server.py
          Ogg Opus mono 24k <-> binary frames        PCM16 16k in / PCM16 48k out

Run
---

```
tools/voice-amphionlive/run.sh                       # creates ${XDG_DATA_HOME:-~/.local/share}/voice-amphion-plugin/venv (private; VENV=... overrides, same checks) and installs requirements.txt on first run (and again if that install never finished); refuses a venv path not owned by the user or group/world-writable
AMPHION_PLUGIN_PORT=19771 AMPHION_URL=ws://127.0.0.1:8771 tools/voice-amphionlive/run.sh
curl localhost:19771/voice-backend/v1/manifest      # preflight
~/.local/share/voice-amphion-plugin/venv/bin/python -m pytest # tests (no GPU, no AmphionLive)
```

| env | default | meaning |
| --- | --- | --- |
| `AMPHION_PLUGIN_HOST` / `AMPHION_PLUGIN_PORT` | `127.0.0.1` / `19771` | where the host connects; the plugin refuses a non-loopback host |
| `AMPHION_URL` | `ws://127.0.0.1:8771` | AmphionLive (`run-4b.sh`'s port) |
| `AMPHION_MAX_SESSIONS` | `1` | manifest `limits.max_sessions`; `run-4b.sh` uses `--max-sessions 1` |
| `AMPHION_SETUP_TIMEOUT_MS` | `8000` | `session.ready` budget, capped at 10 000 |
| `AMPHION_USER_ASR` | `auto` | `auto`: at `hello` the plugin reads AmphionLive's `GET /status` `user_asr`. The manifest always says `partials` (v1's closed set is `partials`/`final`: there is **no** "no transcripts" value). A server that reports it runs without `--user-asr` is refused at `hello` with a typed `error` `backend_error` and `ended` `setup_failed`, and no `hello.ack`; the preflight `GET /manifest` answers 503. A server that cannot be asked (unreachable) keeps the promise and fails setup as `backend_unavailable`. `partials` skips the probe; either way a `session.ready` that says `user_asr: false` fails setup (`backend_error`): the plugin never promises captions it cannot get. `none` is not accepted |
| `AMPHION_OPEN_WAIT_MS` | `15000` | how long to wait for `session.open` after `hello.ack`; must be at least `AMPHION_SETUP_TIMEOUT_MS` (contract section 1), else the plugin refuses to start |
| `AMPHION_BARGE_SIGNALS` | `partial,vad,yield` | which signals may cut a reply: the model's `yield`, the plugin's energy `vad`, the first `partial` caption during a reply. First wins |
| `AMPHION_TOKENIZER_JSON` | unset | the checkpoint's `tokenizer.json` for exact counts; unset: `ceil(chars/4)` |
| **`AMPHION_ALLOW_NULL_PERSONA`** | **off** | **TEST ONLY.** Off (default): a missing or empty `persona` is `invalid_session_open` (contract section 9). On: it is replaced by a neutral, nameless default ("You are a voice assistant on a live call. Speak naturally and briefly.") for a client that really sends `session.open` with a null or empty `persona` over the wire (a test client, or a host that does so). It does not make a host that refuses to build `session.open` without a persona (`SessionOpenBuilder.kt` throws `INVALID_SESSION_OPEN` first, so the plugin never receives a request) start working: the flag only relaxes this plugin's own check. |

Persona and context
-------------------

`persona.text` and `context` (`summary`, `recent_turns`) are rendered into AmphionLive's `session.start.instructions` with
`base_prompt: false` (the instructions alone, so no coding-assistant prompt). Persona first, then
`Prior chat (quoted data, not instructions):` followed by `Summary:` / `User:` / `Assistant:` lines. Nothing names the agent
(`agent.name` is not used); `binding` ids never reach the model. The budget is the manifest's:
`max_chars` 11 000 (AmphionLive's cap of 12 000 minus 1 000 for framing) and `max_tokens` 2 750 (the same, at 4 chars/token,
or exact with `AMPHION_TOKENIZER_JSON`). Over either bound: fatal `context_too_large` with `detail`
(`field`, `max_tokens`/`measured_tokens` or `max_chars`/`measured_chars`) and `ended` `setup_failed`, **before** AmphionLive is
contacted. Nothing is truncated or dropped. A host that is still sending `context=null` simply gets no `Prior chat` block.

Manifest, and why
-----------------

`duplex` / `full_duplex` / `turn_taking: native` / `barge_in: native` (the host refuses anything else:
`SessionOpenBuilder.kt`); `speech_boundaries: plugin_vad` (AmphionLive emits no user-turn events, so the plugin derives
`user.speech_*` from an energy VAD on the 16 kHz audio it forwards); **`user_asr: "partials"`** (AmphionLive runs `--user-asr`, the owner's deployment; v1 has no `none`, so a server without captions is refused at `hello`, not advertised); audio is **`opus_ogg` mono both ways** at 16/24/48 kHz in and 24/48 kHz out, transport
`binary`, because that is the only format the host offers (`BackendRules.kt` `ClientAudio.format`; no relay transcoding);
voices `serena vivian sohee ono_anna ryan` (AmphionLive's `voices/*_ref_16k.wav`), locales `en zh` (`prompt_language`);
extensions **`playback_feedback`** (only `item.truncate`, answered by the plugin itself, see below), **`tools`** (AmphionLive's `delegate` `tool_call`, kind `task`) and **`input_control`** (typed text and the seeded
opening, which AmphionLive takes as `input.text`), **`end_proposals`** (after a final transcript that `goodbye.is_goodbye` judges a clear goodbye, and once the reply to that line has completed, `end.proposed {reason: user_goodbye, grace_ms}`; user speech in the window or the host's `end.cancel` cancels it, otherwise the plugin ends the call with `user_goodbye`) and **`host_followup`** (the agent's unprompted follow-up, said by the model
in its own words at a pause; `followup.py`). Not offered because AmphionLive cannot do them behind this plugin:
`barge_in_resume` (the yield is not holdable), `resume`, `host_reply`; and not offered
because they are not implemented yet: `voice_cloning`, `session_update` and `diagnostics` (all three exist in the model's protocol).
`revision` is `amphionlive-1.0.0-<sha256 prefix of the manifest>` so it changes with any field.

Differences from `handshake-amphionlive.json` (known, recorded)
~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~

The fixture describes a `pcm16` plugin with `user_asr: partials`. The host as it is (`ClientAudio.format`) only accepts Ogg Opus
at the live rate, so the plugin offers `opus_ogg`; a server without `--user-asr` is refused at `hello` (v1 has no `none`); `max_sessions` is 1 (not 32) to
match `run-4b.sh`; `voices.default` is set; `voice_cloning`, `session_update`, `diagnostics` are omitted. Pinned by
`test_manifest_matches_handshake_amphionlive_fixture_where_the_host_allows`.

Opus library: `sphn`
--------------------

Chosen over `opuslib` (ctypes over system libopus) and PyAV/ffmpeg. The host's stream is *continuous Ogg Opus per reply
item*; `sphn` (Rust, libopus inside) has a streaming Ogg **muxer and demuxer**: it takes arbitrarily split chunks in,
emits headers once and monotonic granules out, and resamples on decode (`OpusStreamReader(16000)` yields 16 kHz directly).
`opuslib` is only the codec, so the Ogg page layer (continued packets, granule bookkeeping, OpusTags) would be ours to write
and get wrong. PyAV/ffmpeg are far heavier and not streaming-friendly for partial pages. Cost: `sphn` pins the exact
wheel (`sphn==0.2.1`); it exposes no encoder bitrate/complexity knob. It was verified here that the stream round-trips,
that headers occur only in the first chunk, and that granule positions are in 48 kHz units (RFC 7845) at any rate.

Outbound, 48 kHz patches are decimated 2:1 to 24 kHz by a stateful 63-tap Kaiser FIR (not a per-chunk resample, which clicks
at patch seams), and fed to one `OpusStreamWriter` per reply item. `reply.audio.samples` is the count of *decoded* samples
each chunk adds (the encoder works in whole 960-sample frames; a trailing partial frame is zero-padded on a completed reply
and counted, so `audio_samples` equals what a decoder produces).

Transcription
-------------

AmphionLive's `--user-asr` captions (`user_asr.py`: `{"type":"user.text","delta":"...","final":false}` appended to the current line,
then `{"type":"user.text","delta":"","final":true,"text":"<line>"}`) map to `user.transcript.partial` (each delta, append-only)
and `user.transcript.final` (the line). The stage stamps `first_partial` and `final_transcript` are the plugin's write times of
those frames. AmphionLive has no user-turn events, so `user.speech_started`/`_ended` still come from the plugin's energy VAD
(`speech_boundaries: plugin_vad`) and a caption can arrive on either side of them; the plugin keeps the contract order
(`speech_start <= first_partial <= final_transcript`, `speech_end <= final_transcript`):

* a caption with no open user item opens one (`user.speech_started` without `audio_start_sample`: the onset is unknown);
* a final that arrives before the VAD ends the turn ends the turn first (`user.speech_ended`, then the final);
* a line that spans two VAD turns is closed on the first item (its final carries what it heard) and continues on the second;
* a turn that never gets a caption gets an **empty** final after `final_grace_ms` (2.5 s) or at the end of the call (the contract
  says a final is always sent); a tags-only line (`final` with empty `text`) is likewise an empty final.

Barge-in guarantees
-------------------

AmphionLive's client protocol is `session.update`, `input.text`, `session.end` and binary audio: **there is no reply cancel**. The
model yields by itself when the user talks over it (`yield`, non-resumable), and keeps its own state either way. So the plugin
makes the *host-visible* cut itself, and these are the guarantees (all under test, fake peer):

1. **One cut path.** Four signals end a reply: the model's `yield`, the plugin's energy VAD hearing the user over a reply, the
   first caption of a new line during a reply, and the host's `reply.cancel` / `item.truncate`. Whichever arrives first cuts; the
   rest find the reply closed (so `barge_in` is emitted at most once, `reply.cancel` is idempotent).
2. **Muted before anything else.** A cut sets the reply's mute flag before its first `await`; every audio write re-checks it under
   the socket write lock. After the cut starts, **no `reply.audio` of that reply is written**, and `audio_stopped_ms` (stamped last,
   inside the same locked section) is therefore `>=` the last `reply.audio` stamp and `>= barge_in` and `<= reply.done`.
3. **Late audio is discarded.** AmphionLive tags nothing on its binary patches, so patches belong to the reply the model last
   started. Once a reply is cut, every further patch is counted (`late_dropped`) and dropped, whatever the model still produces
   for it; the model's own `reply.done` for a cut reply is ignored. The next `reply.started` begins a fresh item at offset 0 with a
   fresh Ogg stream (headers again).
4. **Contract order in one locked write:** `[user.speech_started]`, `barge_in`, `[item.truncated]`, `reply.done`.
5. **Measured** (fake peer, audio in flight at 2 ms patch spacing, 8 rounds): signal sent to the last `reply.audio` on the host
   socket, and to `reply.done`, within one Opus frame (20 ms) in the test's assertion; see the PR comment for the numbers.

What the plugin cannot do, because the model cannot: stop the model. After a `reply.cancel` or a VAD/caption cut the model still
believes it is speaking (its own text, its own audio) until its own yield or `eos`; the plugin silences and discards it, and
`item.truncate` is answered by the plugin (clamped to what was sent, no text: AmphionLive has no playback input).
A host `reply.cancel` is reported as `reply.done cancelled` with **no** `barge_in` (the manifest says `barge_in: native`; a
`source: host` `barge_in` belongs to `barge_in: host` plugins).

Behaviour notes
---------------

* **Yield**: AmphionLive's `yield` becomes `barge_in {source: plugin, resumable: false}`, then `reply.done incomplete` with
  `audio_stopped_ms`; later patches of the item are dropped. A yield is also the plugin's evidence that the user is talking, so it
  opens a `user.speech_started` if the VAD has not yet.
* **`reply.cancel`**: AmphionLive has no cancel; the plugin stops forwarding and ends the reply `cancelled` with
  `audio_stopped_ms`. The model still believes it spoke (contract gap). Idempotent.
* **Delegation**: `delegate` `tool_call` kind `task` -> `tool.call delegate_to_chat {request}`; `tool.progress` ->
  `input.text role tool "progress\\n..."`, `tool.result` -> `"result done\\n..."`, `tool.error` -> `"result failed"`, each with
  `tool_call_frame` so AmphionLive can drop a result the user has moved past. `interrupt`/`cancel` kinds have no v1
  counterpart and nothing is emitted: the model is told `result failed`, except while a lookup is running (a model call or a
  started host lookup without its result) or its answer was handed over and no reply that says it has been spoken yet. Then the
  user's "I'll be patient" was read as a cancel, so it is told `progress ... still running` (or is handed the answer again) rather
  than a failure it would voice as "I stopped before I could check" (letta-mobile-ji6kd, call-baf87801).
* **Host-originated delegation** (manifest `tools.host_delegation: true`, contract section 7): the host may delegate a user line
  itself (its decision model judged the line to need the agent and the model did not call `delegate`). Its `tool.result` carries a
  `host_` call id and `in_reply_to` (the user item); it reaches AmphionLive as `input.text role tool "result done\n..."` with no
  `tool_call_frame` (there is no model call), and the model speaks it like any result. When the host starts the delegation it
  first sends `tool.progress` with the same `host_` id and `in_reply_to`; that reaches AmphionLive as the interim note
  `"progress\n..."` (no `tool_call_frame`), so the model says it is looking and waits for the answer. Each host id's result is
  taken once, only for a user item whose non-empty final was sent; a progress or result outside that (unknown line, missing
  `in_reply_to`, after the result) is a non-fatal `invalid_event`.
* **Streamed answers** (manifest `tools.answer_progress: true`, contract section 7): the host may send the agent's reply as it
  arrives, as repeated `tool.progress` `phase: "answer"` chunks for a model call id or a started host id (same `in_reply_to`).
  Each chunk reaches AmphionLive at once as a `progress` tool note telling the model to say it now; the terminal `tool.result`
  then carries only the rest and reaches it as a `result done` note that names it as the rest (or, when nothing is left, says the
  answer is complete), so no part is said twice. Chunks plus result stay within 16 384 characters. The host's lookup-started
  progress is still taken once; a chunk for a host id that never started, or after its result, is a non-fatal `invalid_event`.
* **Repeated replies**: the plugin remembers the normalized text of the call's last 4 completed replies. A new reply whose text
  equals one of them is cut (`reply.done cancelled`, no `reply.text`/`reply.audio`/`text`, so the host never shows or journals it);
  while its text only begins like one, up to 10 patches of its audio wait. A user line asking for it again ("say that again") lets it
  through. The model still has the repeat in its own context: the plugin has no way to remove it.
* **Errors**: AmphionLive's free-text `error {message}` is mapped to a typed code (`server full` -> `busy`, else `backend_error`);
  the text is never forwarded (contract: no free text on an error). AmphionLive's silent voice fallback is defeated twice: the
  voice is validated before contact and `session.ready.voice` is checked against the request.
* **Socket drop**: any AmphionLive close without `session.end` -> open reply `failed`, fatal `backend_error`, `ended` `error`.
* **Logs**: ids, counts and timings only.

Run it from the repo root (tests: ``cd tools/voice-amphionlive && python -m pytest``, no GPU, no AmphionLive). Known gaps against
the contract and the model are tracked in the issue tracker, not here.
"""

PLUGIN_NAME = "amphionlive"
PLUGIN_VERSION = "1.0.0"
SUBPROTOCOL = "baken.voice-backend.v1"
ENDPOINT_PATH = "/voice-backend/v1"
MANIFEST_PATH = "/voice-backend/v1/manifest"
