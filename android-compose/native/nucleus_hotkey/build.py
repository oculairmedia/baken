#!/usr/bin/env python3
"""Build the pinned Linux hotkey JNI; never edit Maven caches or host libraries."""
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shlex
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import zipfile

HERE = Path(__file__).resolve().parent
MEMBER = 'nucleus/native/linux-x64/libnucleus_global_hotkey.so'
PROVENANCE = 'META-INF/letta/nucleus-hotkey.json'
EXIT_MARKER = re.compile(r'^LETTA_EXIT=(\d+)$', re.M)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def download(url, attempts=5, pause=time.sleep):
    """Reads url, trying again while the server is busy or the connection breaks; the caller checks the content."""
    for attempt in range(1, attempts + 1):
        try:
            with urllib.request.urlopen(url, timeout=60) as response:
                return response.read()
        except (urllib.error.URLError, TimeoutError, ConnectionError) as error:
            code = getattr(error, 'code', None)
            # A wrong address or a refusal does not get better by asking again.
            permanent = code is not None and code < 500 and code != 429
            if permanent or attempt == attempts:
                raise
            print(f'Download attempt {attempt} of {attempts} failed ({error}); trying again', file=sys.stderr, flush=True)
            pause(2 ** attempt)


def fetch_sources(work, pins):
    base = f'https://raw.githubusercontent.com/NucleusFramework/Nucleus/{pins["commit"]}/'
    for name, expected in pins['files'].items():
        data = download(base + name)
        require(sha256(data) == expected, f'Source checksum mismatch: {name}')
        target = work / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
    require((work / 'LICENSE').read_bytes() == (HERE / 'LICENSE').read_bytes(), 'License mismatch')


def compiler_args(jdk, source):
    # Same headers, flags and links as the checksum-verified upstream build.sh.
    # Do not execute that script: its final step deletes a user's native cache.
    headers = Path(jdk) / 'include'
    require((headers / 'jni.h').is_file(), 'JNI headers missing')
    flags = subprocess.check_output(['pkg-config', '--cflags', 'gio-2.0'], text=True)
    libs = subprocess.check_output(['pkg-config', '--libs', 'gio-2.0'], text=True)
    return (['gcc', '-fPIC', '-I' + str(headers), '-I' + str(headers / 'linux'), '-I' + str(source)] +
            shlex.split(flags) + ['-Os', '-flto', '-fvisibility=hidden',
                                 '-Wl,--gc-sections', '-Wl,--strip-all']), ['-lX11', '-lpthread'] + shlex.split(libs)


def regression(work, compiler, links, patched):
    executable = work / ('patched-test' if patched else 'upstream-test')
    subprocess.run(compiler + ['-o', str(executable), str(HERE / 'handler_test.c')] + links, check=True)
    # xvfb-run can fail tearing down its temporary directory after the program has exited, and then
    # returns its own status; the program reports its own so that error cannot mask the result.
    result = subprocess.run(['xvfb-run', '-a', 'sh', '-c', '"$0"; printf \'\\nLETTA_EXIT=%s\\n\' "$?"',
                             str(executable)], text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=30)
    print(result.stdout, end='', flush=True)
    code = program_exit(result.stdout)
    if patched:
        require(code == 0, 'Patched handler regression failed')
    else:
        require(code == 42 and 'LOST_HANDLER: successful grab' in result.stdout,
                'Unpatched control did not reproduce handler loss')


def program_exit(output):
    """The exit status the regression program reported; absent when the display never started."""
    codes = EXIT_MARKER.findall(output)
    require(codes, 'Regression program did not report an exit status')
    return int(codes[-1])


def write_jar(upstream, output, native, metadata):
    with zipfile.ZipFile(upstream) as original, zipfile.ZipFile(output, 'w') as derived:
        names = original.namelist()
        require(names.count(MEMBER) == 1, 'Expected exactly one upstream Linux x64 hotkey member')
        require(len(names) == len(set(names)), 'Duplicate upstream JAR entries')
        require(not any(n.upper().endswith(('.SF', '.RSA', '.DSA')) for n in names), 'Signed JAR needs explicit handling')
        for entry in original.infolist():
            derived.writestr(entry, native if entry.filename == MEMBER else original.read(entry))
        derived.writestr(PROVENANCE, json.dumps(metadata, sort_keys=True) + '\n')
        derived.writestr('META-INF/letta/Nucleus-LICENSE.txt', (HERE / 'LICENSE').read_bytes())
    # All bytecode and other platforms' members must remain byte-identical.
    with zipfile.ZipFile(upstream) as original, zipfile.ZipFile(output) as derived:
        for name in original.namelist():
            if name != MEMBER:
                require(original.read(name) == derived.read(name), f'Unexpected changed JAR member: {name}')


def verify_jar(jar, pins, native=None):
    """Verifies the patched hotkey provenance in [jar]. [native] is the shipped library's bytes when the
    packager unpacked it out of the JAR (Nucleus 3's merged jar); otherwise the JAR's own member is checked."""
    with zipfile.ZipFile(jar) as archive:
        if native is None:
            require(archive.namelist().count(MEMBER) == 1, 'Duplicate hotkey native member')
            native = archive.read(MEMBER)
        else:
            require(MEMBER not in archive.namelist(), 'Hotkey native both inside the JAR and unpacked')
        metadata = json.loads(archive.read(PROVENANCE))
        require(metadata['commit'] == pins['commit'] and metadata['version'] == pins['version'], 'Hotkey pin mismatch')
        require(metadata['upstream_jar_sha256'] == pins['jar_sha256'], 'Hotkey upstream JAR mismatch')
        require(metadata['patch_sha256'] == sha256((HERE / 'preserve-xerror-handler.patch').read_bytes()),
                'Hotkey patch mismatch')
        require(metadata['source_sha256'] == pins['patched_source_sha256'], 'Patched hotkey source mismatch')
        require(metadata['native_sha256'] == sha256(native), 'Hotkey native checksum mismatch')
        require(archive.read('META-INF/letta/Nucleus-LICENSE.txt') == (HERE / 'LICENSE').read_bytes(),
                'Packaged hotkey license mismatch')
        return metadata


def build(upstream, output, jdk):
    require(platform.system() == 'Linux' and platform.machine() == 'x86_64', 'Linux x86-64 build required')
    pins = json.loads((HERE / 'pins.json').read_text())
    require(sha256(upstream.read_bytes()) == pins['jar_sha256'], 'Upstream hotkey JAR checksum mismatch')
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='hotkey-', dir=output.parent) as temporary:
        work = Path(temporary)
        fetch_sources(work, pins)
        source = work / 'global-hotkey/src/main/native/linux'
        compiler, links = compiler_args(jdk, source)
        regression(work, compiler, links, patched=False)
        subprocess.run(['patch', '--batch', '--fuzz=0', '-p1', '-i', str(HERE / 'preserve-xerror-handler.patch')],
                       cwd=work, check=True)
        require(sha256((source / 'nucleus_global_hotkey_linux.c').read_bytes()) == pins['patched_source_sha256'],
                'Patched source checksum mismatch')
        regression(work, compiler, links, patched=True)
        native = work / 'libnucleus_global_hotkey.so'
        subprocess.run(compiler + ['-shared', '-o', str(native), str(source / 'nucleus_global_hotkey_linux.c')] + links,
                       check=True)
        metadata = dict(version=pins['version'], commit=pins['commit'], upstream_jar_sha256=pins['jar_sha256'],
                        patch_sha256=sha256((HERE / 'preserve-xerror-handler.patch').read_bytes()),
                        source_sha256=sha256((source / 'nucleus_global_hotkey_linux.c').read_bytes()),
                        native_sha256=sha256(native.read_bytes()))
        derived = work / output.name
        write_jar(upstream, derived, native.read_bytes(), metadata)
        verify_jar(derived, pins)
        os.replace(derived, output)
        print('Built and verified Linux hotkey:', json.dumps(metadata, sort_keys=True), flush=True)


if __name__ == '__main__':
    build(Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve(), sys.argv[3])
