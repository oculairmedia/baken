# Alba duplex voice v1: client contract

Status: **EXPERIMENTAL, opt-in.** Letta Mobile's Alba duplex voice mode, the server it talks to
(the PersonaPlex Alba server, `oculairmedia/personaplex`), and what this client guarantees.
Fixture: `android-compose/sharedLogic/src/commonTest/resources/contracts/alba-duplex/v1.json`, decoded by
`AlbaDuplexContractTest` in `:sharedLogic`.

Shared implementation searched: `android-compose/sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/voice/`.

## Where it lives

| Concern | Code |
| --- | --- |
| Frame codec, events, Ogg/Opus pages (with CRC), Opus TOC | `data/voice/duplex/wire` |
| Playback ledger and acknowledgments, flushes | `data/voice/duplex/PlaybackLedger.kt` |
| Delegation to the conversation's agent | `data/voice/duplex/DelegationBridge.kt` |
| Prompt (persona, agent line, conversation excerpt) | `data/voice/duplex/DuplexPrompt.kt` |
| One call's lifecycle (connect, handshake, fallback, isolation) | `data/voice/duplex/DuplexCall.kt` |
| Voice-mode wiring (Alba first, cascade fallback) | `data/voice/duplex/engine` |
| Platform port (Opus codec, speaker) | `DuplexAudioPort`; Android `AndroidDuplexAudio` (API 29+) |

The desktop and the web supply no port: the mode reports unavailable there and voice mode uses the cascade.

## Selection and fallback

The Voice settings offer a voice engine: **Cascade** (default) or **Alba duplex (experimental)**, and the
Alba server address (default `wss://privdockge.tail0a0e5.ts.net:8443/api/chat?voice_prompt=alba.wav`, tailnet
only, no app-level auth). The cascade engines are always built; Alba is tried first only when chosen,
the address is a valid `ws`/`wss` URL and the device has a port. The attempt ends, the person is told in
one line above the prompt, and the session goes on with the cascade exactly as without Alba, when:

- the server sends `0x05` `busy` (it serves one call at a time);
- the server sends any other `0x05` before the handshake (for example a prompt it cannot pin);
- the connection fails, or no `0x00` arrives within 15 s;
- the device cannot open the Opus codec or the speaker;
- later, when the server ends a live call.

## Call address

`<endpoint>&text_prompt=<prompt>&delegate=client`, with `voice_prompt=alba.wav` added unless the endpoint names
a voice. The prompt is the Alba persona, then "You are the voice of <agent>, continuing the chat below with
the same person.", then `Recent conversation:` and the newest user/assistant messages (no tool, reasoning or
error rows), newest last. **The whole prompt is capped at 1,600 characters**: the server pins persona, voice
and silence into a 512-frame budget (about 1,685 characters of text with `alba.wav`) and refuses larger
prompts. The excerpt is trimmed from the oldest end on a message boundary; a single newest message too long
for the room keeps its end.

## Frames

First byte is the kind; unknown kinds (including the reserved `0x03`) are ignored, never fatal.

| Kind | Dir | Payload |
| --- | --- | --- |
| `0x00` | S→C | handshake; no audio is sent before it |
| `0x01` | both | Ogg/Opus, 24 kHz mono. The client sends OpusHead/OpusTags pages first, then one page per 20 ms packet |
| `0x02` | S→C | text Alba is saying (display only) |
| `0x05` | S→C | error; `busy` = another call |
| `0x06` | S→C | keepalive |
| `0x07` | S→C | JSON event: `playback`, `flush`, `helper`, `delegate`; others ignored |
| `0x08` | C→S | playback acknowledgment |
| `0x09` | C→S | answer to a delegation: `{"id","turn","answer"}` or `{"id","turn","error"}` |

## Playback acknowledgments (the client's guarantee)

`{"epoch","pos","played","drops":[[from,to]...],"buf"}`, in stream seconds of decoded server audio from the
call's start.

- `played` is what the device's player reports it played (Android: `AudioTrack.getPlaybackHeadPosition`),
  never bytes written or received.
- `pos` = played + dropped + flushed; `buf` = unplayed audio still on the device and in the client buffer.
- `drops` lists, once, the ranges dropped on overflow or flushed since the previous ack.
- Acks go out every 100 ms of consumed audio and at once after a drop or a flush.
- No ack is sent before the call's `playback` event; every ack carries that epoch.
- `flush` `[from, to)` of the current epoch discards unplayed audio in the range at once: buffered in the
  client, already written to the device (the device is flushed), and still arriving. A flush of another
  epoch is ignored.

## Delegation

A `delegate` event (`kind` `lookup` or `action`) is sent as a message to the agent and conversation the voice
session was started from, through the same chat session cascade answers through; the run's assistant text
(markdown stripped) is the `answer`. A failed or empty run is an `error` with a short code. A delegation is
cancelled and never answered once its turn is superseded (a `flush` naming the turn, or a `helper` event with
`interrupted`, `dropped` or `cancelled`) or the call ends; the check is made when sending, so a reply that
arrives late is dropped.

## Call isolation

Each call has its own socket, ledger (and epoch), codec, speaker and delegation bridge, created on connect and
released on end. Nothing of an ended call (audio, acks, delegation answers) is sent on a later one.

## Known gaps

- Echo: the mic uses `VOICE_COMMUNICATION` with the platform echo canceller and the speaker uses
  voice-communication usage; a device whose canceller leaks Alba's voice can make her pause herself. Needs
  real-phone testing on speakerphone.
- The decoder is assumed to add no offset; the server's word offsets are approximate.
- No reconnect: a call that ends hands the session to the cascade until voice mode is restarted.
