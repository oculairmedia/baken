import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";

test("a rejected provider key is terminal at both retry boundaries and has no raw response", () => {
  const path = resolveDeployedLettaBundle();
  assert.ok(path);
  const result = patchLettaCodeSourceResultForTest(readFileSync(path, "utf8"));
  assert.ok(result.appliedIds.includes("providerLoginFailure"));
  const functions = ["__lcpRejectedLogin", "isRetryableLocalProviderError", "normalizeLocalProviderError", "shouldRetryPostStreamRunError"];
  const code = functions.map(name => {
    const start = result.source.indexOf(`function ${name}(`);
    assert.ok(start >= 0);
    return result.source.slice(start, result.source.indexOf("\n}", start) + 2);
  }).join("\n");
  const load = new Function("statusCode", "localProviderErrorDetail", `${code}\nreturn {${functions.join(",")}}`);
  const api = load((error: Error) => undefined, (error: Error) => error.message);
  const failure = new Error('401 {"type":"authentication_error","message":"invalid x-api-key","request_id":"private"}');
  assert.equal(api.isRetryableLocalProviderError(failure), false);
  assert.equal(api.shouldRetryPostStreamRunError({ retryable: true, detail: failure.message }), false);
  assert.equal(api.shouldRetryPostStreamRunError({ retryable: true, detail: "overloaded" }), true);
  const normalized = api.normalizeLocalProviderError(failure);
  assert.equal(normalized.retryable, false);
  assert.equal(normalized.message, "authentication_error");
  assert.doesNotMatch(JSON.stringify(normalized), /private/);
});
