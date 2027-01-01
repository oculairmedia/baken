"""Drive the real composer on a private sway output. Never submit a message."""
import base64
import json
import os
from datetime import datetime, timezone
import subprocess as sp
import sys
import time
from pathlib import Path

from virtual_pointer import Pointer

# The output scale wayland-click.sh gives sway: pictures are in real pixels, clicks in logical ones.
SCALE = 1.78


def seed_chat(home):
    """Write desktop LOCAL settings and the local backend's base64url-keyed records."""
    def key(value):
        return base64.urlsafe_b64encode(value.encode()).decode().rstrip('=')

    root = home / '.baken'
    root.mkdir()
    (root / 'desktop-settings.properties').write_text(
        'letta.config.id=desktop-local\nletta.config.mode=LOCAL\nletta.config.serverUrl=\n')
    backend = root / 'local-backend'
    agent = 'agent-local-8227ade5-5082-49d8-b668-ebeb43ecaf39'
    chat = 'local-conv-89e9064c-a684-4bd6-b19c-554c56d4bc89'
    now = datetime.now(timezone.utc).isoformat(timespec='milliseconds').replace('+00:00', 'Z')
    agents = backend / 'agents'
    agents.mkdir(parents=True)
    (agents / (key(agent) + '.json')).write_text(json.dumps({
        'id': agent, 'name': 'Fixture', 'system': '', 'tags': [], 'model': 'openai/gpt-6.2-sol',
        'model_settings': {'provider_type': 'openai', 'context_window_limit': 200000, 'max_tokens': 128000}}))
    folder = backend / 'conversations' / key('conversation:' + chat)
    folder.mkdir(parents=True)
    (folder / 'conversation.json').write_text(json.dumps({
        'id': chat, 'agent_id': agent, 'archived': False, 'summary': 'Lighthouse',
        'created_at': now, 'updated_at': now, 'in_context_message_ids': []}))
    (folder / 'manifest.json').write_text(json.dumps({
        'schema_version': 2, 'message_format': 'pi-session-entry-jsonl', 'provider_stack': 'pi-ai', 'created_at': now}))


def read_screen(out, name):
    shot = sp.check_output(['grim', '-'])
    (out / (name + '.png')).write_bytes(shot)
    return read_text(shot)


def read_text(shot, *options):
    """Full-contrast grey first: tesseract loses a bright menu over the darkened page otherwise."""
    grey = sp.check_output(['convert', 'png:-', '-colorspace', 'Gray', '-auto-level', 'png:-'], input=shot)
    env = dict(os.environ, OMP_THREAD_LIMIT='1')
    return sp.check_output(['tesseract', 'stdin', 'stdout', '--psm', '11', *options], input=grey, env=env, timeout=60).decode().lower()


def menu_visible(text):
    return 'attach image' in text or 'open canvas' in text


def verdict(before, opened, closed):
    if 'message' not in before or menu_visible(before):
        return 'environment: composer not established'
    if not menu_visible(opened):
        return 'fail: add menu invisible'
    if menu_visible(closed) or 'message' not in closed:
        return 'fail: scrim click did not restore composer'
    return 'pass'


def word_centres(shot):
    """Each word tesseract reads on the picture, with the middle of its box in logical pixels."""
    centres = {}
    for row in read_text(shot, 'tsv').splitlines()[1:]:
        cells = row.split('\t')
        x, y, w, h = map(int, cells[6:10])
        centres[cells[-1]] = (round((x + w / 2) / SCALE), round((y + h / 2) / SCALE))
    return centres


def open_chat(out, click):
    """Home also has a Message field, so open the seeded chat by its title. Returns the screen's text if it never shows."""
    deadline = time.monotonic() + 45
    while True:
        time.sleep(1)
        shot = sp.check_output(['grim', '-'])
        (out / 'home.png').write_bytes(shot)
        centres = word_centres(shot)
        if 'lighthouse' in centres:
            click(*centres['lighthouse'])
            time.sleep(2)
            return None
        if time.monotonic() > deadline:
            return read_text(shot)
        if 'retry' in centres:
            click(*centres['retry'])


def run(out):
    pointer = Pointer()

    def click(x, y):
        pointer.click(x, y)
        time.sleep(1.2)

    seen = open_chat(out, click)
    if seen is not None:
        print('environment: Lighthouse chat not found; saw:', seen)
        return 2
    results = []
    for name, x in [('wide', 557), ('narrow', 131)]:
        if name == 'narrow':
            sp.run(['swaymsg', 'output HEADLESS-1 mode 1068x1776 scale 1.78'], check=True)
            time.sleep(2)
        before = read_screen(out, name + '-before')
        click(x, 944)
        opened = read_screen(out, name + '-menu')
        click(700, 160)
        time.sleep(1)
        result = verdict(before, opened, read_screen(out, name + '-closed'))
        print(name, result, flush=True)
        results.append(result)
    return 1 if any(r.startswith('fail') for r in results) else 2 if 'pass' not in results or len(set(results)) > 1 else 0


if __name__ == '__main__':
    try:
        if sys.argv[1] == '--seed':
            seed_chat(Path.home())
            sys.exit(0)
        sys.exit(run(Path(sys.argv[1])))
    except (OSError, sp.SubprocessError) as error:
        print('environment:', error)
        sys.exit(2)
