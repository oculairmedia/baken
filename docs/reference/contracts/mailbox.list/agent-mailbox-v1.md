# mailbox.list v1

Lists one folder of an agent's mailbox, newest first. Params: `agentId`, `folder` (`inbox`, `sent` or `awaiting`), optional `beforeSeq` and `limit` (1 to 100, default 100). Returns `{"items": [MailItem]}`.

Every mailbox route needs an authenticated caller whose agent scope covers `agentId`.
The complete mailbox contract is in [mailbox v1](../mailbox/mailbox-v1.md).
The paired fixture below is executable against the real router.
