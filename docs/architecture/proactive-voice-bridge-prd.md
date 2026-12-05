# Proactive voice bridge: PRD and implementation contract

**Status:** Proposed (not implemented). Written 2026-12-04 against `origin/main`
`56aba9a3b5da7ff5e05bc67018109b84891e43aa`; revised the same day for a single complete Android
release. Section 2 describes code at that commit; every other section is a proposal. No measurement
in this document comes from a device: there are none yet.

<!-- live-path: android-compose/sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/notify/AttentionEvents.kt -->
<!-- live-path: android-compose/sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/notify/AttentionGate.kt -->
<!-- live-path: android-compose/app/src/main/java/com/letta/mobile/channel/NotificationDeliveryCoordinator.kt -->
<!-- live-path: android-compose/app/src/main/java/com/letta/mobile/channel/ChannelNotificationPublisher.kt -->
<!-- live-path: android-compose/sharedLogic/src/androidMain/kotlin/com/letta/mobile/data/voice/audio/android/AndroidAudio.kt -->
<!-- live-path: android-compose/sharedLogic/src/commonMain/kotlin/com/letta/mobile/data/voice/endpoint/EndpointVoiceMouth.kt -->

## 0. Summary for the PM

An agent working in the background sometimes finishes something the person wants to know about.
This feature lets the agent **ask for attention**. **The client** decides whether that makes a
sound.

| Mode | Default | What happens | Ends when |
|---|---|---|---|
| **Notify** | On | A generic notification ("Lester has an update") with **Read** and **Listen** actions. The message text is never in the notification. | The person taps or dismisses it |
| **Chime** | Off (opt-in) | Notify plus one short sound. Several updates arriving close together produce one sound, not one each. | Per notification |
| **Spoken auto-reply** (auto-speak) | Off, per task | "Read me the result of this task on my headphones." The next result of **that one task** plays on **this device**, on **the headset that was connected when the person asked**. | After one result, headset disconnect, call/voice session end, timeout, or app restart, whichever comes first |

Rules that hold in every mode. Each is written as a testable invariant in section 6.

1. **The notification and playback path has no microphone capability.** Notify, Chime, Listen and spoken auto-reply can't open the microphone. The only way to answer by voice is a separate **voice reply session** (3.5). The person starts it with a tap, it shows that it's listening, and it closes itself. A notification arriving never starts it.
2. **No speaker fallback.** If the authorized headset goes away, before or during playback, audio stops and the update becomes a notification.
3. **No backlog narration.** Updates that arrive while offline, or that queued up, are never auto-spoken. They become one summary notification.
4. **Do Not Disturb and the lock screen are respected.** Content stays off the lock screen. Auto-speak doesn't run during DND unless the PM decides otherwise (decision D3).
5. **One device.** Only the device that holds the grant speaks.
6. **Voice match isn't authentication.** On-device speaker verification only filters out other voices. Consequential actions always need the device's own unlock (fingerprint, face or PIN). When the check is uncertain, the reply isn't sent (4.8).

**One release, the whole experience (owner decision 2026-12-04).** The first Android release ships
Notify, Read/Listen, the optional chime **and** the explicitly authorized one-shot spoken auto-reply
together. Notify is the **default behaviour** (what happens with no opt-in), not an earlier phase.
The safety and verifiability gates in sections 6 and 7 are the release's **definition of done**: the
release doesn't ship until every one passes on the release build. "Spoken auto-reply" means the
result is **spoken**; that path never opens the microphone or listens for a reply.

**Same release, opt-in voice reply (research added 2026-12-04, proposal).** The release also
includes an off-by-default **voice reply session**: tap Reply, speak once, and the app checks
on-device that the voice matches the enrolled person before sending the words to the agent
(3.5, 4.8). Every threshold for it in this document is **proposed, not measured**.

## 1. Problem, goals, non-goals

**Problem.** The person delegates a task, then walks away. Today Android learns that a background
conversation produced something only from a 15-minute WorkManager heartbeat (section 2.2). That
notification also puts the reply text in the shade. No path exists that safely speaks a result. The
assistant's spoken channel used during development is an external bridge that isn't in this
repository (`grep` for its port and `/speak` at the pinned commit finds nothing). It also played
audio unannounced or failed silently.

**Goals**
- G1. Within a bounded time, the person knows that a delegated result is ready. They don't have to keep the app open.
- G2. Hearing it is always the person's choice, made either per update (Listen) or ahead of time per task (spoken auto-reply).
- G4. The first Android release delivers all four behaviours (Notify, Read/Listen, chime, spoken auto-reply) together, with no feature deferred to a later phase.
- G5. The person can answer a result by voice without typing. They opt in, enroll their voice on the device, and start each reply themselves; the app fails closed whenever it can't tell who spoke.
- G3. Every claim the product makes about delivery and playback has a defined observable, a test and a release gate. Claims are worded to match what the app can actually observe (section 5.3).

**Non-goals (v1)**
- Opening the microphone because an update arrived, a result finished playing or an agent asked. Only a person's tap in a visible voice reply session (3.5) opens it. "Spoken auto-reply" is output only.
- Voice as authentication. Speaker verification never authorizes a consequential action (4.8).
- A hands-free conversation after an update. One reply per session; ongoing listening is voice mode's job (epic `letta-mobile-jmi80`).
- Spoken auto-reply on desktop, web or iOS in this release (section 4.7). Desktop still gets Notify and Listen.
- iOS. There is no iOS target: `sharedLogic/src` has `androidMain`, `jvmMain`, `wasmJsMain` and `hostNativeMain`, but no `iosMain`.
- A remote push service (FCM/APNs). None exists today; `grep -i firebase|UnifiedPush|apns` finds nothing.
- Web voice. Web voice mode is off (`voiceModeSupported = false`, `VoicePlatform.wasmJs.kt:9`).

## 2. What exists today (verified at `56aba9a3b5`)

All paths are relative to `android-compose/`. "Not found" means a repository-wide `grep` at the pinned
commit returned no production hits.

### 2.1 Shared attention model (`sharedLogic/.../data/notify/`)

| Fact | Source |
|---|---|
| `sealed interface AttentionEvent` has exactly two kinds: `ApprovalNeeded` (dedup `approval:$requestId`) and `TurnDone` (dedup `done:$conversationId:$turnKey`). | `AttentionEvents.kt:9`, `:32` |
| `AttentionGate.decide()` decides each `dedupKey` **once per process**, whatever the outcome. It suppresses as `Duplicate`, `ApprovalsDisabled`, `Muted` or `Attended`. Its memory is an in-memory `LinkedHashSet` capped at `DEFAULT_CAPACITY = 512`, oldest evicted first. Nothing persists, so a restart forgets it. | `AttentionGate.kt:56`, `:76` |
| `AttentionFocus` is a per-platform `fun interface`. Android: app at least `STARTED` **and** `CurrentConversationTracker.current == conversationId`. Desktop: `window.isFocused`. | `AttentionGate.kt:13`; `app/.../channel/AndroidApprovalAttention.kt:47`; `desktop/.../DesktopAttentionEffects.kt:45` |
| `AttentionPrefs` holds muted agent ids and an approvals on/off switch, persisted through `SecureSettingsStore` under `notifications.attention.*`. | `AttentionPrefs.kt` |
| `ApprovalAttentionMonitor` watches `ConversationRunRegistry.runs` and raises approvals. A run's `DONE` comes from `RuntimeRunStatus.Completed` in the single `RunPhaseReducer`. | `AttentionGate.kt:84`; `presence/RunPhaseReducer.kt:159` |

### 2.2 Android notification delivery (`app/src/main/java/com/letta/mobile/channel/`)

| Fact | Source |
|---|---|
| `NotificationDeliveryCoordinator.submit()` checks, in order: missing identity → preview not final (deferred) → muted agent → foreground conversation → duplicate (last notified message id) → publish. | `NotificationDeliveryCoordinator.kt:43` |
| The duplicate state is **persisted** but holds one value per conversation: `channel_sync_state` SharedPreferences, key `notified::<conversationId>`. | `ChannelSyncStateStore.kt:36`; `NotificationDeliveryCoordinator.kt:66` |
| **Only one production producer exists: the heartbeat.** `NotificationCandidateSource.TimelineIngestion` and `NotificationReplyStream` are declared but nothing submits them outside tests. | `ChannelHeartbeatSync.kt:104`; `data/channel/NotificationDelivery.kt` |
| The heartbeat is periodic WorkManager at **15 minutes**, requires network and battery-not-low, and adds one immediate run at schedule time. | `ChannelHeartbeatScheduler.kt:31` |
| Reply notifications use channel `letta-agent-updates` at `IMPORTANCE_DEFAULT` and put the **reply preview in the body** (`setContentText(content.messageText)`). One notification per conversation (id = `conversationId.hashCode()`, tag `conversation:<id>`). | `ChannelNotificationPublisher.kt:47`, `:99`, `:159` |
| Approvals use channel `letta-approvals` at `IMPORTANCE_HIGH`, with generic copy from `AttentionCopy` and an **Open** action. | `ApprovalNotificationPublisher.kt:37` |
| No notification sets `setVisibility`, `setPublicVersion`, `setOnlyAlertOnce` or a group. Lock-screen content therefore follows the system's per-user setting. | not found |
| `ChatPushService` is a `LifecycleService` started `START_STICKY`, using foreground type `REMOTE_MESSAGING` on Android 14+. It keeps the process alive and runs `approvalAttention.watch()`. | `ChatPushService.kt:69`, `:88` |
| The manifest declares `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_REMOTE_MESSAGING` and `RECORD_AUDIO`. It declares no `BLUETOOTH_CONNECT` and no `ACCESS_NOTIFICATION_POLICY`. | `app/src/main/AndroidManifest.xml:7`, `:21`, `:29` |
| No code reads Do Not Disturb (`getCurrentInterruptionFilter`) or keyguard state. | not found |

### 2.3 Desktop and web

| Fact | Source |
|---|---|
| The desktop's finished-reply toast fires when work stops and the window isn't focused, gated by `AttentionGate` (`TurnDone`, with a per-window counter as `turnKey`). Its body is the last assistant reply, truncated to 180 characters. It supports an inline reply. | `desktop/.../DesktopNucleusEffects.kt:358`, `:356`; `DesktopAttentionEffects.kt:49` |
| Desktop voice audio is the default Java Sound microphone and speaker. There is no per-device output selection in voice mode. | `sharedLogic/src/jvmMain/.../DesktopVoiceAudio.kt` |
| Web has no voice mode and no OS notifications (no `Notification` use in `web/src/wasmJsMain`). | `VoicePlatform.wasmJs.kt:9` |

### 2.4 Real-time result signal over Iroh

| Fact | Source |
|---|---|
| `ServerFrame.ConversationActivity` (`type: conversation_activity`, capability `conversation_activity_v1`) carries `agent_id`, `conversation_id`, `milestone`, `source_message_id` and `client_message_id` for a committed inbox message, **independent of the conversation on screen**. | `data/transport/MobileWsServerFrames.kt:476` |
| Today its only consumer is the lane projection. It forwards only `milestone == "persisted"`, and only while the host advertises the capability. | `data/transport/api/ChannelLaneActivitySource.kt:17` |
| `RunActivity` frames are in-process only ("Never on the wire"). | `MobileWsServerFrames.kt` (RunActivity KDoc) |
| A paired host is identified by `PairedHost(nodeId, dialAddress)`. The invite request carries a `peerName`. | `data/pairing/PairingFlow.kt:33`; `transport/iroh/InviteAuthenticator.kt` |

**Unverified.** The fields of `conversation_activity` don't say whether the source message is an
*assistant result* or a *user/system* message. No `kind` or role field exists. Whether the host
emits it for agent-initiated background turns wasn't checked in the host code. This is gap **K1**.

### 2.5 Speech output, audio routing, microphone

| Fact | Source |
|---|---|
| `VoiceMouth` speaks segments. `EndpointVoiceMouth` emits `Started` **when a segment's first synthesized chunk is ready, before `player.play()`**, and `Finished` only after the player returns (contract: "played out"). `Started` therefore means "queued with audio", not "audible". | `voice/endpoint/EndpointVoiceMouth.kt:186`, `:68`; `voice/engine/VoiceMouth.kt:34` |
| `AudioPlayer.play()` returns only once everything collected has played out. Cancelling stops playback and returns after the output is released. | `voice/audio/AudioPorts.kt:85` |
| Android output is `AudioTrack` with `USAGE_ASSISTANT` / `CONTENT_TYPE_SPEECH`. `PcmOutputLine.playedFrames()` reads `playbackHeadPosition`. | `androidMain/.../AndroidAudioLines.kt:30`, `:190` |
| `FocusedPlayer` holds `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` per stream. `AUDIOFOCUS_LOSS` or `LOSS_TRANSIENT` cancels playback with `PLAYBACK_FAILED`, and an ungranted request throws. | `androidMain/.../AndroidAudio.kt:144`, `:148`, `:172` |
| `Context.route()` **fails closed at open**. An explicitly selected device that is gone or refused is never swapped for the default route: the line is released and the open throws `UNAVAILABLE`. | `AndroidAudioLines.kt:61` |
| **Nothing guards the route mid-stream.** No `addOnRoutingChangedListener`, `getRoutedDevice` or `ACTION_AUDIO_BECOMING_NOISY` exists. `deviceChanges()` emits on add/remove and is used to reopen a lost **microphone**. `setPreferredDevice` is a preference, so after the device disappears the platform may route to the speaker. | not found; `AndroidAudio.kt:125`; `VoicePorts.kt:15` |
| Voice mode belongs to a chat page and stops when the page owner stops (Android: app to background). It opens the microphone (`VOICE_COMMUNICATION`). | `sharedUI/.../ChatSurfaceVoiceMode.kt:37`; `AndroidVoiceAudio.kt:25` |
| Speech goes through the host. `HostVoiceEndpoint.synthesize` has the endpoint synthesizer's stream shape, and the API key stays on the host. | `voice/host/HostVoiceEndpoint.kt:36` |
| The wake word is off by default. The listener suppresses hits while the app speaks and for a tail after. | `voice/VoiceSettings.kt:98`; `voice/wake/WakeWordListener.kt:70` |

### 2.6 What this means

- A speech-only output path is possible without the voice loop: `HostVoiceEndpoint` → `EndpointVoiceMouth` → `AudioPlayer`. None of these needs `VoiceAudio.microphone()`.
- The two hard guarantees need new code: (a) aborting on route loss mid-play, and (b) DND/lock awareness.
- Dedup today is either process-only (`AttentionGate`) or last-id-per-conversation (`ChannelSyncStateStore`). Neither is enough for "never post or speak the same update twice across restarts" (section 4.4).

## 3. Product behaviour (proposed)

### 3.1 Notify (default)
- Title: `"<Agent> has an update"` (fallback `"Your agent has an update"`). Body: none, or a fixed line ("Tap to read or listen"). **Never** result text.
- Actions: **Read** (deep link to the conversation at the source message) and **Listen** (play now on the current route, section 3.3).
- Lock screen: `VISIBILITY_PRIVATE`, with a `setPublicVersion` that shows only "Baken: new update", whatever the system setting.
- Coalescing: one active proactive notification per agent, tag `proactive:<agentId>`. Later updates replace it ("Lester has 3 updates"). `setOnlyAlertOnce(true)` on updates.
- Suppression: the same as existing attention. Muted agent → nothing. The person viewing that conversation → nothing (the timeline shows it).

### 3.2 Chime (opt-in)
- A separate channel `letta-proactive-chime`. Android channel sound is per channel and the person can change it, so the chime isn't a per-notification flag.
- **Coalescing rule:** at most one audible alert per `chimeWindow` (default 120 s, decision D2) across all agents. An update inside the window posts silently into the existing notification.
- DND: no code override. The app doesn't request DND access, so the system's DND rules apply to the channel.

### 3.3 Listen (per update, user-initiated)
- It plays on the **current** output route, including the phone speaker. The person pressed the button, so this is expected sound.
- It fetches the result text only after the tap (privacy, section 4.6). It speaks only the source message named in the notification, never a backlog.
- Cancelling the notification, pressing Stop, or a phone call (`AUDIOFOCUS_LOSS*`, already handled by `FocusedPlayer`) stops playback.

### 3.4 Spoken auto-reply (explicit, one-shot, scoped lease)

The grant is a **SpeakLease**, held in memory only:

| Field | Meaning |
|---|---|
| `leaseId` | random, per grant |
| `conversationId` + `afterMessageId` | **one task**: the first qualifying result in this conversation after the grant |
| `installId` | **this device** (this install). Other devices see Notify. |
| `routeDeviceId`, `routeType` | the `AudioDeviceInfo` id and type when granted. Must be a headset type: `TYPE_WIRED_HEADSET`, `TYPE_WIRED_HEADPHONES`, `TYPE_USB_HEADSET`, `TYPE_BLUETOOTH_A2DP` or `TYPE_BLE_HEADSET`. With no headset present, the grant UI is disabled. |
| `expiresAt` | grant time + TTL (default 30 min, decision D1) |

The lease is **consumed** when one result starts playing. It is **revoked** by any of: route device
removed, voice/call session end (the active voice mode stops, or the audio mode becomes
`MODE_IN_CALL`/`MODE_IN_COMMUNICATION`), TTL, the person pressing Cancel, process death (not
persisted, by design), or sign-out or host unpair.

At play time **every** check must pass: lease valid and unconsumed; the update matches
`conversationId` and is newer than `afterMessageId`; the update is **fresh** (`now - createdAt ≤
freshness`, default 60 s); the route device is present **and** `AudioTrack.getRoutedDevice().id ==
routeDeviceId` once the track starts; not in a call; the DND filter is `INTERRUPTION_FILTER_ALL`
(decision D3). If any check fails, the update falls back to Notify and the lease isn't consumed.
The exception is route loss, which revokes the lease.

**Mid-play route loss:** an `AudioTrack.OnRoutingChangedListener` and an
`ACTION_AUDIO_BECOMING_NOISY` receiver abort the line (`pause`, `flush`, `stop`, the existing
`abort()`). The update is re-posted as Notify with "Playback stopped: headphones disconnected".
**No retry on the speaker.**

### 3.5 Voice reply session (opt-in microphone, separate from delivery)

- **Opt-in.** The setting "Reply by voice" is off by default. Turning it on requires consent and voice enrollment (4.8), and both are gated by device authentication (`BiometricPrompt` with `BIOMETRIC_STRONG`, or the device credential).
- **Start.** Only from a **user gesture in a visible app screen**: the Reply button on an update in the app, or a notification action that **opens the app's reply screen**. The notification action itself doesn't open the microphone. The session starts once the screen is showing and its listening state is visible. Nothing else can start it: not a notification arriving, not the end of auto-reply playback, not an agent request, not a timer.
- **Time limits (proposed, D12).** Listening ends after one utterance, or 10 s without speech. The whole session closes after 60 s. A visible countdown and a Stop button are on screen the whole time, and Android's own microphone indicator shows.
- **Closes immediately** on Stop, timeout, the app leaving the foreground, an incoming call, the screen locking, or a change of input route (for example the Bluetooth headset disconnecting). **The microphone never silently switches to the phone mic.**
- **Lock screen (D14).** Proposed: no voice reply while locked. The reply screen asks for unlock first.
- **After the utterance:** on-device verification against the enrolled profile returns `match`, `no_match` or `uncertain` (4.8). **Only `match` sends.** For `no_match` or `uncertain` (too short, too noisy, unvalidated microphone route, model missing or failed), the transcript is shown and nothing is sent; the person can tap Send, which counts as a fresh user gesture, or type instead.
- **What a matched reply may do:** send its text as the person's message in that conversation, the same as typing it. It can't approve a tool, answer a secret request, confirm a purchase or send, change settings, grant an auto-reply lease, or change enrollment. Those need device authentication every time, whatever the voice match says.
- **Audio handling.** Raw audio isn't stored. It goes only to the speech recognizer the person already uses (on-device, or the host's speech server; 2.5) and to the on-device verifier. The voice embedding never leaves the device.

## 4. Architecture and integration seams

### 4.1 Where code goes (repository rules: logic in `sharedLogic`, platforms bind)

| Piece | Module / package | New or changed |
|---|---|---|
| `AttentionEvent.ResultReady` (new kind), `dedupKey = "result:$conversationId:$sourceMessageId"` | `sharedLogic/commonMain/.../data/notify/AttentionEvents.kt` | change |
| `ProactiveUpdateLedger`: persisted, bounded, keyed by `dedupKey`, storing the lifecycle state (4.3) | `sharedLogic/commonMain/.../data/notify/` (new file), over `SecureSettingsStore` | new |
| `ProactivePolicy`: pure decision `(event, prefs, focus, lease?, route, dnd, inCall, now) → Suppress(reason) / Notify(silent / chime) / Speak(leaseId)` | `sharedLogic/commonMain/.../data/notify/` | new |
| `SpeakLease` and `SpeakLeaseRegistry` (memory only) | `sharedLogic/commonMain/.../data/voice/output/` | new |
| `ProactiveSpeaker`: text → `HostVoiceEndpoint.synthesize` → `EndpointVoiceMouth` → `AudioPlayer`. **Takes no `VoiceAudio`** (so it can't reach `microphone()`), only an `AudioPlayer` factory bound to a route | `sharedLogic/commonMain/.../data/voice/output/` | new |
| `RouteGuardedPlayer`: wraps the Android `AudioTrack` line, checks `getRoutedDevice()`, routing-change and becoming-noisy abort | `sharedLogic/androidMain/.../voice/audio/android/` | new (Android `actual`/binding) |
| `PlatformInterruptions` port: `dndAllowsSound()`, `isInCall()`, `isLocked()` | `sharedLogic/commonMain` interface; Android binding in `app` | new |
| Android publisher: channels `letta-proactive` (`IMPORTANCE_DEFAULT`, no sound) and `letta-proactive-chime`, public version, actions | `app/.../channel/ProactiveNotificationPublisher.kt` | new (binding) |
| Producer: a `conversation_activity` listener while connected, plus a heartbeat fallback | `sharedLogic` source adapter (like `channelLaneActivitySource`); `ChannelHeartbeatSync` submits `ResultReady` instead of / in addition to the reply notification (decision D5) | new + change |
| Settings UI (Notify / Chime toggle; per-task "Read me the result on headphones") | `sharedUI/commonMain` (shared UI rule) | new |
| Desktop: Notify + Listen toast, no auto-speak (no per-device route) | `desktop/` binding only | change |
| `VoiceReplySession`: the only proactive-adjacent holder of a microphone; constructed only with a `UserGestureStart` token minted in `sharedUI` click handlers; one utterance, timeouts, route-change close | `sharedLogic/commonMain/.../data/voice/reply/` (new package) | new |
| `SpeakerVerifier` port (`enroll`, `verify → Match / NoMatch / Uncertain(reason)`, `delete`) and `EnrollmentStore` (encrypted embeddings) | `sharedLogic/commonMain` port; Android binding over an ONNX model (4.8) | new |
| `ConsequentialActionGate`: every approval, secret answer and confirm path asks for device authentication; voice input can't satisfy it | `sharedLogic` port; Android binding `BiometricPrompt` (`BIOMETRIC_STRONG` or device credential). No production `BiometricPrompt` use exists at `origin/main` `7c566521a3` (`git grep`). | new |

Before the plan gate, run `python3 scripts/ci/package_headroom.py --package com.letta.mobile.data.notify --package com.letta.mobile.data.voice.output ...`
as AGENTS.md requires. This document didn't run it, so whether those packages have room is unknown.

### 4.2 Event contract (wire → client)

Required host addition (gap K1): extend `conversation_activity` or add `result_ready_v1`:

```jsonc
{
  "v": 1, "type": "conversation_activity", "id": "<frame id>", "ts": "<host ts>",
  "agent_id": "...", "conversation_id": "...",
  "milestone": "persisted",
  "source_message_id": "...",          // stable identity for dedup
  "client_message_id": "...",
  "at": "<message created_at>",         // used for freshness and backlog detection
  "role": "assistant",                  // NEW: only assistant results qualify
  "origin": "background" | "interactive", // NEW: interactive turns are already on screen
  "attention": "none" | "notify"       // NEW: agent's request; a hint only, the client still decides
}
```

The agent can **ask** (`attention: notify`). It can never ask for speech; only a client-side lease
produces speech. Unknown fields are ignored, and a missing `role` is treated as **not qualifying**
(fail closed).

### 4.3 Lifecycle and the words we use

Each state is a distinct record in the ledger and in telemetry. None is inferred from another.

```
HOST:   emitted ──(Iroh)──▶
DEVICE: received → gated ─┬─ suppressed(reason)
                          ├─ posted ─▶ displayed? ─▶ opened(Read|Listen) | dismissed | replaced
                          └─ speak-eligible ─▶ queued ─▶ synthesizing ─▶ playing ─▶ played-out
                                                   └──────────────┴──────────▶ aborted(reason) ─▶ posted
```

| Term | Exact observable | Not the same as |
|---|---|---|
| **sent / emitted** | host log of frame id + `source_message_id` | received |
| **received** | the client parsed the frame (ledger row created) | posted |
| **posted** | `NotificationManagerCompat.notify()` returned without throwing **and** permission and app notifications were enabled (the existing `publish()` semantics) | displayed |
| **displayed** | after posting, `NotificationManager.getActiveNotifications()` contains our tag/id | seen |
| **seen** | the person **opened** it (Read, Listen or body tap via `PendingIntent`). A dismiss (`deleteIntent`) is recorded as *dismissed*, not seen. Glances without a tap are **not observable**. | heard |
| **queued** | `ProactiveSpeaker.speak()` accepted the update (lease checked) | playing |
| **started** (`VoiceMouthEvent.Started`) | first synthesized chunk ready, **before** audio output (`EndpointVoiceMouth.kt:186`) | audible |
| **playing** | `playedFrames() > 0` on the guarded line **and** `getRoutedDevice().id == routeDeviceId` | played |
| **played-out** | `play()` returned normally (`Finished`) with `playedFrames ≥ framesWritten − bufferFrames` and no route change seen | heard |
| **heard** | **not observable by the app.** Only proxies: played-out on a headset route followed by a later Read tap. The product never claims "heard". | — |

### 4.4 Dedup, offline and crash

- **Identity.** `dedupKey = result:<conversationId>:<sourceMessageId>`. All producers (Iroh frame, heartbeat, reconnect replay) map to the same key.
- **Persisted ledger.** It stores the key → last state + timestamps, bounded to N = 2048 entries or 14 days, oldest out. The write happens **before** `notify()` and before `queued`, so a crash between the two can't double-post. If the process dies after the write and before the post, that update is lost to the ledger, and the reconcile pass re-posts it as **Notify only**.
- **Offline / reconnect.** Updates with `at` older than `freshness`, or more than one update arriving in one reconnect batch, go to a single summary notification ("3 updates from Lester"). **They're never spoken, lease or not.**
- **Crash or kill during playback.** The lease is memory-only, so it's gone. On restart, a ledger row in `queued`/`playing` is moved to `aborted(process_death)` and re-posted as Notify. Playback is never resumed.
- **Existing `AttentionGate`.** Keep it for its process-level dedup. `ResultReady` additionally consults the ledger, so a restart doesn't re-announce.

### 4.5 No microphone in the notification and playback path

- By construction, `ProactiveSpeaker` and its binding receive no `VoiceAudio` and no `AudioCapture`, so the type system blocks the call. An architecture test (the pattern of `LocalSpeechPortIsolationTest`) asserts that nothing in `data.notify` or `ProactiveSpeaker` imports `VoiceAudio`, `AudioCapture`, `AudioFrameSource`, `LocalSpeechRecognizer` or `WakeWord*`.
- At runtime on Android, during and 2 s after every proactive playback, `AudioManager.getActiveRecordingConfigurations()` must contain no session whose client is this app. It's logged as a counter.
- The wake listener already suppresses hits while the app speaks (`WakeWordListener.kt:70`). Proactive playback must report "speaking" to it the same way, so its own audio can't trigger a wake.
- **The voice reply session is the one exception, and it's separate by construction.** It lives in its own package and needs a `UserGestureStart` token. An architecture test asserts that nothing in `data.notify`, `ProactiveSpeaker`, notification receivers or services can mint that token or construct the session. On device, recording sessions owned by the app must be zero outside an active reply session (5.4).

### 4.6 Privacy

- Notification surfaces carry no result text: not in the body, not in the public version, not in Android's ongoing notification.
- Result text is fetched only after Read or Listen, then synthesized via the host (`HostVoiceEndpoint`, key held on the host). Telemetry carries ids, states, durations and reason codes only, following existing practice (`AudioChunk`/`PcmChunk.toString()` print sizes only).
- **Voice enrollment** needs explicit consent on a dedicated screen, plus device authentication. Only embeddings are stored, never raw audio. They're encrypted at rest with an Android Keystore key, excluded from cloud backup and device transfer, and never synced to the host or other devices. Deleting is one tap (device-authenticated); sign-out, unpair and turning the setting off delete too, and each deletion is verified by reading back an empty store. A model change requires re-enrollment; nothing re-derives a profile from stored audio, because none is kept.
- The desktop's finished-reply toast and the Android reply notification currently show reply text (2.2, 2.3). That stays unchanged for those paths in v1, but the PM should decide whether proactive updates replace them (decision D5).

### 4.7 Platform constraints

| Platform | v1 scope | Constraint |
|---|---|---|
| Android | Notify (default), Read/Listen, Chime, spoken auto-reply: all in the first release | Needs `POST_NOTIFICATIONS` (declared). The background process is held by `ChatPushService` (REMOTE_MESSAGING FGS). **To verify on device:** whether audio started from a notification action or by auto-speak while backgrounded needs its own foreground service type (`mediaPlayback`) under Android 14 rules. Under Android 12+, an FGS started from a notification action counts as user interaction, but auto-speak doesn't. If an FGS is required and can't start, auto-speak **fails closed to Notify**. `BLUETOOTH_CONNECT` isn't declared; reading `AudioDeviceInfo` type and id doesn't need it, but verify `productName` on Android 12+. |
| Android: voice reply | Session runs in a foreground Activity, so no microphone foreground service is planned. **To verify on device:** Android 14+ while-in-use microphone rules when the session starts from a notification action that opens the Activity; OEM microphone indicators; HFP/SCO routing for Bluetooth headset microphones. | If any of these can't be met, voice reply is unavailable on that route or device (fail closed). |
| Desktop (JVM) | Notify + Listen (window toast with action); no voice reply in this release | Default Java Sound mixer only, with no headset identity, so **no auto-speak** until per-device output and a route guard exist. |
| Web (wasm) | none in v1 | No voice mode and no OS notifications. In-app badge only (existing lanes). |
| iOS | none | No target. |

### 4.8 Speaker verification: a filter, not authentication

**Primary sources (checked 2026-12-04, read-only):**
- **NIST SP 800-63B §3.2.3:** a biometric "is not recognized as an authenticator by itself", and "Biometric comparison based on voice SHALL NOT be used." (https://pages.nist.gov/800-63-4/sp800-63b.html)
- **Android biometric classes:** Class 3 allows ≤ 1 false accept in 50,000 and ≤ 7% spoof acceptance. Its voice examples are a replayed "Ok, Google" recording and imitation. (https://source.android.com/docs/security/features/biometric/measure)
- **Google Voice Match:** "a similar voice or recording could cause Voice Match to [think] it's you". Audio and the voice model may go to Google's servers temporarily. (https://support.google.com/pixelphone/answer/14579631)
- **Apple, Personalized Hey Siri:** on device and text-dependent; 4.3% EER; 5.2% false rejects and 3.2% imposter accepts in end-to-end tests; wakes "(for the most part) only" for the owner; makes no security claim. (https://machinelearning.apple.com/research/personalized-hey-siri)
- **ASVspoof 2019:** verification "is vulnerable to spoofing"; some fakes can't be told apart from real speech "even by human subjects". (https://arxiv.org/abs/1911.01601)
- **Short speech degrades verification:** studied at 0.5 to 2.0 s. (https://arxiv.org/abs/2310.04681)

**Decision.** A `match` only means "probably the enrolled person, under the conditions we tested." It
lets a reply be sent as a message (3.5) and nothing more. Recordings, cloned voices and similar
relatives are expected to pass sometimes, and **no anti-spoofing is claimed**.

**Fail closed.** `uncertain` applies to: speech shorter than the validated minimum (D16); low SNR;
an input route type not in the validated allowlist (for example Bluetooth HFP narrowband until it
passes C18); verifier errors or timeouts; no enrollment; or a model whose version differs from the
enrollment's. The decision uses one fixed threshold chosen on held-out data, with no per-user
tuning and no implicit enrollment from later use in this release. Apple's paper notes the risk that
implicit updates corrupt the profile.

**Model and runtime candidates. Choosing one is release blocker K8.**

| Candidate | Runs | Licence as published | Notes |
|---|---|---|---|
| WeSpeaker VoxCeleb ResNet34 / ECAPA (ONNX) | on device via ONNX Runtime or sherpa-onnx | models "follow the license of its corresponding dataset"; VoxCeleb → CC BY 4.0 (https://github.com/wenet-e2e/wespeaker/blob/master/docs/pretrained.md) | **recommended first evaluation**; attribution needed |
| 3D-Speaker CAM++ (7.2M params, 0.65% EER on VoxCeleb1-O) | on device | code Apache-2.0; model terms on the ModelScope cards, **not verified**; main models trained on an unnamed 200k-speaker Mandarin set (https://github.com/modelscope/3D-Speaker) | strong accuracy, unclear provenance |
| SpeechBrain ECAPA (0.80% EER) | needs an ONNX export | Apache-2.0 model card; VoxCeleb data terms not stated (https://huggingface.co/speechbrain/spkrec-ecapa-voxceleb) | export work |
| Picovoice Eagle | on device; Android SDK | SDK Apache-2.0, but needs an AccessKey with **internet validation** and a commercial plan (https://github.com/Picovoice/eagle) | quickest integration; closed model, no published accuracy |
| openWakeWord custom verifier | — | — | **rejected**: its docs say it is "not intended to perform the task of speaker verification directly" |

The sherpa-onnx speaker models say "Each model has its own license"; check each before bundling.
VoxCeleb's own data terms weren't found on its page; the licensing review must confirm them.

## 5. Verifiability: how strong a claim we can make

### 5.1 Three kinds of claim, each proved differently

1. **Deterministic invariants**, proven by construction and exhaustive or property tests, not by sampling. Examples: "Speak requires a valid, unconsumed lease"; "a backlog item is never Speak"; "the policy never outputs Speak when the route ≠ the lease route". `ProactivePolicy` is pure, so these are checked over **all** combinations of its finite inputs (enumerated) plus kotest-property for ids and timestamps. The repo already has Kotest on jvm and Android host (`56aba9a3b5`, #2820) and `docs/testing-with-kotest-property.md`. A passing exhaustive test is a proof about the **policy function**, not about the platform underneath.
2. **Platform-dependent behaviours**, estimated by sampling on real devices. Examples: "audio stops within 300 ms of headset unplug"; "no audio comes out of the phone speaker after BT disconnect"; "notification displayed within X s". These get **probability bounds** (5.2).
3. **Not observable** (heard, glanced at), never claimed.

### 5.2 Probability bounds: rules and worked examples

**Define the population and the denominator before the run.** Each sampled claim states:
- **Unit:** one trial = one injected event (for example one headset disconnect during playback).
- **Population:** device models × OS versions × route types in the support matrix (decision D6). Bounds apply only to that population.
- **Failure:** written in advance with an instrument (for example "any sample above −50 dBFS on the speaker capture mic ≥ 50 ms after disconnect").
- **Denominator:** trials that actually executed the precondition (playback had `playing` state when the fault was injected). Trials where the precondition didn't happen are reported separately, never dropped silently.

**Zero failures, exact one-sided bound.** With `x = 0` failures in `n` independent trials, the exact
(Clopper–Pearson) one-sided upper 95% bound on the failure rate `p` is `1 − 0.05^(1/n)`. The
"rule of three", `3/n`, approximates it.

| n (0 failures) | exact 95% upper bound | 3/n |
|---|---|---|
| 59 | 4.95% | 5.08% |
| 299 | 0.997% | 1.003% |
| 300 | 0.994% | 1.000% |
| 2,995 | 0.0999% | 0.1002% |

So "fewer than 1% failures with 95% confidence" needs **299** clean independent trials, and "fewer
than 0.1%" needs **2,995**. With **one** failure the bound gets worse: 1/300 gives an upper bound
of 1.57% and 1/3000 gives 0.158% (exact binomial, 95% one-sided).

**Independence vs device clustering.** Trials on one phone aren't independent: a broken Bluetooth stack
fails every time. Report both:
- **Per-device level:** if every one of `k` devices passes all its trials, the bound on the *fraction of devices that would fail* is `1 − 0.05^(1/k)`. That's **25.9%** for k = 10, **13.9%** for k = 20 and **9.5%** for k = 30. Ten clean phones prove much less than people assume.
- **Per-trial level with a design effect:** `n_eff = n / (1 + (m − 1)·ρ)`, with `m` trials per device and intra-device correlation `ρ`. Example: 10 devices × 300 trials = 3,000. At ρ = 0.01, DE = 3.99, n_eff ≈ 752, bound ≈ **0.40%**. At ρ = 0.05, DE = 15.95, n_eff ≈ 188, bound ≈ **1.58%**, not the naive 0.0999%. ρ is unknown until measured. Report the bound for ρ = 0.05 unless the data supports smaller.
- **Never pool** across route types (wired/A2DP/BLE) for a route-loss claim. Each type is its own population.

**What we may not do:** quote any confidence without a run log (device, OS, build SHA, trial count,
failures, instrument). As of this document, **no such run exists**, so every number above is a
calculation example, not a result.

### 5.3 Fault injection (each a scripted, logged trial)

| Fault | How injected | Expected |
|---|---|---|
| Wired unplug mid-play | relay/USB switch rig on the 3.5 mm/USB-C adapter, or a manual pull with timestamped capture | abort ≤ 300 ms, no speaker audio, re-post Notify, lease revoked |
| BT A2DP / BLE drop mid-play | power off the headset, or `adb shell cmd bluetooth_manager disable` | same |
| BT reconnects to a *different* headset | pair two headsets, switch | lease route id mismatch → no speech |
| Incoming call during play | emulator `gsm call` or a real call | focus loss → stop. No resume after the call. Lease revoked. |
| DND on | `adb shell cmd notification set_dnd on` (API-dependent) | Speak denied → Notify, chime silent |
| Locked screen | `adb shell input keyevent 26` | content not on lock screen (screenshot), auto-speak follows D4 |
| Process kill during `playing` | `adb shell am kill` / `kill -9` | on restart: ledger `aborted(process_death)`, one Notify, no audio |
| Network loss → reconnect with 5 queued results | toggle airplane mode | one summary notification, zero speech |
| Duplicate delivery | replay the same frame ×3, plus the heartbeat for the same message | one post |
| Notification permission revoked | `pm revoke ... POST_NOTIFICATIONS` | ledger `suppressed(PublishRejected)`, no speech (Speak doesn't bypass Notify being off) |
| TTS host unreachable | block the host voice endpoint | Listen shows an error, no partial audio claims |

### 5.4 Physical audio and microphone checks

- **Speaker leak test:** a reference microphone taped to the phone speaker grille, recording into a separate laptop. The headset output is captured by a USB audio interface (wired) or a BT receiver with a line-out. A trial fails if the speaker capture exceeds the pre-declared threshold (default −50 dBFS RMS over 50 ms windows, calibrated against room noise per session) after `t_disconnect + 300 ms`.
- **Abort latency:** `t_abort − t_disconnect`, where `t_disconnect` comes from the relay log (wired) or the headset power-off timestamp, and `t_abort` is when headset-capture energy drops below the threshold. Report p50/p95/max per route type. Clock sync: a single capture host records both channels.
- **Mic never opened:** (a) the architecture test in 4.5, (b) `getActiveRecordingConfigurations()` sampling during the trial, (c) Android's privacy indicator (green dot) checked in a screen recording during every Listen/auto-speak trial, (d) `adb shell dumpsys audio` recording section captured before and after.

### 5.5 Latency metrics (definitions; no values measured)

| Metric | From → to | Clock |
|---|---|---|
| `L_deliver` | host `emitted.ts` → device `received` | host and device clocks; report skew from an NTP check |
| `L_post` | `received` → `posted` | device monotonic |
| `L_display` | `posted` → first `getActiveNotifications` hit | device |
| `L_listen_first_audio` | Listen tap → `playing` (`playedFrames > 0`) | device |
| `L_auto_first_audio` | `received` → `playing` (lease path) | device |
| `L_abort` | route loss → output silent (physical, 5.4) | capture host |
| `L_heartbeat_fallback` | `at` → `posted` when Iroh is down; bounded below by WorkManager scheduling (15 min period, system may defer) | — |

Report p50/p95/p99 with the denominator. Percentiles over fewer than 20 samples are reported as raw values.

### 5.6 Speaker verification and voice reply evaluation (proposed; nothing measured)

- **Populations.** Enrolled targets: at least 30 adults (D17) across sex, age and accent. Impostors are reported **separately by category**, never pooled:
  - strangers;
  - **household members**: partner, same-sex sibling or twin, parent and child;
  - TV, radio and podcast speech;
  - **replay** of the target's own recorded voice through a phone speaker and a Bluetooth speaker near the mic;
  - **cloned voice**: current zero-shot TTS from about 10 s of the target's public audio.
- **Conditions.** Speech length buckets of 0.5, 1, 2 and 4 s or more, plus the real reply phrases. Input routes: phone mic, wired headset mic, Bluetooth headset mic (HFP), in-car. Quiet, noisy and reverberant rooms. Each target device model in D6.
- **Metrics.** FRR per target; FAR per impostor category, duration and route; and the `uncertain` rate (a fail-closed outcome costs usability, so it's reported).
- **Denominators and clustering.** As in 5.2: count impostor speakers and households, not only attempts. 0 accepts in 299 independent impostor speakers gives < 1% at 95%. 10 clean households only bound the household accept share below 25.9%.
- **Proposed targets (not measured; D13):** FRR ≤ 5% for speech of 2 s or more on validated routes. Stranger FAR ≤ 1% at 95% confidence. **Household, replay and clone accept rates are reported, never promised**, and are the reason verification can't authorize anything.
- **Microphone checks.** Outside an active reply session, sampling `getActiveRecordingConfigurations()` finds no recording owned by the app. During a session, the mic indicator and on-screen state are visible in a screen recording. After Stop, timeout, background or route loss, recording ends within 300 ms (proposed).

## 6. Claim → observable → test → gate matrix

| # | Claim | Kind | Observable | Test | Gate |
|---|---|---|---|---|---|
| C1 | The notification and playback path never opens the mic | invariant + sampled | no imports (arch test); no recording config owned by the app | `ProactiveMicIsolationTest` (architecture-tests); device trials (5.4) | arch test in required `test`; release: 0 recordings in ≥ 299 trials per enabled route type (Listen and auto-reply) |
| C2 | Speak only with a valid lease on its route | invariant | `ProactivePolicy` output | exhaustive policy test over enum inputs plus property test | `:sharedLogic:jvmTest` (required `shared-multiplatform`) |
| C3 | No backlog narration | invariant | policy output for stale or batch input | exhaustive policy test; reconnect fault (5.3) | jvmTest; release: 0 speech in all reconnect trials |
| C4 | No speaker fallback on route loss | sampled | speaker capture energy | fault injection with physical capture | release: 0 leaks in ≥ 299 trials per enabled route type, **and** ≥ 10 device models, per-device result reported |
| C5 | Abort quickly on route loss | sampled | `L_abort` | same rig | release: p95 ≤ 300 ms per enabled route type (target, decision D7) |
| C6 | One post per update, across restarts | invariant + sampled | ledger + `getActiveNotifications` | ledger property test (replay/permute producers); kill-restart fault | jvmTest; release: 0 duplicates in ≥ 299 replay trials |
| C7 | No content on the lock screen | sampled | locked-screen screenshot | instrumented test + manual on ≥ 5 OEM skins | release |
| C8 | DND respected | sampled | chime/speech absent with DND on | fault injection | release (chime and speech) |
| C9 | Lease expires on disconnect, call end, TTL, restart | invariant + sampled | `SpeakLeaseRegistry` state | unit tests over the event sequence; device faults | jvmTest; release: every revocation trigger exercised on each enabled route type |
| C10 | Only the granting device speaks | invariant | lease `installId` | unit test; two-device trial | jvmTest; release: two-device trial passes |
| C11 | "played-out" means playback actually completed | sampled | `playedFrames` vs written; headset capture | rig: compare capture duration with synthesized duration | release (Listen and auto-reply): 0 out-of-tolerance (±100 ms) in ≥ 299 trials, i.e. < 1% at 95% |
| C12 | Update known within bound when connected | sampled | `L_deliver + L_post` | rig with a scripted host event | report only; target set after the first measurement (D7) |
| C13 | The mic opens only in a user-started, visible reply session | invariant + sampled | `UserGestureStart` provenance; no app-owned recording outside a session | arch test (token minting and construction sites); device sampling (5.6) | arch test in required `test`; release: 0 out-of-session recordings in ≥ 299 delivery and playback trials |
| C14 | The session closes on timeout, Stop, background, call, lock and route change, with no fallback to the phone mic | invariant + sampled | session state; recording end time | state-machine tests; device faults including a Bluetooth headset disconnect mid-utterance | jvmTest; release: every trigger exercised per enabled route type, 0 phone-mic fallbacks |
| C15 | `no_match` or `uncertain` never sends | invariant | policy output | exhaustive test over verdict × reason | jvmTest (required) |
| C16 | Consequential actions need device auth; voice can't satisfy it | invariant | `ConsequentialActionGate` | tests on every approval, secret and confirm path, red without the gate | jvmTest plus an Android instrumented `BiometricPrompt` check |
| C17 | Enrollment needs consent and device auth; embeddings are encrypted, local only, and deletable | invariant + inspection | store contents, backup rules, deletion readback | unit tests; backup/transfer exclusion check; a forensic pull showing no plaintext embedding or audio | release |
| C18 | Verification error rates per category, duration and route | sampled | FRR / FAR / uncertain (5.6) | evaluation run with physical playback | release: D13 targets on each enabled route; household, replay and clone results published as measured |
| C19 | No voice reply while locked (if D14 = no) | invariant + sampled | keyguard state at start | unit test; device trial | release |

Gates are evaluated on a **release build SHA**, and the run log is committed under `docs/evidence/`.

## 7. Release plan: one release, gates as definition of done

Everything below ships in **one Android release**. Milestones order the engineering work; they
aren't separate releases, and no milestone's output goes to users on its own. Desktop gets Notify +
Listen in the same release; web and iOS are out of scope (4.7).

### 7.1 Engineering milestones (all required for the release)

| Milestone | Delivers | Done when |
|---|---|---|
| **M0 Contract** | host adds `role`/`origin`/`attention` to `conversation_activity` (K1); ledger, `ProactivePolicy`, `SpeakLeaseRegistry` | host frame contract test; exhaustive policy and lease tests green (C2, C3, C6, C9, C10 invariants) |
| **M1 Notify + Read/Listen** | generic notification (the default), public version, coalescing, Read deep link, Listen on the current route | C1 arch test; C6, C7, C11 device runs |
| **M2 Chime** | opt-in chime channel and coalescing window | C8 (chime); 0 multi-chime bursts in the scripted burst test |
| **M3 Spoken auto-reply** | grant UI, `RouteGuardedPlayer` (route guard, becoming-noisy), DND/call/lock checks, FGS resolution (K4) | C1, C3, C4, C5, C8 (speech), C9, C10 device runs at the stated n |
| **M3b Voice reply + speaker verification** | `VoiceReplySession`, enrollment and deletion UI, `SpeakerVerifier` on the chosen model (K8), `ConsequentialActionGate` | C13–C19 device and CI runs; licensing review for K8 signed off |
| **M4 Release candidate** | all of the above on the release build SHA | every gate in section 6 re-run on that SHA, run logs committed under `docs/evidence/`; internal dogfood with no Sev-1 "unexpected audio" or "content on lock screen" report (duration: D10) |

### 7.2 Definition of done

The release ships only when **all** of these hold on the release build SHA:
1. Every row of the section 6 matrix meets its gate, with the run log (device, OS, build SHA, trial count, failures, instrument) committed.
2. Every invariant test (C2, C3, C6, C9, C10, C15, C16, and the C1 and C13 architecture tests) is in a required CI job.
3. Notify is what a fresh install does with no settings changed. Chime, spoken auto-reply and voice reply are off until the person turns them on.
4. The limits in 4.7 and section 9 are true of the build and stated in user-facing copy: no auto-reply on desktop/web, no auto-reply without a supported headset, real-time delivery only while connected, and "voice match isn't a security check" in the voice reply settings.

**If a gate fails,** the fix is code, not a later phase. The one allowed narrowing is per route type
(D11): a headset route type (wired, A2DP, BLE) that fails C4 or C5 is left out of the grant UI's
allowlist for this release, so auto-reply can't be granted on it. The release still needs at least
the route types in D11's minimum to pass. Shipping auto-reply on a route type that hasn't passed is
never allowed.

### 7.3 Flags

These flags are kill switches and allowlists, not phasing.

| Flag | Default in the release | Purpose |
|---|---|---|
| `proactive.enabled` | on | remote/build kill switch for the whole feature. Off falls back to today's behaviour. |
| `proactive.autoReply.enabled` | on | kill switch for spoken auto-reply alone. Off hides the grant UI and revokes live leases; Notify/Listen continue. |
| `proactive.autoReply.routeTypes` | the route types that passed C4/C5 | allowlist read by the grant UI and re-checked at play time |
| user setting `chime` | off | the person's opt-in |
| user grant (`SpeakLease`) | none | per task, per device, per headset; memory only |
| `proactive.voiceReply.enabled` | on | kill switch for voice reply. Off ends live sessions and hides Reply by voice; enrollment data is kept until the person deletes it. |
| `proactive.voiceReply.inputRouteTypes` | the input routes that passed C14/C18 | allowlist; other routes return `uncertain` |
| user setting `voiceReply` | off | opt-in; requires enrollment |

Turning a kill switch off must take effect without an app update and must revoke active leases
before the next playback starts; that is part of C9's test.

## 8. Decisions for the PM

| # | Decision | Recommendation |
|---|---|---|
| D1 | Lease TTL | 30 min |
| D2 | Chime coalescing window | 120 s |
| D3 | Auto-speak during DND | Decided (Emmanuel 2026-12-05): No (falls back to Notify) |
| D4 | Auto-speak while the phone is locked | Decided (Emmanuel 2026-12-05): Yes on a headset (that's the main use case); content still never shown on the lock screen |
| D5 | Do proactive updates replace the existing reply notification (which shows text)? | Yes on Android for background turns. Keep the desktop toast as is in v1. |
| D6 | Device/OS support matrix for the release claims | ≥ 10 models, Android 12–15, wired + A2DP + BLE |
| D7 | Latency and abort targets | abort p95 ≤ 300 ms; delivery target after the first measurement |
| D8 | Should desktop ever auto-speak? | Not until per-device output exists |
| D9 | Which statistical claim goes in release notes | "Tested: 0 speaker leaks in N trials across K devices", never "never" |
| D10 | Internal dogfood length before external rollout of the release candidate | 2 weeks |
| D11 | Minimum headset route types that must pass for the release to ship with spoken auto-reply | wired + A2DP; BLE included only if it passes |
| D12 | Voice reply time limits | one utterance; 10 s without speech; 60 s per session |
| D13 | Verification targets (proposed, unmeasured) | FRR ≤ 5% at ≥ 2 s; stranger FAR ≤ 1% at 95% confidence; household, replay and clone reported only |
| D14 | Voice reply from the lock screen | no; unlock first |
| D15 | Enrollment size | 5 to 10 utterances on the device, in the person's usual conditions; settled by the evaluation |
| D16 | Minimum speech length before verifying | 2 s; shorter is `uncertain` |
| D17 | Evaluation panel size | ≥ 30 enrolled targets, ≥ 10 households, all replay and clone conditions |
| D18 | Verifier model | WeSpeaker VoxCeleb (CC BY 4.0) first, pending K8 |

## 9. Known gaps and risks

- **K1. Release blocker.** `conversation_activity` lacks role/origin, so the client can't yet tell an agent result from other inbox activity. Spoken auto-reply needs the real-time path: the heartbeat is at least 15 minutes, so its items always fail the 60 s freshness rule and are never spoken. Without the host change the release can't meet G4.
- **K2.** With Iroh down, Android delivery is bounded by WorkManager's 15-minute period, and the system may defer further. No remote push exists.
- **K3. Release blocker.** No mid-stream route guard exists (2.5); spoken auto-reply depends on it.
- **K4. Release blocker.** The FGS requirements for background playback on Android 14+ are unverified (4.7). It must be resolved on device in M3; if auto-reply can't start audio from the background, it fails closed to Notify, which would fail G4.
- **K5.** The desktop has no output-device identity, hence no spoken auto-reply there in this release.
- **K6.** Dedup today is process-only or last-id-per-conversation; the ledger is new storage and needs a migration-free design (new keys only).
- **Schedule risk.** Building everything at once puts the physical rig (5.4) and the ≥ 299-trial runs per route type on the release's critical path. They need the rig and devices in place before M3 finishes.
- **K8. Release blocker.** The speaker-verification model and runtime need a licensing review: VoxCeleb data terms, 3D-Speaker model cards, per-model sherpa-onnx licences, and Picovoice's commercial terms if chosen. No model is bundled until it's signed off.
- **K9. Release blocker.** Android microphone constraints for the reply session (4.7), including Bluetooth HFP input quality, are unverified on device.
- **K10.** No production code uses `BiometricPrompt` or device-credential gating today (`git grep` at `7c566521a3`); `ConsequentialActionGate` is new.
- **K11.** `letta-mobile-tkt4a` proposes accepting spoken approvals from the owner's microphone. That conflicts with C16, and the bead now carries a note reconciling it (microphone source isn't identity; approvals need device auth).
- **K12.** Privacy: voice embeddings are biometric data. The privacy policy and any regional biometric-consent requirements need review before release; that review isn't in this document.
- **K7.** Not verified here: host-side emission of `conversation_activity` for background turns, and package headroom for the new types.
