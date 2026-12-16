# mailbox.claim v1

Claim a message for a conversation owned by the recipient. The host requires authenticated admin access, checks agent scope, and fails closed without a store.

Required strings: `agentId` (recipient), `msgId`, `fromAgentId` (original sender), and `handlingConversationId`. The authenticated peer needs `admin.full`, access to the recipient and access to the conversation. The host must independently confirm that the recipient owns that conversation.

Success returns `success: true` with `result: {"claimed":true}`. Repeating the same claim succeeds. A different claimant context, absent item, missing field, unauthorized peer or unknown owner returns `success: false` with an error. See the paired empty-store fixture for the ownership refusal. An older peer returning unknown method or `capability_unavailable` cannot claim; do not fall back to direct chat delivery.

A placement-enabled host checks the recipient's writer after verifying conversation ownership. A refusal reports the holder only while the caller still has access. An unavailable placement check leaves the message unclaimed. The recipient can retry the same message at the current writer.
