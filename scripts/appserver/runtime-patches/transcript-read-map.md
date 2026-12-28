# Pinned transcript read map

Line references are to `/tmp/lc09498/package/letta.js` (0.94.98), before patching.

| Path | Condition and cost | Existing patch coverage |
| --- | --- | --- |
| Message list (243717, 244223, 244160) | Limited descending requests without `after` use a suffix unless the conversation is fully resident or metadata is missing or needs timestamp repair. A deep/missing `before` or insufficient projected items expands to the head. `applyListOptions` filters/orders/projects the given array, not the file. | `lcp-message-paging` reuses parsed suffix chunks within one request and computes the has-more probe from those projections; proving absence of another item can still reach the head. The suffix reader is request-scoped, not an append-aware history index. |
| Message-list fallback (244253, 244334, 244360, 243162) | If resident messages do not cover context IDs, collect every row, resolve branches, normalize/repair, overlay resident messages, then project before slicing. This does not make history resident. Fully resident or context-covered paths use resident data instead. | Paging does not alter the full-read implementation. |
| Message by ID (243743, 244302, 244275) | On index miss, try suffix for context IDs; if still missing, scan candidate conversations through the same fallback. | Not changed by message paging. |
| Conversation get/list (245679, 243489, 243502, 244717) | Metadata lookup reads `conversation.json`, not the transcript. A changed record evicts the resident window (244417), including the unread-head marker and session/dedupe state. Resident-window LRU also evicts (244404). | No transcript paging here. |
| Turn start (245885, 243662) | Takes a UI snapshot using `listLocalMessages`, which can take the full fallback, then clones messages. Separately, cold resident load (244454, 242593) expands a suffix until its window and live context are covered; legacy format or timestamp repair calls full loader (244442), which retains parsed messages and projected index state until demotion/release. | Dedupe dehydration (`lcp-aioi8-p2`) reduces duplicate object graphs, not the reads or primary retention. |
| Append/validation (244541, 244553, 244971, 242637) | First append following a cold suffix load validates the unread prefix synchronously, parsing all complete rows into an array and resolving the transcript again. A successful validation or history full-read consumes the marker, but a new cold load can rearm it. Actual session append is one JSON line. | Tail paging does not change validation; persisted-message patches act on dedupe state. |
| Compaction (243762, 250309, 250317, 250396) | Full compaction can validate unread head and then read history for the plan; pressure estimates and UI snapshots may request history again. | No paging in these paths. |
| Context count (250508, 243667, 243177) | When invoked with nonempty active IDs, scan every JSONL row for distinct out-of-context message IDs. Keeps IDs, not all parsed rows. | No paging. |
| Search (537585) | Full streaming JSONL scan per selected transcript; retains search records. | No paging. |

The same reconnect can perform cheap record reads and a bounded message page while independent turn code scans the transcript. A large blocking read near reconnect is therefore not evidence that the page itself caused it.
