**Kotlin/Wasm bundle audit — letta-mobile-qeoad**

Pinned source: `ea40a5f6a5d5f45e5deaa977f79c753d2c2ebaaa`, branch `letta/bundle-audit`. Owner: Emmanuel. Measurements: 2026-10-30/31, America/Toronto. Report only; no product changes proposed here have been implemented.

The growing part is reachable Kotlin feature code and its generated serializers/type metadata in one eagerly downloaded module. The pinned Skiko runtime is a large fixed floor. The optimizer removes dead code, but wiring a new screen, protocol graph, or shared composition makes more code reachable. Source line count is consequently a poor predictor of compressed bytes. The measured two-week increase is **388,740 gzip bytes (5.09%)**. There is no size plateau while new reachable features keep entering the initial module; the wins below recover headroom but do not change that growth mechanism.

The downloaded CI artifact, recompressed with the budget script, measures **8,019,515 gzip bytes**, leaving **485 bytes** under the 8,020,000 ceiling. The fresh local production build measures **8,020,105**, or **105 bytes over**. Its 64 differing string imports become identical to CI after normalizing the checkout path. The import section is 715 raw bytes larger locally; globals differ by 7 bytes and code by −3 bytes. Treat sub-kilobyte headroom as fragile.

The budget was introduced at 7,900,000 bytes and subsequently raised **four times**, in five budget-changing commits total. Its recorded starting measurement was 7,672,607 bytes. Since then CI has grown **346,908 bytes (4.52%)** while the ceiling rose only 120,000 bytes. That consumed 226,908 bytes of the original 227,393-byte headroom. The notes’ “about 3%” margin no longer describes the current budget.

**Measured production footprint.** Gzip is level 9, fixed mtime, separately compressed per file as the budget script specifies.

| Root Wasm component | Raw bytes | Gzip bytes |
|---|---:|---:|
| Kotlin application, local | 17,866,911 | 4,695,427 |
| Skiko 0.150.1 | 8,640,316 | 3,324,678 |
| **Budget group total, local** | **26,507,227** | **8,020,105** |

Skiko accounts for 41.45% of the group’s compressed bytes. Iroh, Rive and the mascot have separate groups; changing them does not recover Kotlin/Skiko headroom.

**Method and reproducibility.** CI’s command in [android.yml](/opt/stacks/letta-mobile/.letta/worktrees/bundle-audit/.github/workflows/android.yml:777) combines `:web:wasmJsBrowserDistribution :web:wasmJsBrowserTest` with the compiler heap argument below. This audit runs the production distribution task, without linking/running the browser-test executable:

```bash
./gradlew :web:wasmJsBrowserDistribution \
  "-Pkotlin.daemon.jvmargs=-Xmx8g -XX:MaxMetaspaceSize=1024m -Dfile.encoding=UTF-8"
python3 ../scripts/ci/web-bundle-budget.py web/build/dist/wasmJs/productionExecutable
```

Gradle 9.6.1, Kotlin 2.4.10, Binaryen 125; JDK 26 launcher/JDK 21 daemon; Python 3.11.17 with zlib 1.2.13 for every recompression. Gradle and installed tooling/cache writes are isolated under `/tmp/qeoad`; the main build uses the designated worktree. Historical checkouts are detached `/tmp` worktrees. Every Gradle invocation checks for existing wrappers first and waits; unrelated jobs were never terminated. Subsequent audit builds retain a 4 GiB Gradle heap and 8 GiB compiler heap, with a short compiler idle timeout and faster ZGC uncommit to fit the host’s 8 GiB build-memory throttle. Historical build-cache reuse is disabled to avoid stale absolute source paths.

Binaryen was rerun with the production optimization sequence plus debug names and a symbol map. **Every non-custom section is byte-identical** to the original optimized local artifact; debug names are used only for attribution. Bytecode Alliance `wasm-tools 1.263.0 dump` independently verified all **39,522** function-body offsets and sizes. WABT 1.0.39 handles Skiko but cannot fully decode this Kotlin WasmGC dialect. Figures below are exact raw body lengths, excluding length prefixes, types, globals and strings. They are neither additive gzip estimates nor dominator/retained-size claims.

**Five historical points.** Four commits were rebuilt from source with the production task; the additional Oct30 point uses the retained production CI artifact, recompressed with the same official budget checker. The pinned commit also has a downloaded CI control. This fulfills five distinct measured commits without starting another heavy build while another worktree occupies Gradle. The queued Oct29 rebuild was canceled before it started, and its unused temporary checkout was removed.

Sizes are as built; private source-location strings vary with checkout paths. Current budget-group definitions are used throughout. The old Oct17 Iroh asset exceeds today’s separate Iroh ceiling; that expected historical overall-check failure does not invalidate the Kotlin/Skiko measurement. The current local Kotlin/Skiko check itself is 105 bytes over budget, as reported above.

| Date | Commit | Provenance | Kotlin + Skiko gzip bytes | Change from previous point |
|---|---|---|---:|---:|
| 2026-10-17 | `e823d3b57` | Source rebuild | 7,631,365 | — |
| 2026-10-23 | `fdf8fe4f0` | Source rebuild | 7,920,927 | +289,562 |
| 2026-10-25 | `6c9759099` | Source rebuild | 7,982,861 | +61,934 |
| 2026-10-30 | `d9083f50d` | CI production artifact | 8,017,250 | +34,389 |
| 2026-10-30 | `ea40a5f6a` | Source rebuild | 8,020,105 | +2,855 |

The last mixed-provenance delta includes the measured 590-byte local/CI difference. Comparing the two downloaded CI binaries directly gives **8,017,250 → 8,019,515 = +2,265 bytes** for the final interval. Do not read mixed-checkout deltas as exact isolated feature costs. [Oct30 artifact run](https://github.com/oculairmedia/letta-mobile/actions/runs/41099091730).

Across the Oct17/current endpoints, function bodies grow **947,647 raw bytes**: **490,555 in shared UI** and **316,284 in shared data**, together **85.1%** of body growth. Web bindings add 28,001 bytes. Generated serializer bodies account for only 30,266 bytes of this increase, with serializer classes rising 451 → 470. Imported literal data grows another 222,196 encoded bytes. These are raw attributions, not additive gzip deltas.

| Large growing application package | Raw body increase, Oct17 → current |
|---|---:|
| `com.letta.mobile.ui.shell` | 102,434 |
| `com.letta.mobile.ui.pairing` | 93,013 |
| `com.letta.mobile.ui.chat` | 79,328 |
| `com.letta.mobile.ui.context` | 71,938 |
| `com.letta.mobile.ui.modelcontrol` | 57,068 |
| `com.letta.mobile.data.chat.tools` | 44,336 |
| `com.letta.mobile.data.chat.conversations` | 41,599 |

**Merge evidence from CI.** These are parent-to-merge comparisons from the same budget checker. Logs round to 0.1 KiB, so deltas have roughly ±103-byte rounding uncertainty; they are distinct from the exact local rebuild table.

| Merge | Approximate gzip increase | Newly reachable area |
|---|---:|---|
| [#2158](https://github.com/oculairmedia/letta-mobile/pull/2158) | 71,885 | Context meter, eager breakdown and agent card on web |
| [#2155](https://github.com/oculairmedia/letta-mobile/pull/2155) | 50,586 | Conversation owner, sidebar, branching and slash commands |
| [#2226](https://github.com/oculairmedia/letta-mobile/pull/2226) | 14,950 | Native canvas/text viewer registration and handoff |
| [#2285](https://github.com/oculairmedia/letta-mobile/pull/2285) | 11,162 | Recent-first conversation listing, shared list/search UI |
| [#2172](https://github.com/oculairmedia/letta-mobile/pull/2172) | 10,547 | Shared model picker and context card |
| [#2260](https://github.com/oculairmedia/letta-mobile/pull/2260) | 7,168 | Monitor parsing/projection and watcher rows |
| [#2191](https://github.com/oculairmedia/letta-mobile/pull/2191) | 6,144 | Tool-preview presenters and detail panes |
| [#2200](https://github.com/oculairmedia/letta-mobile/pull/2200) | 3,174 | Task/agent/skill/todo/plan presenters |

Browser pairing #2188 separately recorded about +50 KiB versus its measured main control; its immediate parent has no completed budget table, so this is not an isolated parent-to-merge number. Conversely #2185’s shared-pairing refactor measured ~0 bytes before the browser mounted that composition, and #2229’s CRDT editor wiring measured only ~102 bytes. Reachability, reuse and generated code explain these differences better than source-line counts.

**Largest optimized Kotlin function bodies.** Full symbol names, indices and all functions are retained in [functions.tsv](/tmp/qeoad/evidence/current/functions.tsv). Escaped spaces below are rendered normally.

| Rank | Function (optimized symbol) | Raw bytes |
|---:|---|---:|
| 1 | `androidx.compose.material3.internal.getString` | 317,671 |
| 2 | `_initializeModule` | 139,949 |
| 3 | `androidx.compose.ui.platform.UnicodePropertyLookup$Companion$fallbackFonts$delegate$lambda.invoke_23063` | 41,500 |
| 4 | `com.letta.mobile.data.timeline.reduceProductionMutation$ref.invoke_62744` | 28,088 |
| 5 | `io.ak1.drawbox.presentation.viewmodel.DrawBoxController.onIntent` | 26,574 |
| 6 | `kotlinx.serialization.internal.constructSerializerForGivenTypeArgs` | 26,033 |
| 7 | `com.letta.mobile.web.LettaWebApp` | 25,764 |
| 8 | `androidx.compose.foundation.text.getString` | 25,350 |
| 9 | `io.github.linreal.cascade.editor.ui.CascadeEditor` | 22,894 |
| 10 | `com.letta.mobile.ui.canvas.<init properties CanvasFormattingBar.kt>` | 20,327 |
| 11 | `org.jetbrains.compose.resources.plural.<init properties CLDRPluralRuleLists.kt>` | 16,623 |
| 12 | `com.letta.mobile.data.canvas.CanvasOpProjector.project` | 14,316 |
| 13 | `io.ak1.drawbox.presentation.viewmodel.DrawBoxController.exportSvg` | 12,935 |
| 14 | `androidx.compose.material3.internal.CommonDecorationBox` | 12,861 |
| 15 | `com.letta.mobile.ui.chat.session.TimelineChatSessionPort$presented$slambda.invoke_69826` | 12,835 |
| 16 | `com.letta.mobile.ui.canvas.plugin.pluginIcon` | 12,425 |
| 17 | `io.ak1.drawbox.DrawBox` | 12,323 |
| 18 | `io.ak1.drawbox.renderElementContent` | 11,634 |
| 19 | `androidx.compose.foundation.text.CoreTextField` | 11,315 |
| 20 | `io.github.linreal.cascade.editor.ui.renderers.TextBlockField` | 10,763 |
| 21 | `androidx.compose.animation.AnimatedEnterExitImpl` | 10,447 |
| 22 | `com.letta.mobile.data.canvas.CanvasSceneStateChecks.all` | 10,314 |
| 23 | `io.ak1.drawbox.DrawBox$lambda.invoke_70408` | 10,186 |
| 24 | `com.letta.mobile.ui.context.AgentContextCardHost` | 10,111 |
| 25 | `com.letta.mobile.data.memory.$loadCOROUTINE$.doResume` | 9,915 |
| 26 | `com.letta.mobile.ui.chat.surface.timeline.LegacyTimelineList` | 9,874 |
| 27 | `com.letta.mobile.ui.chat.surface.DockedChatPanel$lambda.invoke_97337` | 9,499 |
| 28 | `kotlin.text.regex.<get-entries>` | 9,415 |
| 29 | `com.letta.mobile.data.transport.appserver.toLettaMessages` | 9,112 |
| 30 | `com.letta.mobile.ui.canvas.CanvasNoteCard` | 8,996 |
| 31 | `com.letta.mobile.ui.mascot.MascotClock$slambda$lambda.invoke_106624` | 8,925 |
| 32 | `androidx.compose.ui.window.ComposeViewport$lambda.invoke_23234` | 8,898 |
| 33 | `io.github.linreal.cascade.editor.ui.CascadeEditor$lambda.invoke_73262` | 8,772 |
| 34 | `com.letta.mobile.ui.canvas.plugin.PluginBadge` | 8,577 |
| 35 | `com.letta.mobile.ui.chat.surface.ChatSurface` | 8,531 |
| 36 | `com.letta.mobile.ui.markdown.SharedMarkdownText` | 8,125 |
| 37 | `com.letta.mobile.ui.canvas.CanvasWorkspaceBoard` | 8,036 |
| 38 | `com.letta.mobile.ui.canvas.CanvasPropertyControl` | 8,025 |
| 39 | `androidx.compose.foundation.text.BasicTextField_31319` | 7,823 |
| 40 | `androidx.compose.foundation.lazy.grid.rememberLazyGridMeasurePolicy$lambda.invoke_29443` | 7,720 |

**Largest package/module groups.** Prefix attribution is exclusive for function bodies; generated serializer methods are already included in these groups.

| Group | Functions | Raw body bytes |
|---|---:|---:|
| Letta sharedUI | 8,452 | 3,598,218 |
| Letta sharedLogic data | 9,301 | 2,424,613 |
| Compose material3 | 1,158 | 922,562 |
| Compose foundation | 3,683 | 889,615 |
| Compose UI | 3,856 | 801,369 |
| io.github third-party | 1,140 | 343,014 |
| Compose runtime | 1,289 | 242,898 |
| Kotlin stdlib/runtime | 1,812 | 233,717 |
| DrawBox | 635 | 219,492 |
| Ktor | 938 | 206,005 |
| Compose animation | 609 | 147,687 |
| Mikepenz Markdown | 270 | 146,647 |

The Kotlin module also contains a **2,714,851-byte import section** and **2,830,976-byte global section**. Its 52,112 imported literal strings occupy 2,665,516 encoded import bytes. Runtime metadata therefore matters alongside function code; these totals include necessary dispatch data, UI strings and diagnostics, not only removable names. The shipped Kotlin and Skiko binaries contain no debug function-name section. Skiko itself has a 6,685,025-byte code section and 1,859,239-byte data section. Its largest internal bodies are 99,638, 69,088 and 59,264 bytes; upstream names are stripped, so finer C++ attribution is unavailable from this artifact. The exported Skia image encoder is 34,435 body bytes. Full Skiko section details and function indices are retained in [skiko-objdump.txt](/tmp/qeoad/evidence/skiko-objdump.txt) and [skiko-sizes.json](/tmp/qeoad/evidence/skiko-sizes.json).

The following checks separate large fixed costs, recent growth, and dead declarations.

- **Serialization:** 470 reachable generated serializer objects, independently counted in Binaryen; 470 serialize and 470 deserialize bodies. All generated methods total **1,711 functions / 815,916 raw bytes**. `kotlinx.serialization` runtime adds **873 functions / 144,213 bytes**. Generated serializers concentrate in model DTOs (264,652 bytes), App Server transport (225,662), generic transport (69,663), runtime contracts (57,214), and canvas (52,990). The largest deserializers are AgentCreateParams (7,665 bytes), Agent (7,345), AgentUpdateParams (6,195), DrawBox SerializableElement (4,633), and ProjectSummary (3,894); RTTI references in their optimized bodies resolve the otherwise anonymous generated symbols. These direct code totals exclude DTO constructors, strings and type metadata. Required serializers cannot be removed simply by deleting dependency declarations.
- **Resources/locales:** the actual distribution has **464 strings + 5 plural resources**, all default locale, in 14 CVR files: **26,877 raw / 10,810 gzip bytes**. Cascade Editor adds four vector drawables: **3,030 raw / 1,338 gzip bytes**. No extra locale files or font files are bundled. Separately, Material 3 1.9.0 compiles **84 locale maps** into code: all 6,132 translation entries are present as 5,165 distinct imported string values (**207,802 encoded import bytes**), and the combined string lookup alone is **317,671 body bytes**. Foundation’s lookup is 25,350 bytes, CLDR plural initialization 16,623, and Unicode fallback-font lookup 41,500. Removing CVR locale folders would not trim these compiled tables. Pruning languages would change localization/accessibility behavior unless equivalent locale loading is retained.
- **Reflection/names:** **18,441 RTTI globals** survive optimization. Direct KClass/KType helpers are only **28 functions / 3,164 bytes**; metadata is the larger issue. At least 3,058 ordinary FQN-shaped string imports account for 219,072 encoded bytes; that pattern excludes many anonymous/local-class names. The audited compiler emits full class names in the baseline; the audited web source sets contain no direct `qualifiedName` use. The compiler-flag experiment below measures the actual removable fraction; the entire global section must not be counted as optional reflection.
- **Ktor:** **938 functions / 206,005 body bytes** overall. The JS engine is 29 functions / 11,251 bytes; WebSocket plugin code is 59 / 12,962. No CIO engine, OkHttp engine, ContentNegotiation plugin or Logging plugin functions survive. `io.ktor.http.cio` contains portable HTTP parsing used by the client and is not evidence of a second engine.
- **Inlining:** compiler source mappings show `CanvasSession.locked` copied into **12 functions / 4,546 mapped bytes**, A2UI capped-loop helpers into **3 / 1,485 bytes**, and generic admin decoding into **5 / 1,392 bytes**, all **before Binaryen**. `Telemetry.measure` has no mapped web instantiations. These spans are not post-optimizer savings. There are **zero** byte-identical optimized function bodies ≥128 bytes with the same signature; this does not rule out near-duplicates or repeated blocks inside a function.
- **Hot rows:** shared UI `commonMain` source has **20 BoxWithConstraints**, **2 explicit SubcomposeLayout**, and **49 CompositionLocalProvider** call sites; `wasmJsMain` adds one provider. There are no direct LazyLayout calls in these source sets. In timeline row files, one BoxWithConstraints is in `UserPromptRow`; two provider sites implement font scale and tool-image placement. The lone LazyColumn there is `FullOutputPane`, an opened detail pane rather than an always-nested timeline row. UserPromptRow and its lambdas total **7,318 body bytes**; WithRowFontScale totals **1,009**. Shared subcomposition/lazy internals total 38,476 bytes across 180 functions and are needed elsewhere; removing one row call will not remove that entire framework. Row instance count affects runtime work, not how many copies are downloaded.
- **Platform/debug leakage:** no linked `HostCanvasTools` or `AppServerSmokeRunner` functions. Telemetry/diagnostic-name matches account for only **14 functions / 2,199 bytes**; broad “strip diagnostics” promises are not supported by this count. The production classpath contains no Android host, desktop host, Room, JNA, UI-test or fixture artifact. Two Android-named functions (612 bytes) are portable `AndroidFlingSpline` math. Two disabled-by-default row composition probes retain three globals each; disabled timeline/render/chat diagnostic flags have no matching globals. This name/source census cannot prove the absence of all diagnostic semantics.

The `:web` dependency tree resolves **81 production Wasm artifacts**, with **zero** duplicate selected versions of a Maven coordinate. The Oct17 and current artifact lists differ only in Skiko Kotlin bindings, **0.144.5 → 0.150.1**. Compose UI/runtime wrapper artifacts are 1.11.0-beta03; the actual AndroidX runtime is 1.11.0. The 7,070-byte JetBrains runtime shim contains only 245 uncompressed IR bytes, versus 5,132,518 IR bytes in AndroidX runtime, so these are not two full runtime implementations. Detailed [dependency tree](/tmp/qeoad/evidence/dependencies.log) and [artifact list](/tmp/qeoad/evidence/dependency-artifacts.json).

**Cheapest wins, in priority order.** Estimates are explicitly marked. None is implemented in product source.

1. **Disable Wasm full KClass names, if library compatibility checks pass: measured 95,766 gzip bytes saved**, 8,020,105 → 7,924,339. The throwaway build changes only `-Xwasm-kclass-fqn=false` on the production link task. Risk: medium; library code using qualified names, especially error/type/serialization paths, needs browser regression coverage. This is a conditional saving, not demonstrated behavioral equivalence. All 470 generated serializers remain linked. The internal qualified-name helper loses its package string, so runtime name behavior changes; confirm library behavior before adopting.
2. **Size-optimize the pinned Skiko runtime:** **measured 35,525 gzip bytes saved**, 3,324,678 → 3,289,153, with Binaryen 125 `--all-features -Oz`. Raw size falls 8,640,316 → 8,481,139. Risk: rendering speed and browser/Skia behavior need validation; this is a size-only experiment. Structural Wasm validation passes and all 1,012 export names/kinds are unchanged; browser correctness, performance and optimizer-emitted feature compatibility remain untested. This saves bytes in a separate file from the Kotlin-name change, so the group’s per-file gzip sums permit additive savings if both variants pass validation.
3. **Disable unused default HTTP body transformers on the private WebSocket-only client:** **estimated 0–6,000 gzip bytes**, not measured; this is a candidate probe with no guaranteed saving. Ktor 3.5’s public `useDefaultTransformers=false` gates both default body conversion and HttpPlainText installation. The gateway’s private client is passed only into the WebSocket connection path. Default-transformer and HttpPlainText functions total 4,131 raw bytes; portable HTTP/CIO parser functions add 18,074. The upper estimate applies the application’s approximate compression ratio to this 22,205-byte direct-code surface. If parser code remains reachable, expect substantially less; if other paths retain both plugins, the saving can be zero. Risk: medium; verify WebSocket handshake, send/receive and failure paths before adopting. [Ktor configuration reference](https://api.ktor.io/3.5.x/ktor-client-core/io.ktor.client/-http-client-config/use-default-transformers.html)
4. **Replace the existing prompt row’s width-only subcomposition with ordinary measurement:** **estimated 500–1,500 gzip bytes**, not measured in this audit. Evidence: the row currently uses BoxWithConstraints only to cap the bubble at 88% of the column; its four optimized bodies total 7,318 bytes. In the related #2316 experiment the author reports a **2,584-byte** reduction replacing a per-run BoxWithConstraints/two locals and adjusting wrappers, while preserving geometry assertions. That exact reduction is an author-reported measurement, not a saving available on this already-pinned main. Risk: validate narrow/wide layout, resizing, copy-button space, menus and accessibility; retain the existing width rule.

The two measured file-level variants combine to **7,888,814 gzip bytes**, with **131,186 bytes of headroom** under today’s ceiling, conditional on their compatibility/performance validation. The Kotlin source-level estimates can overlap the compiler change and must be remeasured rather than added blindly.

Avoided non-wins: standalone code folding produced **4,760,118** application gzip bytes versus 4,695,427, **64,691 bytes worse** with the tested command. Adding merge-similar-functions to the Skiko -Oz experiment was 350 bytes worse than -Oz alone. Extra declared Ktor plugins already removed by DCE and removing external resource files cannot yield the large Kotlin/Skiko savings often assumed.

The measurement process should preserve per-file gzip sizes, compare parent/merge results, and separate Kotlin from the fixed Skiko budget. Those checks save **zero bytes** themselves, but make a future feature’s cost visible before another ceiling change. Do not count deleting required locales, serializers or platform-parity features as a cheap optimization.

Evidence: [pinned CI run](https://github.com/oculairmedia/letta-mobile/actions/runs/41153339419), [#2316 optimization and reported controlled delta](https://github.com/oculairmedia/letta-mobile/commit/17b341f999942368261692a8c368c9f4c8442665), [Binaryen](https://github.com/WebAssembly/binaryen), [wasm-tools](https://github.com/bytecodealliance/wasm-tools). Full logs, inventories, byte-size tables, symbol maps and checks are in `/tmp/qeoad/evidence`; [final verification](/tmp/qeoad/evidence/final-verification.json) records the five commits, unchanged Skiko hashes and cleanup checks. No browser performance/correctness claim is made for throwaway optimizer/compiler variants.

**Completion checks:** five distinct commits measured; three historical source worktrees and the unused queued checkout removed. Git remains clean on `letta/bundle-audit` at the pinned commit. All 38 files of the original production distribution match their baseline hashes after the throwaway experiment. No product source, commits, pushes, PRs, tracker records, devices or deployed services were changed. Measurements are single-build samples; optimizer/compiler variants have structural validation, not browser regression or performance validation.
