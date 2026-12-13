# mailbox.read v1

Reads one mailbox item. Params: `agentId`, `msgId`, `fromAgentId`. Returns the `MailItem`, or `mailbox item not found`.

Every mailbox route needs an authenticated caller whose agent scope covers `agentId`.
The complete mailbox contract is in [mailbox v1](../mailbox/mailbox-v1.md).
The paired fixture below is executable against the real router.
