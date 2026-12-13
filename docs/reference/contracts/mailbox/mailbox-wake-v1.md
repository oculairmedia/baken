# Mailbox notification routing v1

Authenticated agents address a recipient, never a chat. Reject direct chat and lane targeting rather than forwarding private message bodies. Store before notifying. Keep the original thread on reply, not an origin chat destination.

The owner-private socket accepts only mailbox_interactive_v1 (see JSON fixture). Resolve the most recent human send in a verified recipient root. Exclude hidden, archived, autonomous, forked, subagent and lane conversations. Missing evidence means pending, never default chat. The socket returns a scoped destination only; it never queues messages. The wrapper attaches tools, checks the runtime scope and submits the fixed notice via attributed input. Acceptance does not mean read or replied. No mailbox body enters the notice.
