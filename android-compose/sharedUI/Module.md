# Module :sharedUI

Compose Multiplatform product pages and reusable UI for Letta. The shell, chat/composer,
canvas and resource pages consume `:sharedLogic` controllers and session ports. Android,
desktop and browser hosts supply platform effects rather than separate product behavior.
Start with shell/page bindings for integration, chat surfaces for conversations, and
components/theme packages for reusable visual structure.

Read each declaration's platform/source-set tags. `commonMain` owns shared composables
and state adapters; Android actuals bind Android UI services. `skikoMain` supplies Skia-side
implementations consumed by JVM/wasmJs where configured, while JVM and wasmJs actuals
remain distinct where host APIs differ. Native mascot/image/shader facilities can have
fallbacks: shared declarations do not promise identical hardware services on every host.

# Package ca.oculair.baken.ui.a11y

Accessibility traversal ordering for the shared shell. Apply the modifier helpers at shell integration points; keep transport events and platform accessibility-service access outside this ordering layer.

# Package ca.oculair.baken.ui.a2ui

Compose rendering of A2UI surfaces and supported widgets. Integrate through renderer actions, local state and link-policy composition locals; backend execution and permission decisions belong to the supplied protocol/action handlers.

# Package ca.oculair.baken.ui.agenteditor

Agent-editor page, identity section and adaptive panes. Supply the editor controller and host bindings to the page; keep identity persistence and backend validation out of pane composition.

# Package ca.oculair.baken.ui.canvas

Interactive canvas layers, gestures, cameras, selection, notes, formatting and synchronization status. Compose CanvasWorkspace around a supplied CanvasSession and asset/image bindings; durable document storage and replication belong to sharedLogic rather than gesture handlers.

# Package ca.oculair.baken.ui.canvas.boards

How a view that shows one board wherever it is placed (the shell's canvas module) opens a stored board by its id. A host that can open boards by id provides a `CanvasBoardSource` through `LocalCanvasBoardSource`; null is a host that cannot, whose such views show only boards already live in `LocalCanvasSessionRegistry`. The source decides the store; it holds no sessions or rendering of its own.

# Package ca.oculair.baken.ui.canvas.mount

The board seat of a conversation's page, the same on every host. `ConversationCanvasFrame` draws the conversation's own board at once and switches to the canvas the host has mounted for it once the window's `ConversationCanvasPicker` (provided through `LocalConversationCanvasPicker`; null is a host without mounts) says so, saving the board on screen first through the workspace's `LocalCanvasBoardSave`. It reports that its page is on screen, and canvas mode (`LocalChatCanvasOnBoard`, provided by the chat surface), to the window's `CanvasModeFocus`, and gives the side menu its view of the picker (`PickerShellCanvasMounts` as `LocalShellCanvasMounts`), so a pick mounts on the conversation on screen: in place in canvas mode, and opened in the host's pane as well in chat mode. `CloseCanvasPaneShownOnBoard` closes a host's pane copy of the board once canvas mode shows it. Resolution, retries and the switch rule live in sharedLogic; this package holds no policy of its own.

# Package ca.oculair.baken.ui.canvas.library

Canvas-library status presented through the shared overlay host. `CanvasLibraryNotice` keeps storage failures visible, offers reload-only retry, and withdraws the notice after recovery. Hosts supply the shared library controller; keep persistence and retry policy in sharedLogic rather than the composable.

# Package ca.oculair.baken.ui.canvas.lifetime

Internal CanvasWorkspace session-load state and retry action. The workspace owns load, registration and sync sequencing; keep the state adapter independent of canvas rendering and persistence.

# Package ca.oculair.baken.ui.canvas.notes

The shared [NotebookNoteEditor](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.canvas.notes/-notebook-note-editor.html) renders an existing note session using the shared page scaffold, Markdown field and explicit save/refresh/discard/persistence-retry actions. Draft, conflict, indeterminate-write and pending-durability status come from sharedLogic; no UI timer or storage policy is introduced. Embedded owners can supply their operation scope so a hidden presentation does not cancel an explicit save; the standalone editor retains its keyed scope. Persistence retry also reconciles interrupted writes. Owners await prepare-close before replacing or removing the document session and retain it on failure; changing presentation can hide the editor. The component compiles for all shared UI targets; only JVM/Android currently has the local JNI store adapter. The opt-in `shell.note` module uses the host's registered note viewer over the same canvas id as `shell.canvas`. Both mounts acquire one retained note session from the window-owned viewer, with independent holds; closing one cannot fork the other. The last clean holder releases the session, dirty drafts remain in the existing quit guard, and every remount refreshes authority before exposing retained content. Desktop inherits the window registry; Android provides its existing trusted local registry at the activity root. No default layout changes, and local ownership is not remote grant authority.

# Package ca.oculair.baken.ui.canvas.references

Read-only nested Markdown previews of a shared bounded notebook reference tree. The root owns initial loading and explicit refresh/cancel controls; branches only paint the immutable snapshot using the shared Markdown renderer. Cycle, depth, size, denial, missing, unavailable and opaque-item placeholders remain visible. Opening passes the same typed document identity back to the trusted host, which must reauthorize before mounting an editor. No editor, storage lookup, grant toggle, timer or per-node coroutine is mounted here. No Android, desktop or browser host exposes this dormant component yet.

# Package ca.oculair.baken.ui.canvas.plugin

Plugin element renderers, fallback cards and live-view host contracts. Extend through PluginElementRenderers and PluginViewHost composition locals; plugin execution, capability enforcement and sandbox setup belong to the runtime/host, not fallback rendering. `ProvideCanvasDocumentViewers` registers native sharedUI document renderers with typed IDs; `CanvasWorkspace` keeps the existing `CanvasSession` mounted and supplies extensions only an immutable `CanvasId`/revision/scene snapshot. Registration is an in-process UI extension point; installed process plugins are not loaded as viewers. The canvas viewer ID is reserved and cannot be replaced or removed. The selector scrolls on compact widths. Initial session loading and synchronization belong to the workspace; switching away from the board waits for its pending drawing edits to persist, and a failed save keeps the board and draft visible. Successful switches dispose board rendering and presence work.

The same `CanvasDocumentViewers` registry accepts neutral `RuntimeObjectView` contributions and exposes their descriptors through `runtimeViews`. These do not enter the canvas selector or require a scene, element frame or session. `PluginElementRenderers` registrations are also evaluated on recomposition and can be removed at runtime. Faulted elements retry a replacement registered renderer; their failure callback stays paired with that implementation.

# Package ca.oculair.baken.ui.canvas.viewer

Internal document viewer surfaces, including the read-only text rendering used by the canvas viewer SPI.

Drawing handoff waits for the session's durable save result. Repeated identical storage failures retain the mounted draft; a successful retry can switch viewers while the historical storage diagnostic remains visible on the board.

# Package ca.oculair.baken.ui.clipboard

JVM clipboard reads for image and file paste. Transfer data comes from the AWT system clipboard while AWT is headful and from the window's Compose clipboard where AWT runs headless (the Linux native image under Tao); what a paste does with the content stays with the composer.

# Package ca.oculair.baken.ui.perf

Desktop performance harness for unattended native runs: frame-interval statistics, the first frame, memory and CPU per phase, written as a perf transcript that CI gates as a ratchet. JVM only; it measures the running app and never changes what it renders.

# Package ca.oculair.baken.ui.plugin

`RuntimeObjectViewHost` binds an existing host-supplied object to a mount in `PluginRegistryState`, resolving trusted implementations from the existing `CanvasDocumentViewers` registry. It checks source/reference, owner availability/consent, object schema and view contract before rendering. Replacement, configuration change, unbind, disable, failure and unregister dispose the old composition and its effects. Content updates keep the binding. Renderers report recoverable failures through their supplied callback; exceptions from arbitrary trusted Compose code are not sandboxed. This is an in-process shared Android/Desktop/WASM hook, with rendered JVM acceptance; no new product route, remote loader, Penpot integration or capability grant is supplied.

# Package ca.oculair.baken.ui.chat

Reusable chat identity, orb/layout and queued-send components. Consume these composables with supplied identity, activity and queue actions; do not add another send queue or agent repository here.

# Package ca.oculair.baken.ui.chat.branch

Branch/name dialogs and message menus. MessageMenuActions and dialog callbacks are the integration seams; menu code must not decide backend branch support independently of supplied capabilities.

# Package ca.oculair.baken.ui.chat.fontscale

Shared chat font zoom for modifier-wheel and pinch. Hosts bind the accumulated scale to their density and preferences. Canvas regions and nested zoom surfaces retain their own gestures.

# Package ca.oculair.baken.ui.chat.media

Inline audio, video and file cards for attachments the agent shares, built from shared pieces: one frame, one transport row (play/pause, scrubber, elapsed and total time, mute), one status line and one open-elsewhere action, over the sharedLogic `MediaPlayer` port. The timeline rows reach it through their single attachment entry point, which keeps images on the existing grid and viewer. Every platform plays through Nucleus media (`NucleusMediaEngine` over `nucleus.media-engine` and `nucleus.media-player`) behind the port, and the video card draws the Nucleus surface: Media3 on Android, Media Foundation, AVFoundation or the system's GStreamer 1.20+ on desktop, an HTML media element on the web. Only inline staging is per platform (`data:` URIs on Android and the web, a temporary file on desktop) and, on desktop Linux without a usable GStreamer, the cards say what to install instead of offering controls. The page provides the coordinator that keeps one item playing and yields to voice mode.

# Package ca.oculair.baken.ui.chat.placement

Focused agent placement and execution picker binding shared by the chat composer and shell.

# Package ca.oculair.baken.ui.chat.presentation

Shared projection of canonical active-turn state into visible chat state, independent of platform hosts and shell chrome.

# Package ca.oculair.baken.ui.chat.provenance

Visual labels for structured inter-agent provenance. Consume the label composables directly with structured provenance; transport decoding and identity inference must stay upstream.

# Package ca.oculair.baken.ui.chat.render

Compose chat geometry, bubble styling, streaming reveal and tool syntax highlighting. Consume the geometry/style helpers and streaming-text adapter directly; durable message reduction and RPC handling stay in sharedLogic.

# Package ca.oculair.baken.ui.chat.subagents

Subagent activity bars, roster/detail panes and dual-conversation views. OpenSubagentConversation, dual-view bindings and the todo-sheet opener connect navigation; discovery and lifecycle authority stay with the supplied subagent/session state.

# Package ca.oculair.baken.ui.chat.tools

The tool presenters the timeline draws steps with, provided per window through LocalToolPresenters: the bundled ones, plus what enabled plugins' manifests contribute when a host wraps its chat in ProvidePluginToolPresenters (ui.shell.pages.plugins). Rows draw a step line's title from here and never name a tool.

# Package ca.oculair.baken.ui.chat.surface

The shared chat/canvas surface in docked, collapsed and full-chat presentations. ChatSurface configuration and host/session bindings are the assembly seams; transport, conversation persistence and native back handling must remain in their owning layers. ChatLane draws the shell's ordered content projection without observing run state. The full page, desktop dock and phone canvas bubble share it; presentation keeps docked input anchored and collapses optional embedded views below the wide breakpoint. The workspace supplies the existing registered renderers, including board/session lifecycle and background-task scope, rather than chat opening its own stores.

# Package ca.oculair.baken.ui.chat.surface.ambient

Ambient chat-panel glow rendering. Consume the glow modifier with supplied activity inputs; this drawing layer must not poll runtime status or assume an AGSL/Skia backend exists everywhere.

# Package ca.oculair.baken.ui.chat.surface.composer

Prompt composer, autocomplete, attachments, model/permission controls and companion affordances. Session actions, composer inputs and platform image-ingress actuals connect the panel; network sends and durable draft policy stay behind the supplied session contracts.

# Package ca.oculair.baken.ui.chat.surface.composer.actionseat

Tracks when a drawn Stop leaves the trailing composer seat or canvas bubble, so a late press cannot activate a replacement control or stop a different reply.

# Package ca.oculair.baken.ui.chat.surface.composer.chatbar

The chat bar's layout: places its parts between the resting line and the expanded bar, and moves them from one to the other.

# Package ca.oculair.baken.ui.chat.surface.recents

Recent-interaction lists for the canvas chat bubble. Bind the list to supplied recent-interaction data and open callbacks; fetching and persistence stay outside the component.

# Package ca.oculair.baken.ui.chat.surface.sendflight

Prompt-to-chat send-flight state, bindings and choreography. Integrate through SendFlightState, source/destination bindings and LocalSendFlight; animation completion must not become the authority for message delivery.

# Package ca.oculair.baken.ui.chat.surface.status

Live run status and retry-line presentation. Consume RunStatusLine with supplied status and retry actions; do not derive a competing runtime lifecycle or retry policy here.

# Package ca.oculair.baken.ui.chat.surface.timeline

Chat timeline, paged/resident lists, viewport behavior and page overlays. Supply timeline/session state, row bindings and deferred-body readers; persistence, paging authority and history reconciliation remain in sharedLogic.

# Package ca.oculair.baken.ui.chat.surface.timeline.opening

Timeline presentation handoff. Bind the captured backend opener and its viewport under the same selection generation. The owner keeps visible rows until the replacement publishes and releases the presentation without retiring the session writer.

# Package ca.oculair.baken.ui.chat.surface.timeline.days

Day labels and the timeline's per-list date cache. Each message timestamp is parsed to a local date once, and day dividers and paged boundaries read the cached dates; formatting only, no time-zone or clock authority beyond the supplied current date.

# Package ca.oculair.baken.ui.chat.surface.timeline.rows

User/assistant, tool-step, approval, reasoning, error and canvas-receipt renderers. Row context and action callbacks connect interactions to the session; rows must not issue independent transport requests or reinterpret approval authority.

# Package ca.oculair.baken.ui.chat.voice

What the chat page's voice mode shares with the rest of the app, kept free of page and theme imports: the voice setup ([VoiceSetupAccess](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.chat.voice/-voice-setup-access/index.html), provided by the shell to the chat and the Settings page), the page's [VoiceModeHandle](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.chat.voice/-voice-mode-handle/index.html) read by the chat bar, the slot for the Voice settings pane, failure wording and test tags. The platform pieces (audio, the recording permission, the HTTP engine) are expect/actual here; the web offers no voice mode. The chat surface builds the controller and the composer draws the button and the status strip.

# Package ca.oculair.baken.ui.components

Reusable list parts, errors, refresh, page headers and pane primitives, and the chat timeline's disclosure and notice lines. Menus are [LettaPopupMenu](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.components/-letta-popup-menu.html) over [LettaMenuItem](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.components.foundation/-letta-menu-item/index.html); chips, pills, spinners and section labels live in `ui.components.foundation`, the disclosure chevron and its controls in `ui.components.disclosure`. Supply content through composable slots and modifiers; business workflows and repository access belong to callers.


# Package ca.oculair.baken.ui.components.attached

Status that rides an edge of the surface it qualifies, the way Astryx attaches status to its input: `LettaAttachedStatusFrame` draws a band on the composer's top edge for a refused attachment or blocked send (dismissible) and for the context-window warning from 90% full (not dismissible), tinted with the status tone's own colour so a warning is the theme's amber and an error a soft red rather than the full error container.

# Package ca.oculair.baken.ui.components.row

The one list row every roster, recents and history list uses. [LettaListRow] owns the row's interaction source, hover, focus and press states, the rounded background ladder, the pointer cursor, muting and the tooltip entry point, so callers describe a row with [LettaListRowSpec] and never re-implement any of it. The tooltip is injected by the host, so this package depends on no host, shell or chat package. `LettaHangingRow` is the hanging-indent item (a leading mark in its own column, every line and action of the item on one left edge after it) with `LettaHangingRowAction` for text actions on that edge; the subagent roster's running cards use it.

# Package ca.oculair.baken.ui.components.line

The plain values the shared line components draw from: a status glyph's tone, the rail a line sits on (a run's header, a run's work step, or inside an open step), a line's label, tags and disclosure, and a pager's steps. Describe a summary, notice, step or divider line with these and draw it with the shared components; never hand-build the row, glyph, chevron or toggle. The package imports nothing of the UI, so any row package can name its values without joining an import cycle.

# Package ca.oculair.baken.ui.components.foundation

The shared building blocks every page uses instead of hand-building its own: LettaIcon and LettaIconButton, LettaSearchField and LettaInlineSearchField, LettaToggleRow and LettaControlRow, LettaPanel and LettaInlineNotice, LettaStatusDot and LettaStatusLabel, the status glyph, LettaColorSwatch, LettaEmptyState, LettaNavChevron, LettaDivider and LettaVerticalDivider, LettaChipTab and LettaChipTabRow, the pill family (LettaPill, LettaTonalPill, LettaOutlinedPill, LettaChip), LettaSpinner and LettaBusyBar, LettaSectionLabel and LettaSectionHeader, the menu row and its LettaMenuItem, and Modifier.lettaClickable with its LettaClickTarget (standalone targets keep the 48 dp minimum; inline lines and dense rows opt out so their height never moves). The package imports only Compose, `ui.icons`, `ui.theme.tokens` and the leaf value packages `ui.theme.pill` and `ui.components.line`, never `ui.theme` or a page, so any page or component package can import it without closing a package cycle; keep it that way. Callers own their state and callbacks; these own size, shape, colour, semantics and touch target.

# Package ca.oculair.baken.ui.components.choice

Shared choice controls: LettaSegmentedControl, a single choice among a few options side by side (a mode such as the theme). Built on the shared foundation and leaf tokens; any page may use it.

# Package ca.oculair.baken.ui.components.copy

The one Copy button, LettaCopyButton: it puts its text on the window's clipboard as plain text (`ui.text`'s writePlainText), then shows the success status glyph and says "Copied" in a polite live region for the shared feedback time (LettaFeedbackMotion in `ui.theme.tokens`). Every copy control with "copied" feedback uses it instead of keeping its own copied state. The package imports only Compose, the shared resources, `ui.components.foundation`, `ui.components.line`, `ui.icons`, `ui.text` and `ui.theme.tokens`, never `ui.theme` or a page, so any page can import it without closing a package cycle.

# Package ca.oculair.baken.ui.components.disclosure

The one disclosure: DisclosureChevron and everything built on it. LettaDisclosureHeader is a header line whose whole width toggles what it discloses (the same line the chat timeline draws its disclosures with), LettaFoldButton and LettaUnfoldButton fold a dock or card down and back, and LettaMenuIndicator is the still mark at the end of a chip or picker button that opens a menu or sheet. Every disclosure clicks the same way: a button with an action label and an open / closed state, by pointer, touch or keyboard, with the segment tick. The package imports only Compose, `ui.icons`, `ui.haptics`, `ui.theme.tokens`, `ui.components.line` and `ui.components.foundation`, so any page, the chat root and the canvas among them, can import it without closing a package cycle.

# Package ca.oculair.baken.ui.components.beam

Modifier.lettaBorderBeam: an animated beam of light travelling around an element's border, the signal that something there is live (a run, a stream, a recording). A LettaBeamSpec sets its colours (LettaBeamDefaults.colors for a theme tone), the outline it follows, and its style (Orbit, OrbitCompact, Sweep, SweepTop) and direction. It draws with a runtime shader on Android 13+ (AGSL) and on desktop and web (Skia SkSL), from one shared source, and with Canvas strokes everywhere else. Each frame only redraws the element; the frame loop stops while the beam is off, off screen or under reduced motion, where the beam stays lit but still. Ported from border-beam-android (MIT, see THIRD_PARTY_LICENSES). The package imports Compose and `ui.theme.tokens`, so any page can use it without closing a package cycle. Shader failures go through a host-installed diagnostics callback.

# Package ca.oculair.baken.ui.components.beam.telemetry

Installs the beam shader failure callback into shared telemetry for each host.

# Package ca.oculair.baken.ui.components.motion

Shared enter and exit motion for surfaces that are not rows. LettaPanelMotion is a panel extending from the control it belongs to (a card rising out of a prompt bar, a tray dropping from a toolbar) and folding back into it, for an AnimatedVisibility: it unfolds from its anchored edge on the emphasized-decelerate curve with a quick fade and a soft spring scale from that edge, and folds back quicker on the emphasized-accelerate curve. rememberPanelSettle is the arrival's afterglow, a 1-to-0 value to brighten a seam by as the panel lands. Under reduced motion nothing moves in space: the panel only fades, briefly, and the afterglow stays at 0. Every animation is finite, so it settles under a paused test clock. The package imports only Compose and `ui.theme.tokens`, so any page or component can use it without closing a package cycle.

# Package ca.oculair.baken.ui.components.field

The border of a text input (the prompt card, a field) in its three looks: a quiet line at rest, a firmer one under the pointer, the primary colour while it or a control inside it holds focus. rememberLettaField tracks the look, Modifier.lettaField wires hover and focus into it, and lettaFieldBorder gives the stroke for a look, easing between looks and switching at once under reduced motion. The package imports only Compose and `ui.theme.tokens`, never `ui.theme` or a page, so any page can import it without closing a package cycle.

# Package ca.oculair.baken.ui.components.gesture

Modifier.swipeAway, the one swipe-to-dismiss: an item a touch user flicks away follows the finger along a SwipeAwaySpec's axis and fades by its share, and let go past its threshold (a fixed distance or a share of the item's length) it slides off the edge or is dismissed where it is, short of it it springs back. Under reduced motion it leaves or returns at once and still dismisses, and every item carries the accessibility dismiss action. Callers pass their own threshold and motion tokens. The package imports only Compose and `ui.theme.tokens`, so any page or host can use it without closing a package cycle. A swipe that reveals an action and stays (the roster row's) is a different gesture and is not built on it.

# Package ca.oculair.baken.ui.components.list

Roster models, sections, row parts and drag/reorder affordances. Extend through roster models, row-content slots and action callbacks; ordering persistence and deletion policy belong to the owner of the list.

# Package ca.oculair.baken.ui.components.picker

Picker models and searchable selection components. Supply picker sections, row models and callbacks; fetching choices and committing domain changes stay with callers.

# Package ca.oculair.baken.ui.components.tabs

Shared tab strip with stable tab identities and display models. Supply tab display models and action callbacks; this strip must not create its own navigation history or tab persistence.

# Package ca.oculair.baken.ui.context

Context cards, usage displays and limit controls. Integrate through AgentContextCardBinding and limit-action callbacks; token accounting and backend limit mutations stay behind sharedLogic contracts.

# Package ca.oculair.baken.ui.dreaming

Dreaming settings/history presentation with host-specific availability hints. DreamingState, DreamingActions and DreamingHostNotes supply behavior and availability; execution scheduling and reflection policy do not belong in the panel.

# Package ca.oculair.baken.ui.haptics

Composition-local access to shared haptics contracts. Hosts provide LocalHaptics with a shared Haptics implementation; hardware access and permission handling stay outside common UI.

# Package ca.oculair.baken.ui.input

Pointer-input plumbing shared by overlays: a layer drawn over other controls (the mascot transport layer, the composer's companion seat) passes the touches it does not answer on to what is under it. No platform input APIs.

# Package ca.oculair.baken.ui.home

Small fleet-activity chart components. Consume FleetBarSpark with supplied samples and colors; collecting fleet events and aggregating history stay upstream.

# Package ca.oculair.baken.ui.host

Pane, overlay and host-container infrastructure with lifecycle/pointer bindings. Provide LettaHost, OverlayHost and InspectorHost and use their container/content seams; LettaMenu is the host's menu container that LettaPopupMenu and every action menu draw in; SystemBackHandler routes the platform's system Back to a surface that folds or steps back (Android only; desktop and web have none); page business logic and native window ownership stay outside generic pane presentation.

# Package ca.oculair.baken.ui.host.purpose

What a modal pane is for (PanePurpose: information, a form, or a question that must be answered), which decides how its container may dismiss it. A leaf the pane contract in ui.host reads; it imports nothing of the app.

# Package ca.oculair.baken.ui.icons

Centralized Lucide icon selection for product components. Consume LettaIcons directly; add shared icon mappings here rather than attaching navigation or backend capability decisions to icon selection.

# Package ca.oculair.baken.ui.image

Image-byte to Compose bitmap decoding contracts and actual implementations. Call [decodeImageBitmap](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.image/decode-image-bitmap.html) through its shared contract and platform actuals; network loading, asset persistence and cache policy belong to the caller.

# Package ca.oculair.baken.ui.markdown

Markdown rendering and streaming document/parser state. [LocalSharedRichMarkdownRenderer](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.markdown/-local-shared-rich-markdown-renderer.html) and [LocalMermaidDiagramRenderer](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.markdown/-local-mermaid-diagram-renderer.html) are optional rendering seams; message persistence, transport parsing and untrusted-code execution do not belong in markdown presentation.

# Package ca.oculair.baken.ui.mascot

Agent avatars/mascots, identity, presence, gaze and seat coordination. Supply [MascotHost](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.mascot/-mascot-host/index.html), registry/transport locals and still-store bindings; native renderer creation and authoritative agent metadata persistence remain host/data responsibilities.

# Package ca.oculair.baken.ui.mascot.frame

Skia frame-pipeline binding for live Rive mascots. [ProvideFrameMascots](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.mascot.frame/-provide-frame-mascots.html) accepts the frame renderer and its host dependencies; native renderer implementation and resource ownership must remain behind [RiveFrameRenderer](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.mascot.frame/-rive-frame-renderer/index.html) rather than enter common avatar components.

# Package ca.oculair.baken.ui.mascot.motion

Short, event-driven mascot reactions that settle without a continuous animation clock.

# Package ca.oculair.baken.ui.mascot.sync

Coordination primitives a shared mascot entry uses with the surfaces that draw it: a single-flight scene load that concurrent surfaces join, and the per-surface handle that writes its gaze world. Internal to the mascot package; no platform APIs.

# Package ca.oculair.baken.ui.memory

Memory page, graph and block editing components. Use the page/controller and content bindings plus graph callbacks; memory persistence and synchronization remain in sharedLogic, not graph gesture state.

# Package ca.oculair.baken.ui.launcher

Desktop launcher integration for attention badges, quicklists, Dock menus and Jump Lists. The host owns a launcher binding for the lifetime of its window.

# Package ca.oculair.baken.ui.modelcontrol

Model/provider pickers, settings and sign-in/connection panes, and the Services page (service credentials the host keeps, with forms built from the host's description of each service). Supply picker models, controller actions and provider forms; authentication, credential persistence and model routing remain outside presentation.

# Package ca.oculair.baken.ui.notify

Per-agent notification preference controls. Provide [AttentionPrefsRepository](https://oculairmedia.github.io/baken/api/sharedLogic/ca.oculair.baken.data.notify/-attention-prefs-repository/index.html) explicitly or through [LocalAttentionPrefs](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.notify/-local-attention-prefs.html); notification permission requests and operating-system delivery do not belong in these preference controls.

The desktop notification port owns authorization, OS delivery and the lifetime of inline reply callbacks.

# Package ca.oculair.baken.ui.pairing

Install/pair, invite, scanner and paired-device components. [PairDeviceBinding](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.pairing/-pair-device-binding/index.html), scan inputs and action callbacks connect host services; invite verification, identity storage and trust decisions stay outside the displayed cards.

# Package ca.oculair.baken.ui.pairing.composition

Builds the install-and-pair card's bindings the same way on every client. A platform implements the pairing ports and [PairingShellPorts](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.pairing.composition/-pairing-shell-ports/index.html) (roster, pending deep link, chat navigation, share target) and calls [installAndPairBindings](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.pairing.composition/install-and-pair-bindings.html); it never constructs the card's flow or bindings itself.

# Package ca.oculair.baken.ui.pairing.journey

The first-open screens and the "wants to join" card, with the approved prototype's words. A platform passes its first-open ports (and its scanner camera) to the gate in front of its app; the workspace shows the join card on every client.

# Package ca.oculair.baken.ui.pairing.browser

Shared browser sign-in composition. Hosts bind their persistent identity, random bytes and join transport; the page renders the QR sign-in and pairing-link fallback.

# Package ca.oculair.baken.ui.providers.icons

Provider-brand renderers and icon lookup. Consume [ProviderIcon](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.providers.icons/-provider-icon.html) and its lookup catalog directly; authentication and provider capability discovery stay outside brand artwork.

# Package ca.oculair.baken.ui.runtime

Composition-local access to host-supplied per-agent defaults. Provide [LocalAgentDefaults](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.runtime/-local-agent-defaults.html) from the host repository graph; this package must not implement a second defaults store or runtime launcher.

# Package ca.oculair.baken.ui.schedules

Agenda, week, month and history views, and the calendar primitives they are built from (CalendarTimeGrid with its now line, CalendarEventBlock, CalendarWeekStrip, CalendarMonthGrid, sized by CalendarDimens) - schedule-agnostic, reusable by any calendar surface. View parameter models, event specs and selection callbacks are the integration seams; cron execution, persistence and backend schedule mutations stay upstream.

# Package ca.oculair.baken.ui.search

Reusable search scaffold, models and anchored/inline wrappers. Supply search models, result sections and selection callbacks to the shared wrappers; backend queries and navigation effects remain caller-owned.

# Package ca.oculair.baken.ui.settings.push

Shared settings rows show background notification availability and let users select a delivery mode and installed distributor.

# Package ca.oculair.baken.ui.settings

Settings sections, search, rows and backend-connection presentation. Desktop can supply an optional read-only Rust core membership section. Extend through [SettingsContribution](https://oculairmedia.github.io/baken/api/sharedLogic/ca.oculair.baken.data.settings/-settings-contribution/index.html) and supplied settings models/actions; secure storage, connection establishment and platform permission effects remain behind those bindings.

# Package ca.oculair.baken.ui.share

Outgoing shares for every client behind one port, `OutgoingShareSheet`: the transcript, an attachment and a pairing invite go through the OS share sheet (`NucleusShareSheet`, over `nucleus.share`: Android's chooser, Windows' Share UI, macOS' picker, the Linux portal, the Web Share API), with a shared contract suite. `LinkShareLauncher` shares links from non-suspending callers and falls back to the clipboard where no sheet can take them. Send only: receiving `ACTION_SEND` stays with the Android host.

# Package ca.oculair.baken.ui.shell

Navigation drawer, page selection and contextual row/undo controls. ObjectVerbMenus renders core.pin descriptors for rows, the rail, Home and projects; workspace hosts supply one PinBinding and never supply pin policy. [ShellPageDeps](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell/-shell-page-deps/index.html), workspace/navigation bindings and drawer actions connect destinations; repository implementations and native shell effects stay outside shared drawer composition.

# Package ca.oculair.baken.ui.shell.conversations

A TimelineConversations owner bound to the shared shell: its list in the navigation drawer with the row actions, the workspace kept in step with its selection, and a port per selected conversation. Hosts provide the session's conversation backend and how a port opens; the owner and the drawer stay shared. The binding waits for pin preferences before bootstrap, supplies pinned agent ids independently of the live owner, and requests first pages for visible pinned agents as well as the focused agent's pages. The current drawer reads only the visible focused agent through because it has no load-more control. A loaded recents window is explicitly partial and never prunes globally absent tabs or remembered selections; only legacy full-fleet results are reported globally authoritative. Complete per-agent page sequences reconcile only that owner's known tabs and last-active memory; unknown and unloaded owners remain untouched. The rail includes pinned agents even outside the recents window.

# Package ca.oculair.baken.ui.shell.execution

The shell's execution picker module (`shell.execution`): where the open agent runs, as an object view the person opens. It draws the `ExecutionPicker` the host provides through `LocalShellExecution` (this device and the constellation's nodes, each with whether it can be used and why not, and two separate actions: run the next turn there, move now); it decides nothing itself. A host without a core node provides none and the module shows as unavailable. It is never fixed chrome. The host binds `LocalExecutionPickers` (the pickers over its core node, null without one); the workspace builds the open agent's picker from it while the agent is open, and the agent menu's "Where it runs" shows the module beside the page (over it on a phone), the module's own close hides it.

# Package ca.oculair.baken.ui.shell.sideview

The person's own show/hide toggle of a side view of the shell (shared notes, where an agent runs) as a checked layout edit over the workspace's layout store: it is kept in the layout history, raises no "layout changed" notice, and tells the person in the window's notice line why a refused toggle did nothing (a full side lane). One implementation serves every such view. The replication indicator's binding lives here too: it subscribes to the open agent's indicator from the host's source and gives the chip its way into the members view.

# Package ca.oculair.baken.ui.shell.placement

Where the open agent runs and whether this device's copy of it is current (replication-v1): one quiet tonal chip, a status dot and words, drawn under the agent's name in the panel and in the workspace header. The host binds `LocalAgentReplicationSource` (null without a core node, as in the browser, which then shows nothing); a wide window's tap shows the members view beside the page.

# Package ca.oculair.baken.ui.shell.header

Shell header, search slot and unified results. Supply [UnifiedSearchSources](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.header/-unified-search-sources/index.html) and search-slot configuration; indexing inputs and navigation effects must come from the owning session/host rather than another repository in the header. An optional conversation-preparation callback turns a nonblank query that includes the Conversations scope into explicit demand loading, so recents-first sessions preserve title matches outside the initial window without a connect-time fleet read. Partial preparation keeps successful matches visible with a warning and retries failed reads with bounded backoff while that query remains open.

# Package ca.oculair.baken.ui.shell.modules

The shell's unit of composition: a slot drawn by its view at whatever size its place gives it. Views are supplied by id and never know where they sit; a slot whose view is missing is shown as unavailable instead of failing the shell. Keep layout decisions (which slots, in which lane) in the layout config rather than in a view. The workspace binds the shell's own views over any added ones: the page, the host's side pane, and a canvas board named by the slot's object.

# Package ca.oculair.baken.ui.shell.nowactive

The now-active conversation indicator. Supply [NowActiveBarState](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.nowactive/-now-active-bar-state/index.html) and [NowActiveBarActions](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.nowactive/-now-active-bar-actions/index.html) directly; active-run authority and conversation selection policy stay outside the indicator.

# Package ca.oculair.baken.ui.shell.pages

Bindings between page controllers and shell destinations. Supply the session repository graph and host actions to the dependency/controller binding helpers; repositories and platform implementations must not be recreated inside page composition.

# Package ca.oculair.baken.ui.shell.pages.agents

The agents library page. Supply agent page state and actions to [AgentsPage](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.pages.agents/-agents-page.html); agent fetching, mutation policy and navigation effects stay with the controller/caller.

# Package ca.oculair.baken.ui.shell.pages.channels

The channels page and status/filter parts. Supply channel state and action bindings; channel lifecycle and backend capability decisions must not be invented by filter or status components.

# Package ca.oculair.baken.ui.shell.pages.conversations

Conversation library presentation and its UI model. [ConversationsPageState](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.pages.conversations/-conversations-page-state/index.html) and [ConversationsPageActions](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.pages.conversations/-conversations-page-actions/index.html) are the consumption seam; conversation storage and filtering authority stay with their upstream owner.

# Package ca.oculair.baken.ui.shell.pages.home

Home dashboard and compact/expanded content sections. [HomePage](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.pages.home/-home-page.html) inputs and callbacks bind dashboard sections; fleet collection, backend connection effects and pin persistence remain outside the layout.

The shared page requests fresh backend figures when entered, without repeating on ordinary recomposition. It offers Retry in its error banner and pull-to-refresh on touch hosts; there is no permanent header refresh button. Reconnection refresh belongs to the shared session source.

The page can lead with a greeting (a short line, the Baken mark through [BrandMarkHost](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.pages.home/-brand-mark-host/index.html) and a few agent mascots). Its behaviour is the shared greeting reducer's intents played through each mascot's director; no scripted sequences live here.

# Package ca.oculair.baken.ui.shell.pages.home.cast

The greeting's mascot cast: the placement sim behind its own port (guards, corner attractor, held mascots), and the frame-driven motion that eases each mascot to its spot and stops once settled. Internal to Home.

# Package ca.oculair.baken.ui.shell.pages.memfs

MemFS file browser, editor and history/diff views. Supply MemFS editor/list/history state and actions; file I/O and conflict resolution authority stay in the shared controller/backend layer.

# Package ca.oculair.baken.ui.shell.pages.memory

The Memory destination's block/file-oriented views of an agent. Supply [MemoryWorkspaceBinding](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.pages.memory/-memory-workspace-binding/index.html) and its navigation actions; block/file persistence remains with the bound memory sources.

# Package ca.oculair.baken.ui.shell.pages.plugins

Plugin management, inspection and consent UI. Supply [PluginViewsModel](https://oculairmedia.github.io/baken/api/sharedLogic/ca.oculair.baken.data.plugin.view/-plugin-views-model/index.html) and consent/management actions; loading executable plugins and enforcing granted capabilities remain runtime responsibilities.

# Package ca.oculair.baken.ui.shell.pages.projects

Projects list and detail surfaces driven by controller state. Bind [ProjectsPageController](https://oculairmedia.github.io/baken/api/sharedLogic/ca.oculair.baken.data.projects/-projects-page-controller/index.html) through project actions and optional chat-opening callbacks; project persistence and issue-work support remain backend/controller concerns.

# Package ca.oculair.baken.ui.shell.pages.runs

Run list/detail presentation in the shell. Bind [RunMonitorController](https://oculairmedia.github.io/baken/api/sharedLogic/ca.oculair.baken.data.runs/-run-monitor-controller/index.html) through run-page actions; execution control and run/step retrieval remain controller operations rather than page-local polling.

# Package ca.oculair.baken.ui.shell.pages.schedules

Schedule library and edit panes. Supply schedule state/actions to [SchedulesPage](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.pages.schedules/-schedules-page.html) and its form panes; submission, execution and persistence stay in the shared controller.

# Package ca.oculair.baken.ui.shell.pages.skills

Skills catalog rows and tool detail. Supply skill/tool state and supported actions; installing or mutating backend resources must remain behind controller capability checks.

# Package ca.oculair.baken.ui.shell.pages.templates

Starter-agent template selection. Supply [AgentTemplatesState](https://oculairmedia.github.io/baken/api/sharedLogic/ca.oculair.baken.data.templates/-agent-templates-state/index.html) and [TemplatesPageActions](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.pages.templates/-templates-page-actions/index.html), optionally using [AgentTemplatesController.templatesPageActions(...)](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.pages.templates/templates-page-actions.html); agent creation and template retrieval stay outside rendering.

# Package ca.oculair.baken.ui.shell.pages.vault

Per-agent secrets vault and reveal/edit controls. Supply vault state and actions to AgentVaultPage; secret storage and authorization stay in the bound backend rather than the reveal control.

# Package ca.oculair.baken.ui.shell.pages.workspace

Workspace file viewers/links and working-directory picker. Provide LocalWorkspaceFileOpener and picker/viewer callbacks; native file dialogs, process launching and file contents retrieval stay behind host/shared bindings.

# Package ca.oculair.baken.ui.shell.palette

Command palette, new-conversation picker and quick-query panes. Supply [UnifiedSearchSources](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.header/-unified-search-sources/index.html) and new-conversation/quick-query actions; command execution and conversation creation stay with the supplied handlers.

# Package ca.oculair.baken.ui.shell.rail

Agent rail and expanded library. Supply rail/library models and ShellAgentRailActions; agent discovery and selection persistence stay outside tile and drag presentation.

# Package ca.oculair.baken.ui.shell.scaffold

Page framing and adaptive list/detail structure. Supply [LettaPageScaffold](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.scaffold/-letta-page-scaffold.html) content slots and [ShellListDetail](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.shell.scaffold/-shell-list-detail.html) list/detail callbacks; child business workflows and navigation state must remain caller-owned.

# Package ca.oculair.baken.ui.shell.shortcuts

Shortcut catalog, dispatch and help overlay. Provide ShortcutHub and shell shortcut bindings; native reserved-key policy and command effects remain explicit inputs rather than hidden platform calls in help rendering.

# Package ca.oculair.baken.ui.shell.sidebar

Agent panel/conversation sidebar with rename, archive and options dialogs. Supply sidebar row models and dialog/action callbacks; archive, rename and navigation effects stay in the owning controller/navigator.

# Package ca.oculair.baken.ui.shell.tokens

Sizes and text styles that belong to one shell surface each (the Home fleet table's columns, the header's search trigger, the connection hero's wordmark), named so pages read them instead of writing literals. General spacing, control sizes, shapes and text styles come from the shared theme tokens instead.

# Package ca.oculair.baken.ui.browser

Shared navigation controls and URL validation for embedded browser panes.

# Package ca.oculair.baken.ui.shell.workspace

The workspace mounted by desktop/browser hosts. LettaShellWorkspaceState and LettaShellWorkspaceHost connect product layout to hosts; native windows, backend repositories and transport lifecycles stay outside workspace composition.

# Package ca.oculair.baken.ui.text

Touch text-selection and menu-density adaptation. Provide toolbar/quote-sink bindings and selection locals; clipboard/platform menu effects remain host bindings, while transport or message mutations stay outside selection handling.

# Package ca.oculair.baken.ui.theme

Material theme construction, semantic colors, dimensions, motion and accessibility policy. Desktop and the web wrap their window in HostAppearanceTheme, which draws the host's theme mode (SYSTEM follows the OS) and colour preset through SharedMaterialTheme; the colour presets and their accent contrast boost live here for every client. Integrate through SharedMaterialTheme and accessibility preference/policy locals; platform preference observation belongs to actuals and domain behavior must not depend on color or motion tokens. The package also holds the design-system primitives built only from these tokens (section label and header, the pill family, spinner and busy bar), so every page reaches them through the theme import it already has instead of a new, cyclic edge to ui.components.


# Package ca.oculair.baken.ui.theme.tokens

Leaf design values shared by low-level components and the broader dimension facade. [LettaRowDimens] holds the spacing, icon size and muted opacity that LettaDimens also exposes, so a component can use them without depending on the whole theme package. The space, control, stroke and alpha scales (LettaSpaceTokens, LettaControlTokens, LettaStrokeTokens, LettaAlphaTokens), the CustomColors roles and the reduced-motion preference (LocalLettaReducedMotion) live here for the same reason: ui.components.foundation reads them without importing ui.theme. Named shapes (LettaShapes), text styles (LettaTextStyles), component sizes (LettaComponentDimens) and the panel and status tones (LettaPanelTone, LettaStatusTone) are the names call sites use instead of a literal shape, a typography override or a hand-picked colour.

# Package ca.oculair.baken.ui.theme.tokens.desktop

Desktop-only (JVM) design values for what the desktop host draws itself rather than a shared page: its OS window and title-bar sizes (DesktopWindowTokens), the phone preview's simulated device chrome (PhoneChromeTokens), and the fixed palettes of its developer tools (RiveWorkbenchColors, ShaderLookdevTokens). Desktop call sites read these names instead of literals; the package imports only Compose units and graphics.

# Package ca.oculair.baken.ui.theme.pill

[LettaPillColors](https://oculairmedia.github.io/baken/api/sharedUI/ca.oculair.baken.ui.theme.pill/-letta-pill-colors/index.html), the container / on-container pair a tonal pill draws with. The package imports nothing of the app's, so any page can name it without an import cycle; the pills themselves are LettaTonalPill and its family in ui.components.foundation.

# Package ca.oculair.baken.ui.theme.graph

Tokens for node-link graph views drawn on a Canvas (the memory graph): edge strokes, node rings, label chips, fit padding and the focus/dim emphasis alphas. Read them through GraphDimens from draw passes; colours stay in MaterialTheme and the graph's palette.

# Package ca.oculair.baken.ui.window

Secondary desktop windows (pop-out alerts, developer tools) for shared UI that cannot name the host's window toolkit. A caller describes the window with SecondaryWindowSpec and opens it through LocalSecondaryWindowHost, which the desktop provides; where no host is provided (tests, previews) the local is null and callers draw inside the current window instead.

The desktop work energy effect keeps one system-awake request per work interval.

Shared desktop window helpers define initial v2 placement and frame styling, while the shell binds its own native window.

The JVM phone preview sizes itself from the primary monitor's logical work area. Its native screenshot port returns PNG bytes for the app's uniquely titled window, where window capture is supported.

The desktop workspace binds FileKit dialogs to its native window; the parent handle remains live until selection or cancellation. The macOS application menu outlives the main window's visibility and invokes the current shell's commands, including the same guarded Quit as the tray.

# Package ca.oculair.baken.ui.window.desktop

JVM composition of the desktop window's capabilities and the FileKit actions for plugin installation and transcript export. rememberPresenceTrackedWindow gives the main window as the shell drives it: Nucleus reports minimize and focus but not visibility, so every show and hide goes through the window it returns, and the core node's foreground follows what that window reports.

# Package ca.oculair.baken.ui.share.anchor

The anchor modifier that lets a share button report its position to the desktop window's native share sheet.

# Package ca.oculair.baken.ui.document.workspace

The shared DocumentWorkspace composes the existing note editor and bounded reference preview beneath one LettaPageScaffold. Compact controls and a wide presentation rail switch Note/References over one current document without saving on presentation changes. Explicit note operations use the workspace scope, which survives both presentation and compact/wide layout changes; interrupted navigation writes still use the shared session reconciliation barrier. Preview open actions always use the shared controller and its required trusted opener; absent reference support is explicit. Owners must await controller close before unmounting. This composition has no production host route yet; host authorization, browser storage interoperability and compaction raw-ID correction remain activation prerequisites.

# Package ca.oculair.baken.ui.secrets

The request card and the secure form of the secret-input flow. The shell draws the card itself, outside every agent-editable layout, only while a request is pending. The form's text field holds mask characters only; the value stays in the controller's buffer. `SecureSurfaceEffect` is the platform binding: Android marks the hosting window secure and restores it afterwards, desktop and web guarantee only that the value never reaches field state, the clipboard or the semantics tree.

# Package ca.oculair.baken.ui.chat.commands

Page-lifetime binding of shared host slash-command submission. Hosts supply their current graph and runtime through `SlashCommandBinding`; `rememberSlashCommandSessionPort` retains one command session as the existing composer changes presentation.

# Package ca.oculair.baken.ui.chat.taskslots

Presentation slots for scoped task rows supplied to the shared composer.

# Package ca.oculair.baken.ui.mailbox

Shared mailbox views let people browse their inbox, sent items and messages awaiting replies from any supported shell surface.
