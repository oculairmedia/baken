// Node 22+: node scripts/node/turn-identity-probe.mjs (TURN_IDENTITY_UNPATCHED=1 for negative control)
// JSONL stdout contains raw wire frames; scratch stores are retained under ignored build/.
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {once} from 'node:events';
import {mkdtempSync, mkdirSync, readFileSync, readdirSync, writeFileSync} from 'node:fs';
import {createServer} from 'node:http';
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
const unpatched = process.env.TURN_IDENTITY_UNPATCHED === '1';
const consumer = 'turn-probe:consumer';
const tools = [{tools:[{name:'probe_hold',description:'Hold fixture until the probe answers',parameters:{type:'object',properties:{}},auto_background:false}]}];

async function fixture(name, scenario) {
  if (process.env.PROBE_ONLY && !name.match(process.env.PROBE_ONLY)) return;
  const home=mkdtempSync(join(base,`${name}-`));
  trace('fixture',{name,home});
  let child, closed, url, runtime, ws, generation=0, socketId=0, count=0;
  const sockets = new Set();
  const frames = [];
  const model = [];
  const listeners = new Set();
  const publish = () => {for (const fn of listeners) fn();};
  const wait = async (list, pred, label, from=0, ms=9000) => {
    let check;
    try {
      return await bound(new Promise(resolve=>{
        check=()=>{const hit=list.slice(from).find(pred); if(hit) resolve(hit);};
        listeners.add(check); check();
      }),label,ms);
    } finally {listeners.delete(check);}
  };
  const provider=createServer(async (req,res)=>{
    try {
      let body=''; for await(const chunk of req) body+=chunk;
      const json=value=>{res.setHeader('Content-Type','application/json'); res.end(JSON.stringify(value));};
      if(req.url.endsWith('/models')) return json({object:'list',data:[{id:'probe-model',object:'model'}]});
      if(req.url.startsWith('/api/')) return json({models:[{name:'probe-model',context_length:128000}]});
      const data=JSON.parse(body);
      const text=JSON.stringify(data.messages.filter(m=>m.role==='user').at(-1)?.content);
      const approval=text?.includes('APPROVE');
      const tool=(approval||text?.includes('TOOL'))&&!data.messages.slice(data.messages.findLastIndex(m=>m.role==='user')).some(m=>m.role==='tool');
      const n=++count;
      const common={id:`chatcmpl-${n}`,model:'probe-model',created:1};
      const message=tool?{role:'assistant',tool_calls:[{id:`call_${n}`,type:'function',function:{name:approval?'Bash':'probe_hold',arguments:approval?JSON.stringify({command:'true',description:'Probe approval'}):'{}'}}]}:{role:'assistant',content:`OUTPUT-${n}`};
      if (!data.stream) return json({...common,object:'chat.completion',choices:[{index:0,message,finish_reason:'stop'}]});
      res.writeHead(200,{'Content-Type':'text/event-stream'});
      if(tool) message.tool_calls[0].index=0;
      const chunk=(delta,finish_reason)=>res.write(`data: ${JSON.stringify({...common,object:'chat.completion.chunk',choices:[{index:0,delta,finish_reason}]})}\n\n`);
      chunk(message,null);
      const release=()=>{if(!res.destroyed&&!res.writableEnded){chunk({},tool?'tool_calls':'stop');res.end('data: [DONE]\n\n');}};
      trace('model',{name,n,text,tool});
      model.push({n,text,release}); publish();
      res.on('close',()=>trace('model.closed',{name,n,finished:res.writableEnded}));
      if(tool||!text?.includes('HOLD')) release();
    } catch(error){trace('model.error',{name,error:String(error)});res.destroy();}
  });
  const stop=async(signal='SIGTERM')=>{
    if(!child) return;
    if(child.exitCode===null&&!child.signalCode) child.kill(signal);
    try {await bound(closed,'AS exit',3000);} catch {child.kill('SIGKILL');await bound(closed,'AS SIGKILL exit',3000);}
    trace('as.exit',{name,signal,actualSignal:child.signalCode,code:child.exitCode});
    child=null;
  };
  const start=async(fault=false)=>{
    generation++;
    const hook=join(home,'kill-after-record.mjs');
    if (fault) writeFileSync(hook, `import fs from 'node:fs';
import {syncBuiltinESMExports} from 'node:module';
const rename=fs.renameSync;
fs.renameSync=(from,to)=>{
  rename(from,to);
  if (String(to).endsWith('/turn-outcomes-v1.json') && JSON.parse(fs.readFileSync(to)).some(row=>row.stop_reason)) {
    process.kill(process.pid,'SIGKILL');
  }
};
syncBuiltinESMExports();`);
    child=spawn('systemd-run',['--scope','--quiet','--collect','--slice=letta-build.slice','-p','MemoryMax=6G','--','env','-u','NODE_OPTIONS','DISABLE_AUTOUPDATER=1','/usr/bin/node',...(unpatched?[]:['--import',new URL('../appserver/runtime-patches/letta-code-patch-register.mjs',import.meta.url).href]),...(fault?['--import',hook]:[]),join(pkg,'letta.js'),'server','--backend','local','--listen','ws://127.0.0.1:0'],{cwd:home,env:{
      PATH:process.env.PATH,HOME:home,DISABLE_AUTOUPDATER:"1",
      LETTA_CONFIG_DIR:join(home,".letta"),...(process.argv.includes("--journal") ? {LETTA_LISTENER_STATE_JOURNAL:"1"} : {}),
      ...(unpatched ? {} : {LETTA_CLI_PATH_REAL:join(pkg,"letta.js")}),LETTA_LOCAL_BACKEND_EXPERIMENTAL:'1',LETTA_LOCAL_BACKEND_DIR:join(home,'state'),
      OLLAMA_BASE_URL:`http://127.0.0.1:${provider.address().port}/v1`,LETTA_DISABLE_TELEMETRY:'1',
    }});
    closed=once(child,'close');
    url=await bound(Promise.race([closed.then(([code])=>{throw Error(`AS exited: ${code}`);}),new Promise(resolve=>{
      let banner='';
      const read=chunk=>{trace('as.log',{name,generation,text:chunk.toString()});banner+=chunk;const m=banner.match(/Listening on (ws:\/\/127\.0\.0\.1:(\d+))\s/);if(m&&+m[2]!==4500&&+m[2]>0)resolve(`${m[1]}/ws`);};
      child.stdout.on('data',read);child.stderr.on('data',read);
    })]),'AS listening',45000);
  };
  const connect=async()=>{
    const id=++socketId;
    const socket=new WebSocket(url); sockets.add(socket);
    socket.addEventListener('close',()=>sockets.delete(socket),{once:true});
    socket.addEventListener('message',({data})=>{trace('receive',{name,id,generation,raw:data});frames.push(JSON.parse(data));publish();});
    await bound(new Promise((resolve,reject)=>{socket.onopen=resolve;socket.onerror=()=>reject(Error('WebSocket failed'));}),'WebSocket open');
    ws=socket;
  };
  const send=frame=>{const raw=JSON.stringify(frame);trace('send',{name,id:socketId,generation,raw});ws.send(raw);};
  const cmd=(type, fields={})=>send({type,runtime,...fields});
  const recv=(type,from=0,pred=()=>true)=>wait(frames,f=>f.type===type&&pred(f),type,from);
  const sync=async(fields={})=>{const from=frames.length;cmd('sync',{request_id:`sync-${from}`,force_device_status:true,...fields});return recv('sync_response',from);};
  const input=(id,content=id,identity=id)=>cmd('input',{request_id:id,terminal_consumer_id:consumer,payload:{kind:'create_message',messages:[{role:'user',client_message_id:identity,content}]}});
  const modelAt=(n,ms)=>wait(model,f=>f.n===n,`model ${n}`,0,ms);
  try {
    provider.listen(0,'127.0.0.1');await bound(once(provider,'listening'),'model listening');
    await start(name==='record-before-send');await connect();
    send({type:'runtime_start',request_id:'setup',create_agent:{body:{name:'probe',model:'ollama/probe-model'}},create_conversation:{body:{}},mode:name==='stale-stop'?'strict':'unrestricted',external_tools:tools});
    const result=await recv('runtime_start_response');assert(result.success,JSON.stringify(result));runtime=result.runtime;
    await scenario({input,modelAt,recv,cmd,sync,frames,runtime,connect,send,stop,start,home,exited:()=>bound(closed,'fault exit'),modelCount:()=>model.length,lookup:async selector=>{const at=frames.length;cmd('turn_outcome',{request_id:`outcome-${at}`,...selector});return recv('turn_outcome_response',at);},disconnect:async()=>{const done=once(ws,"close");ws.close();await bound(done,"disconnect");}});
    trace('PASS',{name});
  } catch(error){trace('FAIL',{name,error:String(error)});process.exitCode=1;}
  finally {
    for(const socket of sockets) socket.close();
    try {await stop();} finally {provider.close();provider.closeAllConnections();}
  }
}

async function abort(p,request_id,turn_id,run_id) {
  const at=p.frames.length;
  p.cmd('abort_message',{request_id,turn_id,run_id});
  return p.recv('abort_message_response',at,f=>f.request_id===request_id);
}
const interrupted=f=>f.delta?.message==='Interrupted';
async function attach(p) {
  const at=p.frames.length;
  p.send({type:'runtime_start',...p.runtime,request_id:'reattach'});
  assert((await p.recv('runtime_start_response',at)).success);
  return at;
}
function outcomes(p) {
  const files=readdirSync(p.home,{recursive:true}).filter(path=>path.endsWith('/turn-outcomes-v1.json'));
  return files.flatMap(path=>JSON.parse(readFileSync(join(p.home,path),'utf8')));
}

if (!unpatched && !process.argv.includes('--cron')) await fixture('turn-stop-negative-control',async p=>{
  p.input('hold','HOLD stop');
  await p.modelAt(1);
  p.cmd('abort_message',{request_id:'wrong-turn',turn_id:'another-turn'});
  const refused=await p.recv('abort_message_response');
  assert.equal(refused.reason,'stale_turn');
  assert.equal(refused.aborted,false,'a wrong turn id must not cancel the running turn');
  (await p.modelAt(1)).release();
  const terminal=await p.recv('turn_finished');
  assert.equal(terminal.stop_reason,'end_turn');
  assert.equal((await p.lookup({turn_id:terminal.turn_id})).status,'finished');
});

if (!process.argv.includes('--cron')) await fixture('turn-identity',async p=>{
  p.send({type:'app_server_info',request_id:'capability'});
  assert.equal((await p.recv('app_server_info_response')).capabilities.turn_authority_v1,unpatched?undefined:true);
  p.input('first','TOOL');
  const tool=await p.recv('external_tool_call_request');
  const first=await p.recv('update_loop_status',0,f=>f.loop_status?.active_run_ids?.includes('local-run-1'));
  const id=first.loop_status.turn_id;
  if (!unpatched) assert(id,'first run must expose a turn id');
  const syncAt=p.frames.length;
  await p.sync({recover_approvals:false});
  const snapshot=await p.recv('update_loop_status',syncAt);
  assert.equal(snapshot.loop_status.turn_id,id);
  p.input('steer','HOLD steer');
  await p.recv('input_accepted',0,f=>f.request_id==='steer');
  p.cmd('external_tool_call_response',{request_id:tool.request_id,result:{content:[{type:'text',text:'ok'}],is_error:false}});
  const second=await p.recv('update_loop_status',0,f=>f.loop_status?.active_run_ids?.includes('local-run-2'));
  assert.equal(second.loop_status.turn_id,id);
  if (unpatched) {
    assert.equal(id,undefined);
    assert.equal((await abort(p,'legacy-run','placeholder','local-run-1')).aborted,false);
    assert.equal((await abort(p,'ignored-turn','placeholder')).aborted,true);
    assert.equal((await p.recv('turn_finished')).run_id,'local-run-2');
    return;
  }
  assert.deepEqual(second.loop_status.client_message_ids.sort(),['first','steer']);
  assert.equal((await p.lookup({client_message_id:'steer'})).status,'running');
  p.cmd('abort_message',{request_id:'stale',turn_id:'another-turn'});
  const stale=await p.recv('abort_message_response',0,f=>f.request_id==='stale');
  assert.equal(stale.aborted,false);
  assert.equal(stale.reason,'stale_turn');
  p.cmd('abort_message',{request_id:'match',turn_id:id,run_id:'local-run-1'});
  assert.equal((await p.recv('abort_message_response',0,f=>f.request_id==='match')).aborted,true);
  const finished=await p.recv('turn_finished');
  assert.equal(finished.turn_id,id);
  assert.equal(finished.stop_reason,'cancelled');
  assert.deepEqual(finished.client_message_ids.sort(),['first','steer']);
  assert.equal((await p.lookup({turn_id:id})).stop_reason,'cancelled');
  assert.equal(p.frames.filter(f=>f.type==='turn_finished').length,1);
});

if (process.argv.includes('--cron')) await fixture('cron-midway',async p=>{
  p.cmd('cron_add',{...p.runtime,request_id:'cron',name:'probe',description:'Scratch probe',cron:'* * * * *',recurring:false,prompt:'HOLD cron',scheduled_for:new Date(Date.now()+1000).toISOString()});
  const added=await p.recv('cron_add_response');assert(added.success,JSON.stringify(added));
  await p.disconnect();
  const held=await p.modelAt(1,96000);
  await p.connect();
  const at=p.frames.length;
  p.send({type:'runtime_start',...p.runtime,request_id:'reattach',terminal_consumer_id:consumer});
  assert((await p.recv('runtime_start_response',at)).success);
  const active=await p.recv('update_loop_status',at,f=>f.loop_status?.status==='PROCESSING_API_RESPONSE');
  const id=active.loop_status.turn_id;assert(id);
  const syncAt=p.frames.length;await p.sync({recover_approvals:false});
  const synced=await p.recv('update_loop_status',syncAt);assert.equal(synced.loop_status.turn_id,id);
  assert.deepEqual(synced.loop_status.client_message_ids,[]);
  held.release();
  const finished=await p.recv('turn_finished',at);assert.equal(finished.turn_id,id);
  assert.deepEqual(finished.client_message_ids,[]);
});

if (!process.argv.includes('--cron') && !unpatched) for(const stage of ['model','tool','sent']) await fixture(`outcome-${stage}`,async p=>{
  p.input('crash',stage==='tool'?'TOOL':stage==='model'?'HOLD crash':'crash');
  if(stage==='tool') await p.recv('external_tool_call_request');
  else await p.modelAt(1);
  const active=await p.recv('update_loop_status',0,f=>f.loop_status?.turn_id);
  const id=active.loop_status.turn_id;
  if(stage==='sent') await p.recv('turn_finished');
  await p.stop('SIGKILL');await p.start();await p.connect();
  const at=p.frames.length;
  p.send({type:'runtime_start',...p.runtime,request_id:'reattach'});
  assert((await p.recv('runtime_start_response',at)).success);
  const before=p.modelCount();
  assert.equal((await p.lookup({turn_id:id})).status,stage==='sent'?'finished':'unknown');
  assert.equal((await p.lookup({turn_id:'missing'})).status,'unknown');
  if(stage==='sent') {
    const files=readdirSync(p.home,{recursive:true}).filter(path=>path.endsWith('/turn-outcomes-v1.json'));
    assert.equal(files.length,1);
    writeFileSync(join(p.home,files[0]),'{malformed');
    assert.equal((await p.lookup({turn_id:id})).status,'unknown');
  }
  assert.equal(p.modelCount(),before);
});

if (!process.argv.includes('--cron')) await fixture('stale-stop',async p=>{
  p.input('T');
  const t=await p.recv('turn_finished');
  const start=p.frames.length;
  p.input('U','APPROVE');
  const approval=await p.recv('control_request',start);
  const active=await p.recv('update_loop_status',start,f=>f.loop_status.active_run_ids.length);
  const id=active.loop_status.turn_id;
  p.input('queued');
  await p.recv('update_queue',start,f=>f.queue.some(i=>i.client_message_id==='queued'));
  const at=p.frames.length;
  const first=await abort(p,'stale',t.turn_id??'old-turn');
  assert.equal(first.aborted,unpatched);
  if (!unpatched) assert.equal(first.reason,'stale_turn');
  for (const key of ['stale','fresh']) {
    const response=await abort(p,key,t.turn_id??'old-turn');
    if (!unpatched) {
      assert.equal(response.aborted,false);
      assert.equal(response.reason,'stale_turn');
    }
  }
  if (unpatched) {
    await p.recv('stream_delta',at,interrupted);
    assert.equal((await p.recv('turn_finished',at)).stop_reason,'cancelled');
    return;
  }
  assert(id && t.turn_id && id!==t.turn_id);
  assert.equal((await p.lookup({turn_id:id})).status,'running');
  assert(!p.frames.slice(at).some(f=>interrupted(f)||f.type==='turn_finished'));
  p.cmd('input',{request_id:'answer',payload:{kind:'approval_response',request_id:approval.request_id,decision:{behavior:'allow'}}});
  assert.equal((await p.recv('input_accepted',at,f=>f.request_id==='answer')).accepted,true);
  const terminal=await p.recv('turn_finished',at,f=>f.turn_id===id);
  assert.equal(terminal.stop_reason,'end_turn');
  await p.recv('update_queue',at,f=>f.removed.some(i=>i.client_message_id==='queued'&&i.disposition==='dequeued'));
  assert(!p.frames.slice(at).some(interrupted));
});

if (!process.argv.includes('--cron')) await fixture('reused-run',async p=>{
  p.input('old');
  const old=await p.recv('turn_finished');
  await p.stop('SIGKILL'); await p.start(); await p.connect();
  const at=await attach(p);
  p.input('new','HOLD new');
  const live=await p.recv('update_loop_status',at,f=>f.loop_status.active_run_ids.includes(old.run_id));
  const id=live.loop_status.turn_id;
  const oldStop=await abort(p,'old-stop',old.turn_id??'old-turn');
  assert.equal(oldStop.aborted,unpatched);
  if (!unpatched) assert.equal(oldStop.reason,'stale_turn');
  if (!unpatched) {
    assert(id && old.turn_id && id!==old.turn_id);
    assert.equal((await p.lookup({turn_id:id})).status,'running');
    assert(!p.frames.slice(at).some(interrupted));
    assert.equal((await abort(p,'new-stop',id)).aborted,true);
  }
  const terminal=await p.recv('turn_finished',at);
  assert.equal(terminal.stop_reason,'cancelled');
  assert.equal(terminal.run_id,old.run_id);
  if (!unpatched) assert.equal(terminal.turn_id,id);
});

if (!unpatched && !process.argv.includes('--cron')) await fixture('second-stop',async p=>{
  p.input('T','HOLD second');
  const active=await p.recv('update_loop_status',0,f=>f.loop_status.active_run_ids.length);
  const id=active.loop_status.turn_id;
  assert(id);
  const answers=await Promise.all([abort(p,'first-stop',id),abort(p,'second-stop',id)]);
  for (const answer of answers) assert(answer.success && answer.aborted);
  const terminal=await p.recv('turn_finished');
  assert.equal(terminal.turn_id,id);
  assert.equal(terminal.stop_reason,'cancelled');
  await p.sync();
  assert.equal(p.frames.filter(interrupted).length,1);
  assert.equal(p.frames.filter(f=>f.type==='turn_finished').length,1);
});

if (!unpatched && !process.argv.includes('--cron')) await fixture('record-before-send',async p=>{
  p.input('crash','HOLD crash');
  const model=await p.modelAt(1);
  const active=await p.recv('update_loop_status',0,f=>f.loop_status.turn_id);
  const id=active.loop_status.turn_id;
  model.release();
  assert.deepEqual(await p.exited(),[null,'SIGKILL']);
  assert.equal(p.frames.filter(f=>f.type==='turn_finished').length,0);
  assert.equal(outcomes(p).filter(row=>row.turn_id===id&&row.stop_reason==='end_turn').length,1);
  await p.stop(); await p.start(); await p.connect(); await attach(p);
  const result=await p.lookup({turn_id:id});
  assert.equal(result.turn_id,id);
  assert.equal(result.status,'finished');
  assert.equal(result.stop_reason,'end_turn');
  assert.equal(outcomes(p).filter(row=>row.turn_id===id).length,1);
});

if (!unpatched) await fixture('cron-detached',async p=>{
  p.cmd('cron_add',{...p.runtime,request_id:'cron',name:'probe',description:'Scratch probe',cron:'* * * * *',recurring:false,prompt:'detached scheduled probe',scheduled_for:new Date(Date.now()+1500).toISOString()});
  assert((await p.recv('cron_add_response')).success);
  await p.disconnect();
  await p.modelAt(1,96000);
  let row;
  await bound((async()=>{
    for (let i=0;i<100&&!row;i++) {
      row=outcomes(p).find(r=>r.stop_reason==='end_turn');
      if (!row) await new Promise(resolve=>setTimeout(resolve,50));
    }
  })(),'detached outcome');
  assert(row?.turn_id);
  await p.connect(); await attach(p);
  const result=await p.lookup({turn_id:row.turn_id});
  assert.equal(result.status,'finished');
  assert.equal(result.turn_id,row.turn_id);
  assert.equal(result.stop_reason,'end_turn');
});
