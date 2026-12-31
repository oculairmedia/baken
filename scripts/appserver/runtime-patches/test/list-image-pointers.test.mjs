import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { patchLettaCodeSourceForTest } from '../letta-code-patch-loader.mjs';

test('pinned list response never skips a row and only shortens requested images', {skip: !process.env.LETTA_CLI_PATH_REAL}, () => {
  const source = patchLettaCodeSourceForTest(readFileSync(process.env.LETTA_CLI_PATH_REAL, 'utf8'));
  const expression = source.match(/messages: (\(function __lcpListImages[\s\S]*?),\n        next_before:/);
  assert.ok(expression);
  const list = new Function('page', 'parsed', `return ${expression[1]}`);
  const image = data => ({type:'image', source:{media_type:'image/png', type:'base64', data}});
  const messages = Array.from({length:20}, (_, id) => ({id:String(id), content:[image('AAAA'),image('A'.repeat(2000000 + id*88000))]}));
  messages[0].tool_return = [image('A'.repeat(20000))];
  assert.equal(list({messages}, {}), messages);
  const page = list({messages}, {query:{lcp_inline_image_limit:16384}});
  assert.deepEqual(page.map(m => m.id), messages.map(m => m.id));
  assert.deepEqual(page[0].content[0], messages[0].content[0]);
  assert.equal(page[0].tool_return[0].lcp_image.message_id, '0');
  assert.ok(JSON.stringify(page).length < 20000);
});
