import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {once} from 'node:events';
import {mkdtempSync, rmSync, realpathSync} from 'node:fs';
import {createServer} from 'node:http';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import test from 'node:test';
const bundle = process.env.LETTA_CLI_PATH_REAL;
for (const delivery of [false,true]) test(delivery ? 'delivery' : 'plain headless text, json and stream-json keep final answers', {skip: !bundle}, async context => {
const marker = randomUUID();
const home = mkdtempSync(join(tmpdir(), 'agent-message-'));
let decisions = 0, socket;
const busy=Promise.withResolvers(), release=Promise.withResolvers();
const provider = createServer(async (req, res) => {
  let body = '';
  for await (const chunk of req) body += chunk;
  const json = value => { res.setHeader('Content-Type','application/json'); res.end(JSON.stringify(value)); };
  if (req.url.endsWith('/models')) return json({object:'list',data:[{id:'bench-model',object:'model'}]});
  if (req.url.startsWith('/api/')) return json({models:[{name:'bench-model',context_length:128000}]});
  const {messages = [], stream} = JSON.parse(body || '{}');
  const n = ++decisions;
  if(JSON.stringify(messages.at(-1)).includes('probe-busy')) {busy.resolve();await release.promise;}
  const message = {role:'assistant',content:'DONE'};
  const finish_reason = 'stop';
  const base = {id:`chatcmpl-${n}`,model:'bench-model',created:1};

  if (!stream) return json({...base,object:'chat.completion',choices:[{index:0,message,finish_reason}]});
  res.writeHead(200,{'Content-Type':'text/event-stream'});

  for (const [delta,finish] of [[message,null],[{},finish_reason]]) {
    res.write(`data: ${JSON.stringify({...base,object:'chat.completion.chunk',choices:[{index:0,delta,finish_reason:finish}]})}\n\n`);
  }
  res.end('data: [DONE]\n\n');
});
provider.listen(0,'127.0.0.1');
await once(provider,'listening');
const opts = {cwd:home, stdio:delivery ? ['pipe','pipe','pipe','ipc'] : 'pipe', env:{
  HOME:home, PATH:process.env.PATH, LETTA_LOCAL_BACKEND_EXPERIMENTAL:'1', LETTA_LOCAL_BACKEND_DIR:join(home,'state'),
  LETTA_CLI_PATH_REAL:bundle, DISABLE_AUTOUPDATER:'1', NODE_OPTIONS:`--import=${new URL(delivery ? './agent-message-probe.mjs' : '../letta-code-patch-register.mjs',import.meta.url)}`,
  OLLAMA_BASE_URL:`http://127.0.0.1:${provider.address().port}/v1`, LETTA_DISABLE_TELEMETRY:'1',
}};
const child = spawn(process.execPath,[bundle,'server','--listen'],opts);
if(delivery)child.stderr.pipe(process.stderr);
const frames=[];
const send = data => socket.send(JSON.stringify(data));
let timer, worker;
try {
await new Promise((resolve,reject)=>{
 timer=setTimeout(()=>reject(Error(`no answer frames (${decisions} model calls)`)),240000);
 const connect = chunk=>{
 const url=String(chunk).match(/Listening on (ws:\/\/127\.0\.0\.1:\d+)/);
 if(!url || socket)return;
 socket=new WebSocket(url[1]+'/ws');
 socket.onopen=()=>send({type:'runtime_start',request_id:'setup',create_agent:{body:{name:'probe',model:'ollama/bench-model'}},create_conversation:{body:{}},mode:'unrestricted'});
 socket.onmessage=async ({data})=>{
 const m=JSON.parse(data);frames.push(m);
 if(m.type==='runtime_start_response'){
 if(!m.success)return reject(Error(data));
 try {
 if(delivery){await exercise(context,{home,child,runtime:m.runtime,frames,url:url[1],busy,release});resolve();return;}
 for (const format of ['text','json','stream-json']) {
   worker=spawn(process.execPath,[bundle,'--backend','local','-p','--conv',m.runtime.conversation_id,'--output-format',format,marker],opts);
   let answer='';
   worker.stdout.on('data', chunk=>answer+=chunk);
   worker.stderr.pipe(process.stderr);
   worker.stdin.end();
   assert.equal((await once(worker,'exit'))[0],0);
   assert.match(answer,/DONE/,format+': '+answer);
   if (format === "json") assert.match(JSON.parse(answer).result, /DONE/);
   if (format === "stream-json") {
     const frames = answer.trim().split("\n").map(line => JSON.parse(line));
     assert.match(frames.find(frame => frame.type === "result")?.result, /DONE/);
   }
 }
 resolve();
 } catch(error){reject(error);}
 }
 };
 };
 child.stdout.on('data',connect);child.stderr.on('data',connect);
});
assert(decisions>0);
}finally{
clearTimeout(timer);socket?.close();await Promise.all([worker,child].filter(p=>p&&p.exitCode===null&&!p.signalCode).map(p=>{const exited=once(p,"exit");p.kill("SIGKILL");return exited;}));provider.close();rmSync(home,{recursive:true,force:true});
}
});
import * as routing from '../letta-code-patch-loader.mjs';
test('busy and idle subagents retain headless ownership',async()=>{
 for(const busy of [true,false]) assert.equal(await routing.lcpTarget({retrieveConversation:async()=>({is_subagent:true, busy, agent_id:'a'})},{conversationId:'c'}),null);
});
test('default worker ownership', async () => {
  for (const busy of [true, false]) {
    const backend = { retrieveAgent: async () => ({busy, tags:['role:subagent','git-memory-enabled']}) };
    assert.equal(await routing.lcpTarget(backend, {agentId:'a',conversationId:'default'}), null);
  }
});

import {readFileSync} from 'node:fs';
test('permission parity', {skip:!bundle}, () => {
  const raw = readFileSync(bundle, 'utf8');
  assert.match(raw, /var DEFAULT_PERMISSION_MODE = "unrestricted"/);
  assert.match(raw, /function createDefaultPermissionModeState\(\) \{\s*return \{\s*mode: permissionMode.getMode\(\)/);
  assert.match(raw, /const configuredMode = await loadPermissionMode\(options.workingDirectory\)/);
  for (const expected of ['unrestricted','acceptEdits']) {
    for (const actual of ['unrestricted','acceptEdits']) {
      assert.equal(routing.lcpModeMatches({'x-turn-mode':expected}, actual), expected === actual);
    }
  }
});

import {EventEmitter} from 'node:events';
import {existsSync,statSync} from 'node:fs';
import {dirname} from 'node:path';
test('private socket generations', async () => {
  const root = mkdtempSync(join(tmpdir(),'turn-test-'));
  const first = new EventEmitter(), second = new EventEmitter();
  const open = owner => routing.lcpMessageEndpoint({owner,upgrade(){}},root,createServer);
  const current = () => routing.lcpMessageEndpoint(null,root);
  try {
    await open(first);
    const old = await current();
    assert(!old.startsWith(root));
    assert.equal(statSync(dirname(old)).mode & 0o777,0o700);
    await open(second);
    const next = await current();
    assert.notEqual(next,old);
    assert(existsSync(old));
    first.emit('close');
    assert.equal(await current(),next);
    assert(!existsSync(old));
    second.emit('close');
    assert(!existsSync(next));
    await assert.rejects(current());
  } finally {
    first.emit('close'); second.emit('close'); rmSync(root,{recursive:true,force:true});
  }
});
test('malformed frames ignored', () => {
  for (const frame of ['{', 'null', '\u0000']) assert.equal(routing.lcpReadFrame(Buffer.from(frame)), null);
  assert.equal(routing.lcpReadFrame('{}').type, undefined);
});

import {writeFileSync} from 'node:fs';
import {setTimeout as pause} from 'node:timers/promises';
/** Sends messages through the running App Server [server] and reads what its transcript holds afterwards. */
async function exercise(context, server) {
  const {home, child, runtime, frames, url, busy, release} = server;
  const attempts=[];
  child.on('message',m=>{if(m.attempt)attempts.push(m);});
  const send = (message, args={}) => new Promise(resolve=>{
    const id=randomUUID();
    const onReply=m=>{if(m.id===id){child.off('message',onReply);resolve(m);}};
    child.on('message',onReply);
    child.send({id,sender:{agentId:'agent-'+id,conversationId:'local-conv-'+id,workingDirectory:home},args:{message,conversation_id:runtime.conversation_id,...args}});
  });
  const transcript=()=>{
    const path=join('state','conversations',Buffer.from('conversation:'+runtime.conversation_id).toString('base64url'),'messages.jsonl');
    if(!existsSync(join(home,path)))return [];
    return readFileSync(join(home,path),'utf8').trim().split('\n').filter(Boolean).map(line=>JSON.parse(line).message).filter(Boolean);
  };
  const check=async (n,turns=n)=>{
    for(let i=0;i<100 && frames.filter(m=>m.type==='turn_finished').length<turns;i++)await pause(50);
    const rows=transcript();
    assert.equal(rows.filter(m=>m.role==='user').length,n);
    assert.equal(rows.filter(m=>m.role==='assistant').length,turns);
    return JSON.stringify(rows);
  };
  const file=join(home,'attached.txt');writeFileSync(file,'test attachment');
  await context.test('inside server, file and reply address', async()=>{
  const first=await send('probe-first',{file_paths:[file]});
  assert.equal(first.status,'queued',JSON.stringify(first));
  const rows=await check(1);
  assert(rows.includes(file));assert(rows.includes('local-conv-'+first.id));
  assert(frames.some(f=>JSON.stringify(f).includes('DONE')));
  });
  let count=1;
  for (const [kind,status,launches,delivered] of [
    ['before','spawned',1,0], ['unknown','submission_failed',0,0],
    ['refuse','error',0,0], ['lost','queued',0,1], ['gone','unconfirmed',0,1],
  ]) await context.test(kind,async()=>{
    const name='probe-'+kind;
    const result=await send(name,kind==='unknown'?{conversation_id:'local-conv-'+randomUUID()}:{});
    assert.equal(result.status,status,JSON.stringify(result));
    assert.equal(result.launches,launches);
    count+=delivered;
    const rows=await check(count);
    assert.equal(rows.split(name).length-1,delivered);
    if(kind==='lost') {
      const ids=attempts.filter(a=>a.text.endsWith(name)).map(a=>a.attempt);
      assert.equal(ids.length,2);assert.equal(ids[0],ids[1]);
    }
  });
  await context.test('simultaneous',async()=>{
    const both=await Promise.all(['probe-left','probe-right'].map(msg=>send(msg)));
    assert.deepEqual(both.map(r=>r.status),['queued','queued']);
    const rows=await check(count+=2);
    for(const token of ['probe-left','probe-right'])assert.equal(rows.split(token).length,2);
  });
  await context.test('busy order', async()=>{
    assert.equal((await send('probe-busy')).status,'queued');
    await busy.promise;
    try {
      for(const marker of ['probe-next','probe-last'])assert.equal((await send(marker)).status,'queued');
    } finally {release.resolve();}
    // The queue groups both waiting user messages into one follow-up turn.
    count+=3;
    const rows=await check(count,count-1);
    assert(rows.indexOf('probe-busy')<rows.indexOf('probe-next'));
    assert(rows.indexOf('probe-next')<rows.indexOf('probe-last'));
  });
  await context.test('late client', async()=>{
    await check(count,count-1);
    const late=new WebSocket(url+'/ws');
    try {
      await once(late,'open');
      const page=new Promise(resolve=>{late.onmessage=({data})=>{
        const frame=JSON.parse(data);
        if(frame.request_id==='late')resolve(frame);
      };});
      late.send(JSON.stringify({type:'conversation_messages_list',request_id:'late',conversation_id:runtime.conversation_id}));
      const result=await page;
      assert.equal(result.success,true);
      assert.equal(result.messages.filter(m=>m.message_type==='user_message').length,count);
      assert.equal(result.messages.filter(m=>m.message_type==='assistant_message').length,count-1);
    }finally{late.close();}
  });
  // letta-mobile-f8z60: the sender hangs up once its input is accepted, and the server cancels a turn nobody watches.
  await context.test('conversation nobody watches takes the stock launch', async()=>{
    const visitor=new WebSocket(url+'/ws');
    await once(visitor,'open');
    const opened=new Promise(resolve=>{visitor.onmessage=({data})=>{
      const frame=JSON.parse(data);
      if(frame.type==='runtime_start_response'&&frame.request_id==='visit')resolve(frame);
    };});
    visitor.send(JSON.stringify({type:'runtime_start',request_id:'visit',agent_id:runtime.agent_id,create_conversation:{body:{}},mode:'unrestricted'}));
    const unwatched=(await opened).runtime;
    assert.notEqual(unwatched.conversation_id,runtime.conversation_id);
    const watched=await send('probe-visited',{conversation_id:unwatched.conversation_id});
    assert.equal(watched.status,'queued',JSON.stringify(watched));
    visitor.close();await once(visitor,'close');await pause(500);
    const result=await send('probe-unwatched',{conversation_id:unwatched.conversation_id});
    assert.equal(result.status,'spawned',JSON.stringify(result));
    assert.equal(result.launches,1);
  });
}
