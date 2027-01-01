'use strict';

// Loopback-only OpenAI fixture for a dedicated Letta Code benchmark host.
const http = require('node:http');
const { setTimeout: delay } = require('node:timers/promises');
const MODEL = 'baken-interactive-fixture';
const MAX_BODY = 16 * 1024 * 1024;
const CHUNKS = 60;
const INTERVAL_MS = 25;
const SHELL_NAMES = ['Bash', 'bash', 'shell', 'Shell', 'ShellCommand', 'run_shell_command', 'exec_command'];
let requestId = 0;

function json(response, status, body) {
  response.writeHead(status, { 'content-type': 'application/json' });
  response.end(JSON.stringify(body));
}

function promptText(content) {
  return Array.isArray(content) ? content.map(part => part.text || '').join('') : content;
}

async function complete(request, response) {
  let size = 0;
  const buffers = [];
  for await (const chunk of request) {
    size += chunk.length;
    if (size > MAX_BODY) {
      json(response, 413, { error: 'Fixture request exceeded its size cap' });
      return;
    }
    buffers.push(chunk);
  }
  const input = JSON.parse(Buffer.concat(buffers).toString('utf8'));
  const messages = input.messages || [];
  const user = messages.findLast(message => message.role === 'user');
  const prompt = promptText(user?.content);
  const match = /^baken-perf-(text|image|approval)-[0-9a-f]{8}$/.exec(prompt);
  if (!match || !input.stream) return json(response, 400, { error: 'Expected a streaming benchmark prompt' });
  if (match[1] === 'image' && !user.content.some?.(part => part.type === 'image_url' || part.type === 'image')) {
    return json(response, 400, { error: 'Image fixture send was missing its image' });
  }
  const lastRole = messages.at(-1)?.role;
  const needsApproval = match[1] === 'approval' && lastRole === 'user';
  const tool = needsApproval && (input.tools || []).find(candidate => SHELL_NAMES.includes(candidate.function?.name));
  if (needsApproval && !tool) return json(response, 400, { error: 'Enable a shell tool for the approval fixture' });

  const id = `chatcmpl-fixture-${++requestId}`;
  const push = (delta, finish = null) => response.write(`data: ${JSON.stringify({
    id, object: 'chat.completion.chunk', created: 0, model: MODEL,
    choices: [{ index: 0, delta, finish_reason: finish }],
  })}\n\n`);
  response.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache' });
  if (lastRole === 'user') {
    push({ role: 'assistant', content: `Perf reply ${prompt}\n\n` });
    for (let index = 0; index < CHUNKS; index += 1) {
      await delay(INTERVAL_MS);
      if (response.destroyed) return;
      push({ content: 'tick ' });
    }
  }
  if (tool) {
    push({ tool_calls: [{
      index: 0, id: `call_${id}`, type: 'function',
      function: { name: tool.function.name, arguments: '{"command":"printf BAKEN-PERF","description":"Benchmark fixture"}' },
    }] }, 'tool_calls');
  } else {
    push({ role: 'assistant', content: `\n\nPerf finished ${prompt}` });
    push({}, 'stop');
  }
  response.write(`data: ${JSON.stringify({
    id, object: 'chat.completion.chunk', created: 0, model: MODEL, choices: [],
    usage: { prompt_tokens: 1, completion_tokens: CHUNKS + 2, total_tokens: CHUNKS + 3 },
  })}\n\n`);
  response.end('data: [DONE]\n\n');
}

const port = Number(process.env.BAKEN_PERF_FIXTURE_PORT || 4713);
http.createServer((request, response) => {
  if (request.method === 'GET' && request.url === '/v1/models') {
    return json(response, 200, { object: 'list', data: [{ id: MODEL, object: 'model', owned_by: 'fixture' }] });
  }
  if (request.method === 'GET' && request.url === '/api/v0/models') {
    return json(response, 200, { object: 'list', data: [{ id: MODEL, object: 'model', type: 'vlm', state: 'loaded' }] });
  }
  if (request.method !== 'POST' || request.url !== '/v1/chat/completions') {
    return json(response, 404, { error: 'Unknown fixture route' });
  }
  complete(request, response).catch(() => {
    if (response.headersSent) response.destroy();
    else json(response, 400, { error: 'Invalid benchmark request' });
  });
}).listen(port, '127.0.0.1');
