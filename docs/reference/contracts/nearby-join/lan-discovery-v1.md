# Baken nearby join discovery v1

This opt-in DNS-SD hint precedes [nearby join request v1](nearby-join-request-v1.md). It changes neither that exchange nor admin RPCs. Generic Iroh peers do not imply support for join requests.

* Only a pairing-enabled Kotlin wrapper serving `meridian/join-request/1` (`BAKEN_NEARBY_JOIN=1`) advertises `_baken-join._udp.local.` on a private LAN interface explicitly named by the operator (`BAKEN_NEARBY_JOIN_INTERFACE`). No interface means no publication. Instance name is cosmetic. SRV gives the bound Iroh UDP port. TXT `v=1` and `id=<64 lowercase hex Iroh endpoint ID>` are mandatory. Never announce invitations, keys other than the public ID, tokens, relay URLs, names of people or inventories. Enabling this exposes a stable public ID to LAN peers.
* Example: instance `Baken`, SRV port `4501`, A `192.168.1.2`, TXT `v=1` `id=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef`.
* Browse only on user request. Use the resolved private IPv4 address and valid port, not an address supplied in TXT. Ignore malformed or unsupported records. Stop on selection, cancellation or deadline (10 seconds on first open). Older clients and absent publishers retain scan/paste.
* The record is untrusted. Dial the selected ID only; both transport identities, queue, authorized claim, comparison and approval still apply. An unsolicited host can itself claim and approve: require the person on the joining device to confirm the matching code before persisting the host. Discovery alone never changes trust.
