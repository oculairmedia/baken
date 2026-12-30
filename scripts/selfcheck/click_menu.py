"""Drive the real composer on a private sway output. Never submit a message."""
import os
import subprocess as sp
import sys
import time
from pathlib import Path

from virtual_pointer import Pointer


def read_screen(out, name):
    shot = sp.check_output(['grim', '-'])
    (out / (name + '.png')).write_bytes(shot)
    return read_text(shot)


def read_text(shot):
    """Full-contrast grey first: tesseract loses a bright menu over the darkened page otherwise."""
    grey = sp.check_output(['convert', 'png:-', '-colorspace', 'Gray', '-auto-level', 'png:-'], input=shot)
    env = dict(os.environ, OMP_THREAD_LIMIT='1')
    return sp.check_output(['tesseract', 'stdin', 'stdout', '--psm', '11'], input=grey, env=env, timeout=60).decode().lower()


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


def run(out):
    pointer = Pointer()

    def click(x, y):
        pointer.click(x, y)
        time.sleep(1.2)

    time.sleep(5)
    click(701, 340)
    click(750, 360)
    time.sleep(4)
    click(30, 966)
    click(565, 510)
    click(1100, 510)
    sp.run(['wtype', 'Fixture'], check=True)
    click(1380, 175)
    time.sleep(5)
    click(860, 560)
    click(400, 123)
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
        sys.exit(run(Path(sys.argv[1])))
    except (OSError, sp.SubprocessError) as error:
        print('environment:', error)
        sys.exit(2)
