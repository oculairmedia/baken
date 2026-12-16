# Mailbox wake bridge v1

## Purpose

The mailbox wake bridge is a host-local Unix-domain-socket protocol that turns a
mailbox arrival into one fixed native Letta Code `task_notification`. It does
not expose arbitrary JavaScript, prompts, mailbox bodies, tool calls, or
conversation creation.

## Authority and binding

The Node bridge owns the recipient-to-context binding. It loads only its
host-owned JSON configuration, keyed by recipient `agentId`; requests cannot
supply, override, or select a conversation. A binding must name a non-empty
agent ID and conversation ID. Missing, malformed, or mismatched bindings deny
the request.

The Unix socket must live in a private directory (mode `0700`) and is reached
only through its exact configured path. The bridge accepts newline-delimited
JSON requests only. Every request must carry the startup token from the same
private directory; invalid tokens fail closed.

## Request and response

Request shape:

```json
{"op":"mailbox_wake_v1","token":"...","agentId":"recipient","messageKey":"opaque-key"}
```

`messageKey` is opaque, non-empty, and bounded to 256 ASCII characters. The
bridge rejects extra operations and never accepts a body or a conversation ID.

Response shape is one line of JSON:

```json
{"status":"queued","conversationId":"existing-context"}
```

Allowed statuses are `queued`, `duplicate`, `busy`, `missing`, `denied`, and
`unavailable`. Only `queued` and `duplicate` constitute a successful
notification claim. All other statuses leave durable mail pending.

## Queue guarantee

For an authorized binding, the bridge invokes only
`globalThis.__lettaMailboxWakeExisting` with its locally resolved `agentId`,
`conversationId`, and opaque key. The patched native function enqueues a fixed
notice as `task_notification` and reports `queued` only after observing the
new item in the real QueueRuntime item list. The mailbox body is never sent to
the queue or model context. It neither guesses a recent context nor creates a
conversation; missing runtime, busy runtime, or any exception fails closed.
