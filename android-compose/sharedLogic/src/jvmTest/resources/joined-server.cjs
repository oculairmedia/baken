const fs = require('node:fs');
const http = require('node:http');
const crypto = require('node:crypto');
const env = process.env;
const arg = name => process.argv[process.argv.indexOf(name) + 1];
const token = fs.readFileSync(arg('--ws-token-file'), 'utf8');
const port = Number(new URL(arg('--listen')).port);
if (port !== 0) {
const grandchild = require('node:child_process').spawn(process.execPath, ['-e','setInterval(()=>{},10000)'], {stdio:'ignore',env:{SystemRoot:env.SystemRoot}});
fs.writeFileSync('grandchild', String(grandchild.pid));
fs.writeFileSync('isolated', String(process.cwd() === env.HOME && env.HOME !== env.LETTA_LOCAL_BACKEND_DIR && env.TEMP !== env.HOME && env.DISABLE_AUTOUPDATER === '1' && env.PATH && env.PATHEXT && env.ComSpec && !env.LETTA_CONFIG_DIR.startsWith(env.LETTA_LOCAL_BACKEND_DIR) && !env.LETTA_API_KEY));
}
const server = http.createServer((req,res) => {
  res.writeHead(req.url === '/readyz' && !fs.existsSync('stall') ? 200 : 503);
  res.end('ok');
});
const path = require('node:path');
const backend = name => path.join(env.LETTA_LOCAL_BACKEND_DIR, name);
const marked = name => fs.existsSync(backend(name));
let connections = 0;

function text(socket, value) {
  const payload = Buffer.from(value);
  const size = payload.length;
  const header = size < 126 ? [129, size] : [129, 126, size >> 8, size & 255];
  socket.write(Buffer.concat([Buffer.from(header), payload]));
}

// The Java client sends masked, unfragmented sync commands; ignore control frames.
function readCommands(socket, command) {
  let pending = Buffer.alloc(0);
  socket.on('data', chunk => {
    pending = Buffer.concat([pending, chunk]);
    while (pending.length >= 2) {
      const length = pending[1] & 127;
      const header = length === 126 ? 4 : 2;
      if (length === 127 || !(pending[1] & 128)) return socket.destroy();
      if (pending.length < header) return;
      const size = header === 4 ? pending.readUInt16BE(2) : length;
      const end = header + 4 + size;
      if (pending.length < end) return;
      const data = pending.subarray(header + 4, end);
      for (let i = 0; i < size; i++) data[i] ^= pending[header + (i % 4)];
      if ((pending[0] & 15) === 1) command(JSON.parse(data.toString()));
      pending = pending.subarray(end);
    }
  });
}

function observe(socket) {
  let sequence = 0;
  let wasRunning = marked('running');
  const unlisted = {agent_id:'a', conversation_id:'unlisted'};
  let unlistedRunning = false;
  const delayed = new Map();
  const observed = new Map();
  const send = (type, runtime, body) => {
    const event_seq = ++sequence;
    text(socket, JSON.stringify({type, runtime, event_seq, emitted_at:'now', idempotency_key:String(event_seq), ...body}));
  };
  const loop = runtime => send('update_loop_status', runtime, {loop_status: (runtime.conversation_id === 'unlisted' ? unlistedRunning : marked('running'))
    ? {status:'PROCESSING_API_RESPONSE', turn_id:'t', active_run_ids:['r']}
    : {status:'WAITING_ON_INPUT', active_run_ids:[]}});
  const answer = ({runtime, request_id}) => {
    send('update_device_status', runtime, {device_status:{background_processes:[]}});
    loop(runtime);
    send('update_queue', runtime, {queue:[]});
    send('update_subagent_state', runtime, {subagents:[]});
    send('sync_response', runtime, {request_id, success:true});
    observed.set(`${runtime.agent_id}/${runtime.conversation_id}`, runtime);
    fs.writeFileSync(backend(`answered-${runtime.agent_id}-${runtime.conversation_id}`), '');
    fs.writeFileSync(backend(`answered-${runtime.conversation_id}`), '');
  };
  readCommands(socket, command => {
    if (command.type === 'abort_message') {
      fs.writeFileSync(backend('aborted'), '');
      send('abort_message_response', command.runtime, {request_id:command.request_id, aborted:true, success:true});
      return;
    }
    if (command.type === 'input') {
      const {runtime, request_id} = command;
      fs.appendFileSync(backend('submitted-conversations'), `${runtime.conversation_id}\n`);
      fs.appendFileSync(backend('submitted'), `${request_id}\n`);
      if (marked('track-client-id')) {
        fs.appendFileSync(backend('submitted-client-ids'), `${command.payload?.messages?.[0]?.client_message_id}\n`);
      }
      send('input_accepted', runtime, {request_id, accepted:true});
      const delta = value => send('stream_delta', runtime, {delta:value});
      delta({message_type:'assistant_message', content:'Hello '});
      if (marked('burst-turn')) {
        for (let i = 0; i < 9000; i++) delta({message_type:'assistant_message', content:'xxxx'});
      }
      if (marked('tool-turn')) {
        delta({message_type:'reasoning_message', reasoning:'thinking'});
        delta({message_type:'tool_call_message', tool_call:{tool_call_id:'call', name:'clock', arguments:'{}'}});
        delta({message_type:'tool_return_message', tool_call_id:'call', tool_return:'noon', status:'success'});
      }
      if (marked('turn-crash')) { setTimeout(() => process.exit(2), 50); return; }
      const finish = () => {
        delta({message_type:'assistant_message', content:marked('echo-token') ? token : marked('long-answer') ? 'x'.repeat(17000) : 'world'});
        delta({message_type:'stop_reason', stop_reason:marked('turn-approval') ? 'requires_approval' : 'end_turn'});
      };
      if (!marked('hold-turn')) return finish();
      const wait = setInterval(() => {
        if (marked('hold-turn')) return;
        clearInterval(wait);
        finish();
      }, 25);
      socket.once('close', () => clearInterval(wait));
      return;
    }
    if (command.type !== 'sync') return;
    const id = command.runtime.conversation_id;
    fs.writeFileSync(backend(`requested-${id}`), '');
    if (marked(`omit-${id}`)) {
      fs.unlinkSync(backend(`omit-${id}`));
      fs.writeFileSync(backend(`omitted-${id}`), '');
    } else if (marked(`delay-${id}`)) {
      delayed.set(id, command);
    } else {
      answer(command);
    }
  });
  const timer = setInterval(() => {
    if (fs.existsSync('crash')) process.exit(2);
    if (fs.existsSync('disconnect')) return socket.destroy();
    if (marked('bad-frame')) {
      fs.unlinkSync(backend('bad-frame'));
      text(socket, '{');
    }
    for (const [id, command] of delayed) {
      if (marked(`delay-${id}`)) continue;
      delayed.delete(id);
      answer(command);
    }
    if (marked('announce-unlisted')) {
      fs.unlinkSync(backend('announce-unlisted'));
      unlistedRunning = true;
      loop(unlisted);
    }
    if (unlistedRunning && marked('finish-unlisted')) {
      unlistedRunning = false;
      loop(unlisted);
    }
    const running = marked('running');
    if (running === wasRunning) return;
    wasRunning = running;
    for (const runtime of observed.values()) loop(runtime);
  }, 25);
  socket.on('close', () => clearInterval(timer));
  socket.on('error', () => socket.destroy());
}

server.on('upgrade',(req,socket,first)=>{
  if(req.headers.authorization !== `Bearer ${token}`) return socket.destroy();
  const accept = crypto.createHash('sha1').update(req.headers['sec-websocket-key']+'258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
  socket.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept}\r\n\r\n`);
  connections++;
  if (marked('conversations')) fs.writeFileSync(backend('connections'), String(connections));
  if (first.length) socket.unshift(first);
  observe(socket);
});
server.listen(port,'127.0.0.1',()=>console.log(`Listening on ws://127.0.0.1:${server.address().port}`));
