import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { patchLettaCodeSourceResultForTest } from "../letta-code-patch-loader.mjs";
import { resolveDeployedLettaBundle } from "./bundle-fixtures.ts";

const path = resolveDeployedLettaBundle();
assert.ok(path);
const raw = readFileSync(path, "utf8");
const result = patchLettaCodeSourceResultForTest(raw);

test("a rejected provider key is terminal at both retry boundaries and has no raw response", () => {
  assert.ok(result.appliedIds.includes("providerLoginFailure"));
  const functions = ["__lcpRejectedLogin", "isRetryableLocalProviderError", "normalizeLocalProviderError", "shouldRetryPostStreamRunError"];
  const code = functions.map(name => {
    const start = result.source.indexOf(`function ${name}(`);
    assert.ok(start >= 0);
    return result.source.slice(start, result.source.indexOf("\n}", start) + 2);
  }).join("\n");
  const load = new Function("statusCode", "localProviderErrorDetail", `${code}\nreturn {${functions.join(",")}}`);
  const api = load((error: {status?: number}) => error.status, (error: Error) => error.message);
  for (const status of [403, 429, 503]) {
    const detail = '401 unauthorized {"error":{"type":"authentication_error"}}';
    assert.equal(api.shouldRetryPostStreamRunError({ status, detail, retryable: true }), true);
  }
  for (const detail of ["<html>401 unauthorized</html>", '{"error":{"message":"invalid api key"}}', "503 invalid api key"]) {
    assert.equal(api.shouldRetryPostStreamRunError({ detail, retryable: true }), true);
  }
  for (const detail of ['{"error":{"type":"authentication_error"}}', '{"error":{"code":"invalid_api_key"}}']) {
    assert.equal(api.shouldRetryPostStreamRunError({ detail, retryable: true }), false);
  }
  const failure = new Error('401 {"type":"authentication_error","message":"invalid x-api-key","request_id":"private"}');
  assert.equal(api.isRetryableLocalProviderError(failure), false);
  assert.equal(api.shouldRetryPostStreamRunError({ retryable: true, detail: failure.message }), false);
  assert.equal(api.shouldRetryPostStreamRunError({ retryable: true, detail: "overloaded" }), true);
  const normalized = api.normalizeLocalProviderError(failure);
  assert.equal(normalized.retryable, false);
  assert.equal(normalized.message, "authentication_error");
  assert.doesNotMatch(JSON.stringify(normalized), /private/);
});

test("401 wins over a retry flag; ordinary terminal 401s stay terminal", () => {
  const classify = (source: string) => {
    const start = source.indexOf("function isRetryableLocalProviderError(");
    const end = source.indexOf("\n}", start);
    return new Function("error", `
      ${source.includes("function __lcpRejectedLogin(") ? source.slice(source.indexOf("function __lcpRejectedLogin("), start) : ""}
      const isContextWindowOverflowError = () => false, isQuotaLimitErrorDetail = () => false;
      const isLocalProviderOverflow = () => false, isNonRetryableProviderErrorDetail = () => false;
      const statusCode = e => e.status, localProviderErrorDetail = e => e.message;
      class PiProviderError extends Error {}
      const isRecord = () => true, isRecord2 = isRecord, hasRetryableLocalProviderDetail = () => false;
      const shouldRetryPreStreamTransientError = ({status}) => status >= 500;
      ${source.slice(start, end + 2)}
      return isRetryableLocalProviderError(error);`);
  };
  const before = classify(raw), after = classify(result.source);
  const refused = {status: 401, message: "Unauthorized"};
  for (const status of [403, 429, 503]) {
    assert.equal(after({ status, message: "401 unauthorized", isRetryable: true }), true);
  }
  assert.equal(before(refused), false);
  assert.equal(after(refused), false);
  assert.equal(before({...refused, isRetryable: true}), true);
  assert.equal(after({...refused, isRetryable: true}), false);
});

test("an expired OAuth access token renews before the provider request", async () => {
  const start = result.source.indexOf("async function refreshStoredOAuthCredential(");
  const end = result.source.indexOf("\n}", result.source.indexOf("async function resolveStoredOAuth("));
  assert.ok(start >= 0 && end > start);
  const resolve = new Function(`const DEFAULT_OAUTH_REFRESH_TIMEOUT_MS = 5000, DEFAULT_OAUTH_MINIMUM_VALIDITY_MS = 0;
    ${result.source.slice(start, end + 2)}; return resolveStoredOAuth;`)();
  const expired = { type: "oauth", expires: 1, access: "expired" };
  const renewed = { type: "oauth", expires: Date.now() + 600000, access: "renewed" };
  let refreshes = 0;
  const credentials = { modify: async (_: string, change: (v: typeof expired) => Promise<unknown>) => change(expired) };
  const oauth = {
    refresh: async () => { refreshes++; return renewed; },
    toAuth: async (v: typeof renewed) => ({ apiKey: v.access }),
  };
  const auth = await resolve(credentials, "example", oauth, expired, new AbortController().signal);
  assert.equal(refreshes, 1);
  assert.deepEqual(auth, { auth: { apiKey: "renewed" }, source: "OAuth" });
});
