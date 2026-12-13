# mailbox.list v1

List a bounded participant folder newest first. The host requires authenticated admin access, checks agent scope, and fails closed without a store.

Required strings: `agentId` and `folder` (`inbox` for received mail, `sent` for outgoing mail, `awaiting` for outgoing mail without a matching reply). Optional integers: `limit` (1–100, default 100) and `beforeSeq` (exclusive). Omit the cursor initially, then pass the last returned sequence for the next page. The peer needs `admin.full` and access to the requested agent.

Success returns `success: true` with `result.items` newest first. Each item contains integer `seq` and `ts` (epoch milliseconds), strings `msgId`, `threadId`, `fromAgentId`, `toAgentId`, `body`, `state`, and optional strings `originConversationId`, `handlingConversationId`, `replyTo`. See the paired fixture for an empty page. Missing fields, invalid folder, malformed cursor, invalid limit and denied access return `success: false` with an error. Unknown method or `capability_unavailable` means listing is unavailable, not an empty mailbox.
