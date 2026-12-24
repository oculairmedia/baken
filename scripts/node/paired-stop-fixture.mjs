// Loopback App Server and model for HostPairedStopRuntimeTest.
// JSONL stdout contains raw wire frames; scratch stores are retained under ignored build/.
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {mkdtempSync, mkdirSync, readFileSync} from 'node:fs';
import {createServer} from 'node:http';
import {createInterface} from 'node:readline';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';

const root = fileURLToPath(new URL('../../', import.meta.url));
const build = join(root, 'android-compose/build');
const pkg = join(build, 'pinned/runtime/node_modules/@letta-ai/letta-code');
const pin = readFileSync(join(root,'android-compose/letta-code-runtime/letta-code-runtime.properties'),'utf8').match(/^lettaCodeVersion=(.*)$/m)[1];
assert.equal(JSON.parse(readFileSync(join(pkg,'package.json'))).version,pin);
const base = join(build,'turn-probes');
mkdirSync(base,{recursive:true});
const trace = (event, data) => console.log(JSON.stringify({event,...data}));
const bound = async (promise, label, ms = 9000) => {
  let timer;
  try { return await Promise.race([promise,new Promise((_,reject)=>{timer=setTimeout(()=>reject(Error(`timeout: ${label}`)),ms);})]); }
  finally { clearTimeout(timer); }
};
const name = 'paired-stop';
const home = mkdtempSync(join(base, `${name}-`));

class Inbox {
  items = [];
  listeners = new Set();

  add(item) {
    this.items.push(item);
    for (const notify of this.listeners) notify();
  }

  async wait(predicate, label, from = 0) {
    let notify;
    try {
      return await bound(new Promise(resolve => {
        notify = () => {
          const match = this.items.slice(from).find(item => predicate(item));
          if (match) resolve(match);
        };
        this.listeners.add(notify);
        notify();
      }), label);
    } finally {
      this.listeners.delete(notify);
    }
  }
}

function modelListing(url) {
  if (url.endsWith('/models')) return {object: 'list', data: [{id: 'probe-model', object: 'model'}]};
  if (url.startsWith('/api/')) return {models: [{name: 'probe-model', context_length: 128000}]};
}

function fakeModel(model) {
  let count = 0;
  return createServer(async (req,res)=>{
    try {
      let body=''; for await(const chunk of req) body+=chunk;
      const json=value=>{res.setHeader('Content-Type','application/json'); res.end(JSON.stringify(value));};
      const listing = modelListing(req.url);
      if (listing) return json(listing);
      const data=JSON.parse(body);
      const text=JSON.stringify(data.messages.filter(m=>m.role==='user').at(-1)?.content);
      const n=++count;
      const common={id:`chatcmpl-${n}`,model:'probe-model',created:1};
      const message={role:'assistant',content:`OUTPUT-${n}`};
      if (!data.stream) return json({...common,object:'chat.completion',choices:[{index:0,message,finish_reason:'stop'}]});
      res.writeHead(200,{'Content-Type':'text/event-stream'});
      const chunk=(delta,finish_reason)=>res.write(`data: ${JSON.stringify({...common,object:'chat.completion.chunk',choices:[{index:0,delta,finish_reason}]})}\n\n`);
      chunk(message,null);
      const release=()=>{if(!res.destroyed&&!res.writableEnded){chunk({},'stop');res.end('data: [DONE]\n\n');}};
      trace('model',{name,n,text,tool:false});
      model.add({n,text,release});
      res.on('close',()=>trace('model.closed',{name,n,finished:res.writableEnded}));
      if(!text?.includes('HOLD')) release();
    } catch(error){trace('model.error',{name,error:String(error)});res.destroy();}
  });
}

function listenUrl(banner) {
  const match = banner.match(/Listening on (ws:\/\/127\.0\.0\.1:(\d+))\s/);
  if (!match) return;
  const port = Number(match[2]);
  if (port === 4500) return;
  if (port > 0) return `${match[1]}/ws`;
}

function appServer(provider) {
  let child, closed, url, ws, generation = 0, socketId = 0;
  const sockets = new Set();
  const frames = new Inbox();
  const stop=async(signal='SIGTERM')=>{
    if(!child) return;
    if(child.exitCode===null&&!child.signalCode) child.kill(signal);
    try {await bound(closed,'AS exit',3000);} catch {child.kill('SIGKILL');await bound(closed,'AS SIGKILL exit',3000);}
    trace('as.exit',{name,signal,actualSignal:child.signalCode,code:child.exitCode});
    child=null;
  };
  async function start() {
    generation++;
    const entry = join(pkg, 'letta.js');
    const preload = new URL('../appserver/runtime-patches/letta-code-patch-register.mjs', import.meta.url).href;
    const args = ['--scope', '--quiet', '--collect', '--slice=letta-build.slice', '-p', 'MemoryMax=6G', '--',
      'env', '-u', 'NODE_OPTIONS', 'DISABLE_AUTOUPDATER=1', '/usr/bin/node', '--import', preload,
      entry, 'server', '--backend', 'local', '--listen', 'ws://127.0.0.1:0'];
    child = spawn('systemd-run', args, {cwd: home, env: {
      PATH: '/usr/bin:/bin', HOME: home, DISABLE_AUTOUPDATER: '1', LETTA_CONFIG_DIR: join(home, '.letta'),
      LETTA_CLI_PATH_REAL: entry, LETTA_LOCAL_BACKEND_EXPERIMENTAL: '1', LETTA_LOCAL_BACKEND_DIR: join(home, 'state'),
      OLLAMA_BASE_URL: `http://127.0.0.1:${provider.address().port}/v1`, LETTA_DISABLE_TELEMETRY: '1',
    }});
    closed=once(child,'close');
    url=await bound(Promise.race([closed.then(([code])=>{throw Error(`AS exited: ${code}`);}),new Promise(resolve=>{
      let banner='';
      const read = chunk => {
        trace('as.log', {name, generation, text: chunk.toString()});
        banner += chunk;
        const address = listenUrl(banner);
        if (address) resolve(address);
      };
      child.stdout.on('data',read);child.stderr.on('data',read);
    })]),'AS listening',45000);
  };
  const connect=async()=>{
    const id=++socketId;
    const socket=new WebSocket(url); sockets.add(socket);
    socket.addEventListener('close',()=>sockets.delete(socket),{once:true});
    socket.addEventListener('message',({data})=>{trace('receive',{name,id,generation,raw:data});frames.add(JSON.parse(data));});
    await bound(new Promise((resolve,reject)=>{socket.onopen=resolve;socket.onerror=()=>reject(Error('WebSocket failed'));}),'WebSocket open');
    ws=socket;
  };
  const send=frame=>{const raw=JSON.stringify(frame);trace('send',{name,id:socketId,generation,raw});ws.send(raw);};
  async function runtimeStart(fields) {
    const from = frames.items.length;
    send({type: 'runtime_start', ...fields});
    const reply = await frames.wait(frame => frame.type === 'runtime_start_response', 'runtime start', from);
    assert(reply.success, JSON.stringify(reply));
    return reply.runtime;
  }

  function closeSockets() {
    for (const socket of sockets) socket.close();
  }

  return {start, stop, connect, closeSockets, runtimeStart, url: () => url};
}

async function drive(server, model) {
  await server.start();
  await server.connect();
  const runtime = await server.runtimeStart({request_id: 'setup',
    create_agent: {body: {name: 'probe', model: 'ollama/probe-model'}},
    create_conversation: {body: {}}, mode: 'unrestricted',
  });
  trace('host-ready', {url: server.url(), runtime});
  for await (const command of createInterface({input: process.stdin})) {
    if (command === 'restart') await restart(server, runtime);
    else if (command.startsWith('release ')) await release(model, command.slice('release '.length));
  }
}

async function restart(server, runtime) {
  await server.stop('SIGKILL');
  await server.start();
  await server.connect();
  await server.runtimeStart({...runtime, request_id: 'reattach'});
  trace('host-ready', {url: server.url(), runtime});
}

async function release(model, label) {
  const match = await model.wait(item => item.text?.includes(`HOLD-${label}`), label);
  match.release();
}

const model = new Inbox();
const provider = fakeModel(model);
const server = appServer(provider);
trace('fixture', {name, home});
try {
  provider.listen(0, '127.0.0.1');
  await bound(once(provider, 'listening'), 'model listening');
  await drive(server, model);
  trace('PASS', {name});
} catch (error) {
  trace('FAIL', {name, error: String(error)});
  process.exitCode = 1;
} finally {
  server.closeSockets();
  try { await server.stop(); } finally {
    provider.close();
    provider.closeAllConnections();
  }
}
