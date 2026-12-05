# Proactive results and voice replies v1

Normative for the first Android release. The host owns the task result; Android owns notification presentation, grants, audio routing and capture. Unknown versions disable this feature; they do not fall back to automatic audio.

## PVR-1: Result envelope

Required fields: `version` (integer `1`), `result_id`, `task_id`, `conversation_id`, `producer_agent_id` (opaque nonempty strings), and `completed_at` (UTC RFC 3339). Accept only through the authenticated host feed and verify provenance and result access on fetch. Deduplicate by `result_id`, including across resume. The envelope is a pointer, not result text. Device and headset bindings are local grant fields, never host instructions.

The result envelope is the `result_ready_v1` event on the canonical Iroh feed, emitted only for persisted assistant results. Include `source_message_id` (persisted message identity), `origin` (`background` or `interactive`), `role` (`assistant`), and `attention` (`none` or `notify`). `completed_at` is the completion timestamp; include `message_created_at` for freshness. `producer_agent_id` is the PRD's `agent_id`. Transport frame identity and correlation stay in the feed envelope, not the result identity. Missing or unrecognized role or origin disqualifies delivery. Attention is a hint, never permission. The client determines current focus locally.

## PVR-2: Private presentation

Default to a private Android notification with generic public redaction (no result, task, or agent details), Read and Listen. Read opens the authorized result; Listen explicitly requests playback of that result only. Neither starts capture. Optional chime defaults off. A replayed notification action must not affect a different result.

Coalesce chimes across agents, with at most one audible alert per 120 seconds (D2). Offline or queued results become a summary notification, never automatic speech.

## PVR-3: One-time automatic playback grant

Local fields: `task_id`, `device_id`, `headset_id` (opaque strings), and `status` (`available`, `consumed`, `revoked`). Initially absent; only explicit user action creates it. Check all three IDs against the current context, confirm the actual selected output, and atomically consume the grant before starting automatic playback; concurrent delivery cannot reuse it. Cancellation, task termination without playback, or headset disconnect invalidates any unused grant. Do not restore a consumed or revoked grant after reconnect or process restart.

Route loss or change stops and discards queued audio; no speaker fallback or auto-resume. A preferred device or asynchronous route callback alone is not proof that samples cannot reach the speaker. If the platform path cannot meet this invariant, disable automatic playback on that path. Fail closed on unknown route identity.

D3 proposed, pending product decision: Do Not Disturb suppresses automatic speech and falls back to Notify. D4 proposed, pending product decision: locked-device automatic speech is allowed only on a verified eligible headset with a valid grant. Neither proposal is an activation decision. Route loss before or during playback falls back to Notify.

## PVR-4: Separate capture permission

Receive, Read, Listen, chime, and automatic playback cannot open or arm the microphone. A separate, explicit foreground “Listen for my reply” action can start capture only while unlocked, with reply opt-in, enrollment, OS permission, and a visible countdown and Stop control. Start only after playback ends. End capture after one utterance, after 10 seconds without speech, or at the 60-second session deadline, using monotonic time (D12). Close on lock (D14), cancellation, permissions loss, backgrounding, or route change. Never reopen implicitly. The window binds to the current result, not the currently selected conversation.

## PVR-5: Conversational acceptance is not authority

Verification runs on-device against an encrypted, deletable local enrollment profile. The local `speaker_outcome` enum is `ACCEPT`, `UNCERTAIN`, or `REJECT` (PRD `match`, `uncertain`, `no_match`, respectively). Unavailable verification is uncertain. Only `ACCEPT` admits a voice reply into conversation. Otherwise show the transcript locally if available and send nothing; a fresh tap on Send is a manual conversational submission, not a voice acceptance. Do not export voiceprints or candidate audio for verification. **No voice authority:** tool approvals, secret release, purchases, external sends, settings changes, playback grants, and enrollment changes require device authentication independently of every speaker outcome. A matching voice is not proof of identity.

## PVR-6: Release evidence

Show time-aligned physical capture at the phone speaker through a real headset disconnect during playback, with an audible positive control. Independently observe OS-level microphone access during receive, each playback path, and the explicit reply window; a screenshot or indicator is not microphone evidence. A failed control or unobserved interval is inconclusive, not a pass.

Report rows with `metric` (`owner_rejection`, `household_false_accept`, `replay_accept`), `reply_length`, `mic_route`, `population`, `events`, `trials`, and `confidence_bound` (`method`, `level`, `lower`, `upper`). Define duration bins and populations in the report. Count all eligible attempted trials; report uncertain outcomes separately (and include uncertain owner trials in owner nonacceptance). No pooling across metrics or routes to hide failures. Use confidence bounds appropriate to the sampling design; do not assume repeated trials on one speaker are independent. A model score is not an ownership probability. Synthetic fixture rows are not release evidence.

## PRD traceability

The [PRD](../../architecture/proactive-voice-bridge-prd.md) retains product rationale, proposed decisions, and release gates. Its section 4.2 illustrates an alternative carrier; PVR-1 specifies the event fields used here.

| PRD scope | Contract or reason outside the interface |
|---|---|
| Sections 0–2 | Background and repository inventory; not interface requirements. |
| Sections 3.1–3.3 | PVR-2 presentation; PVR-4 capture isolation. |
| Section 3.4 | PVR-3 grant, route safety and fallback; lease tuning remains a product decision. |
| Sections 3.5, 4.5, 4.8 | PVR-4 capture and PVR-5 local verification and authorization. Model, tuning and enrollment sample counts remain evaluation choices. |
| Sections 4.1–4.7 | PVR-1/2/3/4/5 cover the event, dedup, offline, crash, routing and privacy boundaries. Storage internals, Android services and platform bindings are implementation choices subject to the release gates. |
| Sections 5–7 | PVR-6 evidence plus PRD release matrix, rollout and kill switches; the latter remain release requirements, not event fields. |
| Sections 8–9 | Decision and risk register; remaining proposed thresholds, rollout, supported routes and open platform risks are not settled by this contract. |
