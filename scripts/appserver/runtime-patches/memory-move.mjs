import { lstat, realpath } from 'node:fs/promises';
import { join, resolve } from 'node:path';

const refused = error => ({ success: false, error });

function validPath(path) {
  return typeof path === 'string' && path.endsWith('.md') &&
    path.split('/').every(part => /^[\p{L}\p{N}_][\p{L}\p{N}_. -]*$/u.test(part)) &&
    (!path.startsWith('system/') || path.split('/').length === 2);
}

async function inspect(root, path) {
  const parts = path.split('/');
  const file = parts.pop();
  let parent = root;
  for (const part of parts) {
    parent = join(parent, part);
    if (!(await lstat(parent)).isDirectory()) throw new Error('invalid_path');
  }
  return lstat(join(parent, file)).catch(error => {
    if (error.code !== 'ENOENT') throw error;
    return null;
  });
}

/** Called only with the server's scoped checkout and its existing memory operation lock. */
export async function moveMemory(request, { agentId, root, withMemoryOperation, runGit }) {
  const { from, to, expected_head: head } = request;
  if (!agentId || request.agent_id !== agentId) return refused('forbidden');
  if (!validPath(from) || !validPath(to) || from.startsWith('system/') === to.startsWith('system/') ||
      from.split('/').at(-1) !== to.split('/').at(-1)) return refused('invalid_path');
  const git = async (...args) => (await runGit(root, ['--literal-pathspecs', ...args])).stdout.trim();
  return withMemoryOperation(root, async () => {
    try {
      if (await realpath(root) !== resolve(root) || await git('rev-parse', '--show-toplevel') !== resolve(root)) {
        return refused('invalid_path');
      }
      if (await git('rev-parse', 'HEAD') !== head) return refused('stale');
      if (await inspect(root, to)) return refused('occupied');
      const source = await inspect(root, from);
      if (!source?.isFile() || source.nlink !== 1) return refused('invalid_path');
      await git('ls-files', '--error-unmatch', '--', from);
      if (await git('status', '--porcelain', '--untracked-files=no')) return refused('dirty');
    } catch {
      return refused('invalid_path');
    }
    try {
      await git('mv', '--', from, to);
      await git('commit', '--only', '-m', 'Change memory context placement', '--', from, to);
      return { success: true, path: to, sha: await git('rev-parse', 'HEAD') };
    } catch {
      try {
        if (await git('rev-parse', 'HEAD') !== head) return refused('recovery_required');
        if (!await inspect(root, from)) await git('mv', '--', to, from);
        if (await git('status', '--porcelain', '--', from, to)) return refused('recovery_required');
        return refused('commit_failed');
      } catch {
        return refused('recovery_required');
      }
    }
  });
}
