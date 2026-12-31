// Child-only hook. Exercise the real tool inside an isolated App Server, including
// admission and persistence. Only intercept detached launch and selected transport events.
import {registerHooks} from 'node:module';
import {pathToFileURL} from 'node:url';
import {patchLettaCodeSourceForTest} from '../letta-code-patch-loader.mjs';

function probe() {
  process.on('message', async ({id, sender, args}) => {
    init_send_agent_message();
    let launches = 0;
    const result = await runWithRuntimeContext(sender, () => send_agent_message(args, {
      spawnLocal: () => { launches++; },
    }));
    process.send({id, launches, ...JSON.parse(result.content)});
  });
}

registerHooks({load(url, context, next) {
  const result = next(url,context);
  if (url !== pathToFileURL(process.env.LETTA_CLI_PATH_REAL).href) return result;
  const source = patchLettaCodeSourceForTest(result.source.toString())
    .replace('  const until = Date.now() + 30000;', `
      const until = Date.now() + (text.endsWith('probe-gone') ? 1500 : 30000);
      let attempts = 0;`)
    .replace("const headers = {'x-turn-agent':agentId,","if(text.endsWith('probe-before')) endpoint += '-gone'; const headers = {'x-turn-agent':agentId,")
    .replace('        ws.send(input);', `
      process.send({attempt: id, text});
      attempts++;
      ws.send(input);`)
    .replace('        const frame = lcpReadFrame(data);', `
      const frame = lcpReadFrame(data);
      if (frame?.type === 'input_accepted' && frame.request_id === id) {
        if (text.endsWith('probe-lost') && attempts === 1) return ws.terminate();
        if (text.endsWith('probe-gone')) return ws.terminate();
      }`)
    .replace('  const inputPayload = parsed.payload;\n  if (inputPayload.kind !== \"create_message\") {', `
      if (JSON.stringify(parsed.payload).includes('probe-refuse')) {
        acknowledgeInput2(false, 'Test refusal'); return;
      }
      const inputPayload = parsed.payload;\n  if (inputPayload.kind !== "create_message") {`);
  return {...result,source: source + `\n(${probe})();\n`};
}});
