# mailbox.read v1

Read a message by sender and message identity. The host requires authenticated admin access, checks agent scope, and fails closed without a store.

Required strings: `agentId` (requesting participant), `msgId` and `fromAgentId` (original sender). The authenticated peer needs `admin.full` and access to the requesting agent. Only a sender or recipient can read the item.

Success returns `success: true` with a single `result` object containing integers `seq` and `ts` (epoch milliseconds), strings `msgId`, `threadId`, `fromAgentId`, `toAgentId`, `body`, `state`, and optional strings `originConversationId`, `handlingConversationId`, `replyTo`. Reading does not claim the item or change its state. Missing parameters and denied access return `success: false` with an error. An unrelated participant gets the same missing-item response as the paired empty-store fixture. Older hosts returning unknown method or `capability_unavailable` cannot serve reads; do not substitute chat history.
