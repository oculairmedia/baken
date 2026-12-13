/**
 * lcp-ith — registers the letta-code source-mutation loader.
 *
 * The SDK wrapper passes this file as `node --import file://<this>` so the
 * loader hook installs before letta.js loads. `module.register()` is the
 * Node 20+ supported way to install loader hooks at runtime; it returns
 * immediately and the hook runs in a worker thread isolated from the main
 * application. See letta-code-patch-loader.mjs for the patch itself.
 */
import { register } from "node:module";
import { isMainThread } from "node:worker_threads";
import { realpathSync } from "node:fs";

register("./letta-code-patch-loader.mjs", import.meta.url);

// The loader worker cannot see the queue global in the App Server's JS realm.
if (isMainThread && process.argv[2] === "server" && process.env.LETTA_MAILBOX_WAKE_SOCKET) {
  try {
    if (realpathSync(process.argv[1]) === process.env.LETTA_CLI_PATH_REAL) {
      const { startMailboxWakeSocket } = await import("./mailbox-wake-socket.mjs");
      startMailboxWakeSocket();
    }
  } catch {
    process.stderr.write("[letta-code-patch] mailbox wake socket unavailable\n");
  }
}
