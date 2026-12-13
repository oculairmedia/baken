# mailbox.claim v1

Claims an inbox item for a conversation the mailbox agent owns. Params: `agentId`, `handlingConversationId`, `msgId`, `fromAgentId`. Returns `{"claimed": true}`, or `mailbox item not found or already claimed`.

Every mailbox route needs an authenticated caller whose agent scope covers `agentId`.
The complete mailbox contract is in [mailbox v1](../mailbox/mailbox-v1.md).
The paired fixture below is executable against the real router.
