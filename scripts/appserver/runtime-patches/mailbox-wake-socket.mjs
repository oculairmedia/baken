import { createServer } from "node:net";
import { chmodSync, lstatSync, mkdirSync, readFileSync, rmSync } from "node:fs";
import { dirname, isAbsolute, resolve } from "node:path";
import { timingSafeEqual } from "node:crypto";
import { homedir } from "node:os";
import { readFile } from "node:fs/promises";
import { eligible, interactiveRoots } from './mailbox-interactive.mjs';

export const MAILBOX_WAKE_ENV = Object.freeze({
  socket: "LETTA_MAILBOX_WAKE_SOCKET",
  tokenFile: "LETTA_MAILBOX_WAKE_TOKEN_FILE",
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
  if (!socketPath || !tokenPath) return null;
  if (![socketPath, tokenPath].every(isAbsolute)) throw new Error("mailbox wake paths must be absolute");
  const token = privateFile(tokenPath, "mailbox wake token", MAX_TOKEN_BYTES).trim();
  if (!token || Buffer.byteLength(token) > MAX_TOKEN_BYTES) throw new Error("mailbox wake token is invalid");
  const conversations = env.LETTA_MAILBOX_CONVERSATIONS_DIR ?? resolve(homedir(), '.letta/lc-local-backend/conversations');
  if (!isAbsolute(conversations)) throw new Error('conversation directory must be absolute');
  return { socketPath: resolve(socketPath), token, conversations };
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

async function parseRequest(line, config) {
  let request;
  try { request = JSON.parse(line); } catch { return { error: "denied" }; }
  if (!request || Array.isArray(request) || typeof request !== "object") return { error: "denied" };
  const keys = Object.keys(request);
  if (keys.length !== 4 || !["op", "token", "agentId", "messageKey"].every((key) => keys.includes(key))) return { error: "denied" };
  if (request.op !== "mailbox_interactive_v1" || !tokenMatches(config.token, request.token)) return { error: "denied" };
  if (typeof request.agentId !== "string" || typeof request.messageKey !== "string") return { error: "denied" };
  if (!ASCII_KEY.test(request.messageKey) || Buffer.byteLength(request.messageKey) > MAX_MESSAGE_KEY_BYTES) return { error: "denied" };
  if (!request.agentId || request.agentId.length > 160) return {error:"denied"};
  return {request};
}

export function startMailboxWakeSocket(options = {}) {
  const config = options.config ?? loadConfig(options.env ?? process.env);
  if (!config) return null;
  const parent = dirname(config.socketPath);
  mkdirSync(parent, { recursive: true, mode: 0o700 });
  const parentStat = lstatSync(parent);
  if (!parentStat.isDirectory() || parentStat.uid !== process.getuid() || (parentStat.mode & 0o077) !== 0) throw new Error("mailbox wake socket directory must be private");
  rmSync(config.socketPath, { force: true });
  const roots = interactiveRoots(parent);
  globalThis.__mailboxChatReceipt = (operation, record, value) => {
    try { roots[operation](record, value); } catch { process.stderr.write('mailbox receipt unavailable\n'); }
  };
  // Clients may half-close immediately after writing the request, before disk lookup finishes.
  const server = createServer({ allowHalfOpen: true }, (socket) => {
    let buffer = Buffer.alloc(0);
    let answered = false;
    const finish = (value) => {
      if (answered) return;
      answered = true;
      socket.end(value);
    };
    let processing = false;
    socket.on("data", async (chunk) => {
      if (processing) return finish(response("denied"));
      if (answered) return;
      buffer = Buffer.concat([buffer, chunk]);
      if (buffer.length > MAX_MAILBOX_WAKE_FRAME_BYTES) return finish(response("denied"));
      const newline = buffer.indexOf(0x0a);
      if (newline < 0) return;
      if (newline !== buffer.length - 1) return finish(response("denied"));
      processing = true;
      const parsed = await parseRequest(buffer.subarray(0, newline).toString("utf8"), config);
      if (answered || socket.destroyed) return;
      if (parsed.error) return finish(response(parsed.error));
      const agent = parsed.request.agentId;
      try {
        for (const row of roots.recent(agent)) {
          const key = Buffer.from(`conversation:${row.id}`).toString('base64url');
          const file = resolve(config.conversations, key, 'conversation.json');
          const raw = await readFile(file, 'utf8').catch(() => null);
          if (!raw) continue;
          const record = JSON.parse(raw);
          if (record.agent_id === agent && record.id === row.id && record.created_at === row.created &&
              record.archived === false && eligible(record)) return finish(response('prepared', row.id));
        }
      } catch { return finish(response('unavailable')); }
      return finish(response('missing'));
    });
    socket.on("end", () => { if (!processing) finish(response("denied")); });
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
