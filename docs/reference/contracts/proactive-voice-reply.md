# Proactive results and voice replies v1

Normative for the first Android release. The host owns the task result; Android owns notification presentation, grants, audio routing and capture. Unknown versions disable this feature; they do not fall back to automatic audio.

## PVR-1: Result envelope

Required fields: `version` (integer `1`), `result_id`, `task_id`, `conversation_id`, `producer_agent_id` (opaque nonempty strings), and `completed_at` (UTC RFC 3339). Accept only through the authenticated host feed and verify provenance and result access on fetch. Deduplicate by `result_id`, including across resume. The envelope is a pointer, not result text. Device and headset bindings are local grant fields, never host instructions.

## PVR-2: Private presentation

Default to a private Android notification with generic public redaction (no result, task, or agent details), Read and Listen. Read opens the authorized result; Listen explicitly requests playback of that result only. Neither starts capture. Optional chime defaults off. A replayed notification action must not affect a different result.

## PVR-3: One-time automatic playback grant

Local fields: `task_id`, `device_id`, `headset_id` (opaque strings), and `status` (`available`, `consumed`, `revoked`). Initially absent; only explicit user action creates it. Check all three IDs against the current context, confirm the actual selected output, and atomically consume the grant before starting automatic playback; concurrent delivery cannot reuse it. Cancellation, task termination without playback, or headset disconnect invalidates any unused grant. Do not restore a consumed or revoked grant after reconnect or process restart.

Route loss or change stops and discards queued audio; no speaker fallback or auto-resume. A preferred device or asynchronous route callback alone is not proof that samples cannot reach the speaker. If the platform path cannot meet this invariant, disable automatic playback on that path. Fail closed on unknown route identity.

## PVR-4: Separate capture permission

Receive, Read, Listen, chime, and automatic playback cannot open or arm the microphone. A separate, explicit foreground “Listen for my reply” action can start capture only with OS permission and a visible, cancellable indicator. Start only after playback ends; limit capture to 10 seconds of monotonic time or one reply, whichever ends first. Close on timeout, cancellation, permissions loss, app leaving foreground, or route change. Never reopen implicitly. The window binds to the current result, not the currently selected conversation.

## PVR-5: Conversational acceptance is not authority

Verification runs on-device. The local `speaker_outcome` enum is `ACCEPT`, `UNCERTAIN`, or `REJECT`. Accept gates intake of a conversational reply only. Uncertain or unavailable verification offers tap-to-reply; reject discards the captured candidate without submission. Do not export voiceprints or candidate audio for verification. **No voice authority:** no outcome or playback grant can approve tools, purchases, or sending messages; those paths retain independent explicit authorization. A matching voice is not proof of identity.

## PVR-6: Release evidence

Show time-aligned physical capture at the phone speaker through a real headset disconnect during playback, with an audible positive control. Independently observe OS-level microphone access during receive, each playback path, and the explicit reply window; a screenshot or indicator is not microphone evidence. A failed control or unobserved interval is inconclusive, not a pass.

Report rows with `metric` (`owner_rejection`, `household_false_accept`, `replay_accept`), `reply_length`, `mic_route`, `population`, `events`, `trials`, and `confidence_bound` (`method`, `level`, `lower`, `upper`). Define duration bins and populations in the report. Count all eligible attempted trials; report uncertain outcomes separately (and include uncertain owner trials in owner nonacceptance). No pooling across metrics or routes to hide failures. Use confidence bounds appropriate to the sampling design; do not assume repeated trials on one speaker are independent. A model score is not an ownership probability. Synthetic fixture rows are not release evidence.
