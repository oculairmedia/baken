import { createServer } from "node:net";
import { chmodSync, lstatSync, mkdirSync, readFileSync, rmSync } from "node:fs";
import { dirname, isAbsolute, resolve } from "node:path";
import { timingSafeEqual } from "node:crypto";

export const MAILBOX_WAKE_ENV = Object.freeze({
  socket: "LETTA_MAILBOX_WAKE_SOCKET",
  tokenFile: "LETTA_MAILBOX_WAKE_TOKEN_FILE",
  bindingsFile: "LETTA_MAILBOX_WAKE_BINDINGS_FILE",
});
export const MAX_MAILBOX_WAKE_FRAME_BYTES = 4096;
const MAX_MESSAGE_KEY_BYTES = 256;
const MAX_TOKEN_BYTES = 512;
const ASCII_KEY = /^[\x21-\x7e]{1,256}$/;

function privateFile(path, label, maxBytes) {
  if (!isAbsolute(path)) throw new Error(`${label} path must be absolute`);
  const stat = lstatSync(path);
  if (!stat.isFile() || stat.isSymbolicLink()) throw new Error(`${label} must be a regular file`);
  if (stat.uid !== process.getuid() || (stat.mode & 0o077) !== 0) throw new Error(`${label} must be owner-only`);
  if (stat.size > maxBytes) throw new Error(`${label} is too large`);
  return readFileSync(path, "utf8");
}

function loadConfig(env) {
  const socketPath = env[MAILBOX_WAKE_ENV.socket];
  const tokenPath = env[MAILBOX_WAKE_ENV.tokenFile];
  const bindingsPath = env[MAILBOX_WAKE_ENV.bindingsFile];
  if (!socketPath || !tokenPath || !bindingsPath) return null;
  if (![socketPath, tokenPath, bindingsPath].every(isAbsolute)) throw new Error("mailbox wake paths must be absolute");
  const token = privateFile(tokenPath, "mailbox wake token", MAX_TOKEN_BYTES).trim();
  if (!token || Buffer.byteLength(token) > MAX_TOKEN_BYTES) throw new Error("mailbox wake token is invalid");
  const raw = JSON.parse(privateFile(bindingsPath, "mailbox wake bindings", 64 * 1024));
  if (!raw || Array.isArray(raw) || typeof raw !== "object") throw new Error("mailbox wake bindings must be an object");
  const bindings = new Map();
  for (const [recipient, binding] of Object.entries(raw)) {
    if (!recipient || !binding || typeof binding !== "object" || Array.isArray(binding)) throw new Error("invalid mailbox wake binding");
    const keys = Object.keys(binding);
    if (keys.length !== 2 || !keys.includes("agentId") || !keys.includes("conversationId")) throw new Error("invalid mailbox wake binding fields");
    if (binding.agentId !== recipient || typeof binding.conversationId !== "string" || !binding.conversationId) throw new Error("invalid mailbox wake binding scope");
    bindings.set(recipient, Object.freeze({ agentId: recipient, conversationId: binding.conversationId }));
  }
  return { socketPath: resolve(socketPath), token, bindings };
}

function tokenMatches(expected, candidate) {
  if (typeof candidate !== "string") return false;
  const left = Buffer.from(expected);
  const right = Buffer.from(candidate);
  return left.length === right.length && timingSafeEqual(left, right);
}

function response(status, conversationId) {
  return JSON.stringify({ status, ...(conversationId ? { conversationId } : {}) }) + "\n";
}

function parseRequest(line, config) {
  let request;
  try { request = JSON.parse(line); } catch { return { error: "denied" }; }
  if (!request || Array.isArray(request) || typeof request !== "object") return { error: "denied" };
  const keys = Object.keys(request);
  if (keys.length !== 4 || !["op", "token", "agentId", "messageKey"].every((key) => keys.includes(key))) return { error: "denied" };
  if (request.op !== "mailbox_wake_v1" || !tokenMatches(config.token, request.token)) return { error: "denied" };
  if (typeof request.agentId !== "string" || typeof request.messageKey !== "string") return { error: "denied" };
  if (!ASCII_KEY.test(request.messageKey) || Buffer.byteLength(request.messageKey) > MAX_MESSAGE_KEY_BYTES) return { error: "denied" };
  const binding = config.bindings.get(request.agentId);
  return binding ? { request, binding } : { error: "missing" };
}

export function startMailboxWakeSocket(options = {}) {
  const config = options.config ?? loadConfig(options.env ?? process.env);
  if (!config) return null;
  const wake = options.wake ?? (() => globalThis.__lettaMailboxWakeExisting);
  const parent = dirname(config.socketPath);
  mkdirSync(parent, { recursive: true, mode: 0o700 });
  const parentStat = lstatSync(parent);
  if (!parentStat.isDirectory() || parentStat.uid !== process.getuid() || (parentStat.mode & 0o077) !== 0) throw new Error("mailbox wake socket directory must be private");
  rmSync(config.socketPath, { force: true });
  const server = createServer((socket) => {
    let buffer = Buffer.alloc(0);
    let answered = false;
    const finish = (value) => {
      if (answered) return;
      answered = true;
      socket.end(value);
    };
    socket.on("data", async (chunk) => {
      if (answered) return;
      buffer = Buffer.concat([buffer, chunk]);
      if (buffer.length > MAX_MAILBOX_WAKE_FRAME_BYTES) return finish(response("denied"));
      const newline = buffer.indexOf(0x0a);
      if (newline < 0) return;
      if (newline !== buffer.length - 1) return finish(response("denied"));
      const parsed = parseRequest(buffer.subarray(0, newline).toString("utf8"), config);
      if (parsed.error) return finish(response(parsed.error));
      const handler = wake();
      if (typeof handler !== "function") return finish(response("unavailable"));
      try {
        const result = await handler({
          agentId: parsed.binding.agentId,
          conversationId: parsed.binding.conversationId,
          authorizedAgentId: parsed.binding.agentId,
          authorizedConversationId: parsed.binding.conversationId,
          messageKey: parsed.request.messageKey,
        });
        const status = ["queued", "duplicate", "busy", "missing"].includes(result?.status) ? result.status : "unavailable";
        finish(response(status, parsed.binding.conversationId));
      } catch {
        finish(response("unavailable"));
      }
    });
    socket.on("end", () => { if (!answered) finish(response("denied")); });
    socket.on("error", () => {});
  });
  server.listen({ path: config.socketPath, readableAll: false, writableAll: false });
  chmodSync(config.socketPath, 0o600);
  server.unref();
  const close = server.close.bind(server);
  server.close = (callback) => close(() => {
    rmSync(config.socketPath, { force: true });
    callback?.();
  });
  return server;
}
