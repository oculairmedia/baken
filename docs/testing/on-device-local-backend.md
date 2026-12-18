# On-device App Server: model ids and test-agent cleanup

The Local runtime runs letta-code's App Server inside the app (`files/embedded-lettacode/`). Its
agents, conversations and agent memory live in `files/embedded-lettacode/local-backend/`, which an
in-place APK update preserves. Uninstall/reinstall can remove app-private data;
backup/restore policy may restore it. Do not treat uninstall as a safe way to keep
local agent history.

## Model ids (letta-mobile-by4vm.121.1)

Agents on the device use `lmstudio/<model>` handles on the runtime's `lc-lmstudio` provider.
letta-code 0.34.14 resolves such a handle by discovery: it strips the leading `lmstudio/` once
(`google/gemma-3n-E2B-it-litert-lm` keeps its slash) and looks that id up in what the endpoint
lists at `GET <base>/api/v0/models`, else `GET <base>/v1/models`. A `models[]` array in
`providers/auth.json` is not read for lmstudio. So every endpoint behind `lc-lmstudio` must list
`lettaCodeLookupId(handle)` (`EmbeddedLettaCodeModelSelection.kt`):

- the on-device bridge (`OnDeviceOpenAiBridge`) serves exactly that id;
- a model server named in Settings must list the "Model server model" id (minus `lmstudio/`);
- `LocalAppServerDeviceSmokeTest`'s `FakeOpenAiServer` and the CI `embedded-runtime-node18` fake
  (`scripts/embedded-runtime/fake-llm.cjs`) advertise ids the same way, with a slash in the model
  id, so a change on either side fails a test instead of a phone (`Unknown model … for provider
  "lmstudio"`).

## Smoke-test agents (letta-mobile-by4vm.121.2)

`LocalAppServerDeviceSmokeTest` names its agents `device-smoke-<millis>`. After the turn (pass or
fail) it deletes every `device-smoke-*` agent through `agent_delete` (which also removes their
conversations) and fails if `agent_list` still returns one.

Agents left by runs before that change stay in the store and are listed in the app. Remove them
once with [`scripts/dev/device-clean-local-backend.sh`](../../scripts/dev/device-clean-local-backend.sh):

```bash
adb shell am force-stop com.letta.mobile.dev        # the script refuses while the app runs
scripts/dev/device-clean-local-backend.sh            # dry run: lists what would be removed
scripts/dev/device-clean-local-backend.sh --yes      # deletes
```

It removes `local-backend/{agents,app-agents,conversations,memfs,model-cache}` (all local agents
and their history; `app-agents/` and `model-cache/` are dead pre-W5 directories, no model weights). It keeps the downloaded models (`files/embedded-lettacode/models/`), the runtime,
`providers/` and `ws-token` (rewritten on the next dial) and all other app data. `--serial` /
`ANDROID_SERIAL` pick the device, `--package` / `PKG` the application id.

## W7 sign-off hooks (debug builds only; letta-mobile-by4vm.110.7.1 / .2 / .3)

Neither hook exists in a release build (`BuildConfig.DEBUG` gates both; `OnDeviceRuntimeDebugHooksIsolationTest` pins it).

- **Stop the runtime** (checklist item `forceRestart -> gaveUp`): Settings > Developer > "Stop runtime (restart app
  to recover)" calls `LocalAppServerHost.stopByUser`. The single-launch host gives up and the Local runtime card reads
  "On-device runtime stopped. Restart the app."; only a new app process runs node again.
- **Compat trace** (checklist item `compat trace`): `adb shell run-as com.letta.mobile.dev touch
  files/embedded-lettacode/compat-trace`, then restart the app. The launch adds `LETTA_COMPAT_TRACE=1`, so
  `node18-compat.cjs` logs `[node18-compat] hit <shim>` lines; read them with
  `adb shell run-as com.letta.mobile.dev cat files/embedded-lettacode/runtime-lifecycle.log`. Delete the file and
  restart to turn it off.
- **Transcript on disk**: `LocalAppServerDeviceSmokeTest` reads the conversation back through the lease and asserts
  the user message and assistant reply, then asserts `local-backend/conversations/*/messages.jsonl` holds both. Run
  by hand on a device (the command in its KDoc); it runs nowhere in CI.
