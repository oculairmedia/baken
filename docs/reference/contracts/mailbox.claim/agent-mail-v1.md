# mailbox.claim v1

Claim a message for a conversation owned by the recipient. The host requires authenticated admin access, checks agent scope, and fails closed without a store.

Parameters: agentId, msgId, fromAgentId, handlingConversationId. See the paired empty-store fixture for the exact response.
