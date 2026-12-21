# node.profiles.bound v1

An authenticated Iroh `admin_rpc` read of this node's local model profile bindings.
The server advertises `node.profiles.bound` in the connection's feature capabilities
when the handler is installed. This is not a grant. Do not call it without the
advertisement. An absent feature keeps the legacy “Binding unknown” choice and
move revalidation. A rejected or malformed advertised read stops assignment.

- Request: `{}` only. No agent, endpoint, path, credential or other parameter is accepted.
- Authorization: paired, authenticated, unrestricted `admin.full` on the same endpoint
  before and after the read. Agent- and conversation-scoped grants are insufficient.
- Result: `{"profiles":[{"id":"default","display_name":"Default","bound":true}]}`.
  See [examples](profiles-v1.json). Unique ascending bare ids matching
  `[a-z0-9][a-z0-9._-]{0,63}` only. An empty array means no eligible bindings.
  `display_name` is the catalog label, falling back to the id when absent or unsafe.
  `bound` is always true: only confirmed bindings on this host are included.
  Never include provider handles, settings, URLs, credentials, files or diagnostics.
- Source: the current core's startup model-profile keys (runtime-host-v1 RH-11)
  intersected with the core runtime's RH-9 `profile/<id>` handles. Not the public
  `node.info.models` catalog. No reads from other nodes, writes, reloads or probes.
  A binding is not evidence of working credentials, provider availability or a
  successful move. The destination's prepare check remains authoritative.
- Errors: `forbidden` at the transport gate, `permission_denied` for an insufficient
  or lost pairing, `invalid_params` for extra fields, `core_off` for no running core
  or replacement during the read, `bindings_unavailable` for no known startup snapshot.
