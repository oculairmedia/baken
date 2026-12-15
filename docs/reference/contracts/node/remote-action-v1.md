# Remote actions v1

**Proposed for independent review.** This contract reserves no grants and enables no handler.
It covers level 1 of [Teleport v1](../teleport-v1/teleport-v1.md#8-level-1-act-remotely-decision-of-2026-12-04-shares-identity-not-this-wire).
A tool runs on the explicitly selected node. Its agent, session, turn, writer and placement stay home.
There is no continuation, checkpoint or implicit transfer of files. The target cannot forward the call.

## Identity and negotiation

1. Start on an authenticated member session. The target derives the caller from the verified transport identity.
   Both nodes must be active in the same constellation. The caller must have `node.execute` and hold the current
   agent writer at dispatch. The receiver checks that identity against its current placement. Unknown, stale
   or moving placement fails closed. Pairing alone gives no permission to invoke a tool.
2. The client selects the member's full node ID as printed by the membership view. The receiver compares
   `target_node_id` with its own ID. Names, routes, OS, model, software version, and a peer-supplied caller
   ID confer no authority. A disconnected target never falls back to local execution or a different node.
3. Use the current authenticated session's request and response envelopes with the message bodies below.
   A caller sends `remote_action_probe` with schema 1, a unique correlation ID, target ID, agent ID and
   conversation ID. Reply with `remote_action_offer` for that scope, echoing those fields. The offer is
   peer-specific and expires on disconnect, scope change, permission change or membership change.
   An unknown message, missing field or unsupported schema means the feature is unavailable.
4. The offer carries `execute` and `store` booleans, the advertised forms of the receiver's current
   `node.execute` and `store` membership capabilities, intersected with local availability. They retain their
   [membership meanings](../membership/membership-v1.md). Neither grants access to arbitrary files or processes.
   `client_act` means this receiver permits at least one explicitly delegated client operation in this scope.
   It is false by default. It is a receiver-local grant and never added implicitly to a membership preset.
   The offer lists only allowed tool IDs, each with its route (`execute` or `client_act`), argument
   schema revision and whether fresh local approval is required. An empty list permits no operation.
   A store-only replica cannot act. A client can act only through its own advertised client tools.

## Request and result

`remote_action_request` repeats schema, correlation ID, target ID, agent ID and conversation ID, with
`action_id`, `tool_id`, `revision`, `route`, `arguments` (an object) and `permissions` (an array of distinct
permission IDs). The home generates an opaque action ID per intended invocation and keeps it across retries.
A correlation ID distinguishes attempts. Tool IDs are receiver-owned registry names. Reject unknown fields in
the call, invalid types, empty identifiers, duplicate JSON keys, undeclared arguments and unsupported revisions.
Transport limits still apply. Neither side sends a bearer token, host path or ambient credential as authority.

The receiver looks up the tool and its required permissions locally. All requested permissions must be held
and all required permissions must be requested. The effective ceiling is the intersection of the authenticated
caller's scoped grant, the originating user and agent's delegated grant, the target's live policy, the route's
capability and the tool's own allowlist. The receiver must be able to verify each input independently.
An unverified grant or unknown scope denies the request. A route disallowed by policy is denied before an availability check. An offer can only narrow this ceiling. Check the
agent and conversation owner, membership, epoch, scope, tool, route, permissions and local binding before
approval and again immediately before dispatch. A changed grant also prevents disclosure of a cached result.

The target resolves named workspace bindings locally, enforces their boundaries and supplies any local secrets.
The request cannot pick a machine path, widen a binding, switch tools or synthesize approval. A tool needing
approval uses the receiver's normal consent flow, bound to this caller, scope, target, action and exact arguments.
On denial, expiry or unavailable approval, return a refusal without dispatch. A prompt shown at home is insufficient.

Reply `remote_action_result` echoes schema, correlation ID, target ID and action ID. A completed call has
`status: "ok"` and a schema-validated `result`. Every other reply has `status: "error"` and a stable `code`.
Return only permitted outputs to the authorized caller. Errors and telemetry omit arguments, local paths,
secrets and raw exception messages. Use `invalid_request` for malformed calls, `permission_denied` for all
authorization failures, `unsupported` for unavailable negotiated tools, `unbound` for missing local bindings,
`approval_denied` for unmet consent and `tool_failed` for a confirmed failure. No error starts an automatic
retry with a new action ID.

## Retries and recovery

The durable key is (constellation, authenticated caller node ID, action ID) at the selected receiver. Compare the
entire validated request except the correlation ID using structural JSON equality, ignoring object key order and
treating permission order as insignificant. Bind the record to the original target, grant scope and tool revision.

- Atomically reserve the key before prompting or dispatch. Concurrent duplicates share one decision and one
  invocation. Return `in_progress` while running or awaiting approval. A changed request under a known key
  returns `action_conflict`. Never disclose an existing result across scopes.
- Record dispatch intent before a side effect. Persist the terminal result before acknowledging it. For a
  duplicate, recheck access, then return the stored outcome under the current correlation ID without repeating
  a side effect or prompt. A different authenticated caller has an independent namespace.
- If a restart leaves dispatch uncertain, reconcile using a tool's durable receipt or return `outcome_unknown`.
  Never infer that a failed connection means the action did not run. Keep a tombstone for the lifetime of the
  grant if the output must be discarded. Do not reuse grant identities. Revocation invalidates associated calls.
- A request refused before reservation produces no entry. No action result changes placement or authorizes a
  later action. Logs may count outcomes and latency without storing tool inputs or results.

[Contract vectors](remote-action-v1.json) define negotiation, success, denial, replay and uncertainty cases.
Each case starts with the shown request, a matching binding and the shown authenticated session. Apply its
`context` to the test environment and replace named top-level fields with `request_overrides`. `expected` is
`ok` or the error code. `new_invocations` counts only fresh tool dispatches. Hold placement constant.
An implementation must run the vectors against the authenticated receiver and test concurrent duplicates,
changed permissions during approval, disconnect and restart around dispatch, and preservation of placement.
