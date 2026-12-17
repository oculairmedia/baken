// Node 22+: node steering.mjs /absolute/path/to/letta.js [control|steer|duplicate|redial|lost-ack]
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {once} from 'node:events';
import {mkdtempSync, rmSync, realpathSync} from 'node:fs';
import {createServer} from 'node:http';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {networkInterfaces} from 'node:os';

const bundle = realpathSync(process.argv[2]);
const mode = process.argv[3] ?? 'steer';
assert(['steer','control','duplicate','redial','lost-ack','iroh'].includes(mode));
const marker = randomUUID();
const home = mkdtempSync(join(tmpdir(), 'turn-probe-'));
const trace = (event, fields = {}) => console.log(JSON.stringify({event, ...fields}));
let decisions = 0, calls = 0, held, runtime, socket, redirected = false, admitted = false;
const counts = [];
let peer;
const provider = createServer(async (req, res) => {
  let body = '';
  for await (const chunk of req) body += chunk;
  const json = value => { res.setHeader('Content-Type','application/json'); res.end(JSON.stringify(value)); };
  if (req.url.endsWith('/models')) return json({object:'list',data:[{id:'bench-model',object:'model'}]});
  if (req.url.startsWith('/api/')) return json({models:[{name:'bench-model',context_length:128000}]});
  const {messages = [], stream} = JSON.parse(body || '{}');
  const hits = JSON.stringify(messages.filter(m => m.role === 'user')).split(marker).length - 1;
  const n = ++decisions;
  counts.push(hits);
  trace('model.request',{n,hits});
  const name = n === 4 && hits === 1 ? 'bench_redirect' : 'bench_wait';
  const call = {id:`call_${n}`,type:'function',function:{name,arguments:'{}'}};
  const message = n <= 10 ? {role:'assistant',tool_calls:[call],content:null} : {role:'assistant',content:'DONE'};
  const base = {id:`chatcmpl-${n}`,model:'bench-model',created:1};
  const finish_reason = n <= 10 ? 'tool_calls' : 'stop';
  if (!stream) return json({...base,object:'chat.completion',choices:[{index:0,message,finish_reason}]});
  res.writeHead(200,{'Content-Type':'text/event-stream'});
  if (message.tool_calls) call.index = 0;
  for (const [delta,finish] of [[message,null],[{},finish_reason]]) {
    res.write(`data: ${JSON.stringify({...base,object:'chat.completion.chunk',choices:[{index:0,delta,finish_reason:finish}]})}\n\n`);
  }
  res.end('data: [DONE]\n\n');
});
provider.listen(0,'127.0.0.1');
await once(provider,'listening');
const child = spawn(process.execPath,[bundle,'server','--listen'],{cwd:home,env:{
  HOME:home, PATH:process.env.PATH, LETTA_LOCAL_BACKEND_EXPERIMENTAL:'1', LETTA_LOCAL_BACKEND_DIR:join(home,'state'),
  OLLAMA_BASE_URL:`http://127.0.0.1:${provider.address().port}/v1`, LETTA_DISABLE_TELEMETRY:'1',
}});
const send = data => socket.send(JSON.stringify(data));
let relay, client, failProbe;
function startRelay() {
  assert.deepEqual(Object.keys(networkInterfaces()), ['lo'], 'Iroh fixture requires private loopback namespace');
  const {JAVA,LIB,HOME} = process.env;
  const launch = args => {
    const proc = spawn(JAVA,args,{cwd:home,stdio:['pipe','pipe','inherit']});
    proc.once('exit',code=>failProbe(Error(`Iroh process exited: ${code}`)));
    return proc;
  };
  relay = launch(['-cp',`${LIB}/*`,'com.letta.mobile.wrapper.Main','app-server-serve-iroh',
    '--app-server-url',socket.url,'--core-no-relays','--iroh-port=35119','--plugins=off','--a2a-port=-1',
    '--iroh-secret-key-file',join(home,'probe.key'),'--allow-insecure-anonymous-iroh']);
  let log = '';
  relay.stdout.on('data',data=>{
    for (const line of data.toString().split('\n')) {
      if (line && !line.includes('Ticket:')) console.error(line.slice(0,180));
    }
    if (client) return;
    log += data;
    const id = log.match(/Node ID: ([a-f0-9]{64})/);
    if (!id || !log.includes('Listening on Iroh')) return;
    client = launch(['-cp',`${HOME}/client.jar:${LIB}/*`,'Iroh_steeringKt',`${id[1]}@127.0.0.1:35119`]);
    let partial = '';
    client.stdout.on('data',chunk=>{
      const lines = (partial+chunk).split('\n');
      partial = lines.pop();
      for (const line of lines) {
        if (line === 'READY') input('start','Execute the benchmark steps');
        if (line.startsWith('FRAME ')) {
          const frame = JSON.parse(line.slice(6));
          trace('iroh',{type:frame.type});
          if (frame.type === 'input_accepted') socket.onmessage({data:line.slice(6)});
        }
      }
    });
  });
}
const input = (id,content,identity=id,channel=socket) => (mode === 'iroh' ? {send:line=>client.stdin.write(line+'\n')} : channel).send(JSON.stringify({type:'input',runtime,request_id:id,payload:{kind:'create_message',
  messages:[{role:'user',client_message_id:`cm-${identity}`,content}]}}));
const release = id => send({type:'external_tool_call_response',request_id:id,result:{content:[{type:'text',text:'ok'}],is_error:false}});
const tools = ['bench_wait','bench_redirect'].map(name => ({name,description:'Fixture step',parameters:{type:'object',properties:{}},auto_background:false}));
function sendFromPeer(id) {
  const channel = new WebSocket(socket.url);
  peer = channel;
  channel.onerror = socket.onerror;
  channel.onopen = () => input(id,marker,'steer',channel);
  channel.onmessage = event => {
    const frame = JSON.parse(event.data);
    if (mode === 'lost-ack' && id === 'steer' && frame.type === 'input_accepted' && frame.request_id === id) {
      // Drop the server response before the sender sees it, then retry with the original message identity.
      trace('ack.dropped',{id,accepted:frame.accepted});
      channel.onclose = () => sendFromPeer('retry');
      channel.close();
    } else socket.onmessage(event);
  };
}
function receive(m) {
  if (m.type === 'runtime_start_response') {
    assert(m.success,JSON.stringify(m.error));
    runtime = m.runtime;
    trace('started',{conversation:runtime.conversation_id});
    if (mode === 'iroh') startRelay();
    else input('start','Execute the benchmark steps');
  } else if (m.type === 'external_tool_call_request') {
    assert.equal(m.runtime.conversation_id,runtime.conversation_id);
    assert(tools.some(t=>t.name===m.tool_name));
    trace('tool',{n:++calls,name:m.tool_name});
    if (calls === 4) redirected = m.tool_name === 'bench_redirect';
    assert.equal(calls,decisions,'tool request out of order');
    if (calls === 3 && mode !== 'control') {
      held = m.request_id;
      if (mode === 'redial' || mode === 'lost-ack') sendFromPeer('steer');
      else input('steer',marker);
    } else release(m.request_id);
  } else if (m.type === 'input_accepted') {
    trace('accepted',{id:m.request_id,disposition:m.disposition});
    const expectedId = mode === 'lost-ack' ? 'retry' : 'steer';
    if (held && m.request_id === expectedId && !admitted) {
      assert.equal(m.accepted,true);
      admitted = true;
      peer?.close();
      if (mode === 'duplicate') return input('retry',marker,'steer');
    } else if (!(held && admitted && mode === 'duplicate' && m.request_id === 'retry')) return;
    if (held) {
      release(held);
      held = null;
    }
  } else if (m.type === 'turn_finished') {
    trace('terminal',{run:m.run_id,reason:m.stop_reason});
    assert.equal(m.stop_reason,'end_turn');
    assert.ok(m.run_id);
    assert.equal(admitted,mode !== 'control');
    assert.equal(calls,10);
    assert.equal(decisions,11);
    assert.deepEqual(counts,Array.from({length:11},(_,i)=>Number(mode !== 'control' && i >= 3)), 'missing, late or duplicate steering');
    assert.equal(redirected,mode !== 'control','fourth tool did not reflect steering');
    return true;
  } else if (m.type === 'error') throw Error(JSON.stringify(m.error));
}
let timer;
try {
  await new Promise((resolve,reject) => {
    failProbe = reject;
    timer = setTimeout(()=>reject(Error(`timeout: ${decisions} decisions, ${calls} tools`)),30000);
    child.once('exit',code=>reject(Error(`server exited: ${code}`)));
    let banner = '';
    const connect = chunk => {
      if (socket) return;
      banner += chunk;
      const url = banner.match(/Listening on (ws:\/\/127\.0\.0\.1:\d+)\s/);
      if (!url) return;
      socket = new WebSocket(url[1]+'/ws');
      socket.onerror = ()=>reject(Error('socket error'));
      socket.onopen = ()=>send({type:'runtime_start',request_id:'setup',create_agent:{body:{name:'probe',model:'ollama/bench-model'}},create_conversation:{body:{}},mode:'unrestricted',external_tools:[{tools}]});
      socket.onmessage = ({data})=>{try { if (receive(JSON.parse(data))) resolve(); } catch (e) { reject(e); }};
    };
    child.stdout.on('data',connect);
    child.stderr.on('data',connect);
  });
} finally {
  clearTimeout(timer);
  client?.kill('SIGKILL');
  relay?.kill('SIGKILL');
  peer?.close();
  socket?.close();
  if (child.exitCode === null && !child.signalCode) {
    const exited = once(child,'exit');
    child.kill();
    const kill = setTimeout(()=>child.kill('SIGKILL'),3000);
    await exited;
    clearTimeout(kill);
  }
  provider.close();
  provider.closeAllConnections();
  rmSync(home,{recursive:true,force:true});
}
