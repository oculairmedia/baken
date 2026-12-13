import { readFileSync, writeFileSync, renameSync } from 'node:fs';
import { join } from 'node:path';

export function eligible(record) {
  return record && !record.hidden && !record.archived && !record.is_subagent && !record.agent_free &&
    !record.parent_agent_id && !record.parent_conversation_id && !record.forked_from &&
    !record.lane && (!record.tags || (Array.isArray(record.tags) && !record.tags.some(t => String(t).startsWith('lane:')))) &&
    (!record.conversation_class || record.conversation_class === 'interactive');
}

// Only the ordinary create path issues a receipt. The native fork path copies history,
// but does not copy the receipt. Unknown legacy origins are never inferred from timestamps.
export function interactiveRoots(directory) {
  const cache = new Map();
  const path = agent => join(directory, `roots-${Buffer.from(agent).toString('base64url')}.json`);
  function load(agent) {
    if (!cache.has(agent)) {
      let rows = [];
      if (directory) {
        try { rows = JSON.parse(readFileSync(path(agent), 'utf8')); }
        catch (error) { if (error.code !== 'ENOENT') throw error; }
      }
      cache.set(agent, rows);
    }
    return cache.get(agent);
  }
  function update(record, active) {
    const {agent_id:agent, id, created_at:created} = record;
    if (!agent || !id || !created || !eligible(record)) return;
    const rows = load(agent);
    if (active && !rows.some(r => r.id === id && r.created === created)) return;
    const next = [{id, created, active}, ...rows.filter(r => r.id !== id)].slice(0, 256);
    if (directory) {
      const file = path(agent);
      writeFileSync(file + '.tmp', JSON.stringify(next), {mode:0o600});
      renameSync(file + '.tmp', file);
    }
    cache.set(agent, next);
  }
  return {
    created(record, body) { if (eligible(body)) update(record, false); },
    sent(record, otid) { if (/^cm-(android|desktop|web)-[a-f0-9-]+$/i.test(otid)) update(record, true); },
    recent(agent) { return load(agent).filter(r => r.active); },
  };
}
