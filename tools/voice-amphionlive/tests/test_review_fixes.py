"""Robustness regressions found in review of the AmphionLive plugin (one test per defect, each written red first)."""
from __future__ import annotations

import asyncio
import base64
import os
import pathlib
import stat
import subprocess

import pytest

from amphion_plugin.audio import AudioError, ogg_page_granules
from amphion_plugin.config import Config
from tests.conformance import check_invariants, check_shapes
from tests.conftest import Host, open_call, open_frame
from tests.fake_amphion import FakeAmphion

ROOT = pathlib.Path(__file__).resolve().parents[1]


# ---------------------------------------------------------------- audio.py: truncated Ogg pages
@pytest.mark.parametrize("data", [
    b"OggS" + b"\x00" * 22 + b"\x01\xff",      # segment table says 255 body bytes, none present
    b"OggS\x00\x00",                           # header cut inside the fixed part
    b"OggS" + b"\x00" * 22 + b"\x03\x01",      # segment table cut short
], ids=["body-missing", "header-cut", "segment-table-cut"])
def test_ogg_page_granules_rejects_a_truncated_page(data):
    with pytest.raises(AudioError):
        ogg_page_granules(data)


# ---------------------------------------------------------------- config.py: open wait >= setup budget
def test_open_wait_below_the_setup_budget_is_refused_for_direct_construction():
    with pytest.raises(ValueError, match="open_wait_ms"):
        Config(open_wait_ms=1)


def test_open_wait_below_the_setup_budget_is_refused_from_the_environment(monkeypatch):
    monkeypatch.setenv("AMPHION_OPEN_WAIT_MS", "1")
    with pytest.raises(ValueError, match="open_wait_ms"):
        Config.from_env()


def test_open_wait_equal_to_the_setup_budget_is_accepted():
    assert Config(open_wait_ms=8000, setup_timeout_ms=8000).open_wait_ms == 8000


# ---------------------------------------------------------------- session.open field types -> invalid_session_open
async def failed_open(call, fake, **over):
    h = await call()
    await h.send(open_frame(**over))
    await h.wait_closed()
    err = h.of("error")[0]["error"]
    assert (err["code"], err["fatal"], err["retryable"]) == ("invalid_session_open", True, False), err
    assert h.of("ended")[0]["reason"] == "setup_failed" and fake.start_frames == []
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []
    return err


@pytest.mark.parametrize("context", [
    {"summary": 123, "recent_turns": []},
    {"summary": ["a"], "recent_turns": []},
    {"recent_turns": "text"},
    {"recent_turns": [5]},
    {"recent_turns": [{"role": "user", "text": 5}]},
    {"recent_turns": [{"role": "user"}]},
    ["not", "an", "object"],
    "context",
])
async def test_malformed_context_is_invalid_session_open(call, fake, context):
    err = await failed_open(call, fake, context=context)
    assert err["detail"] == {"field": "context"}


@pytest.mark.parametrize("context", [
    {"recent_turns": []},
    {"summary": "s", "recent_turns": [{"role": "user", "text": "hi"}, {"role": "assistant", "text": "yo"}]},
    {"summary": None, "recent_turns": []},
    {"summary": "only a summary"},
], ids=["empty-history", "summary-and-turns", "null-summary", "summary-only"])
async def test_valid_context_shapes_still_pass(call, fake, context):
    h = await call()
    await h.send(open_frame(context=context))
    await h.expect("session.ready")


async def test_end_with_a_non_string_reason_is_unknown_not_a_crash(call, fake):
    h = await open_call(call, fake)
    await h.send({"type": "end", "reason": ["client_end"]})
    assert (await h.expect("ended"))["reason"] == "unknown" and not h.of("error")


@pytest.mark.parametrize("field,value", [
    ("voice", ["serena"]), ("voice", "serena"), ("voice", 7),
    ("opening", "hello"), ("opening", ["x"]),
    ("tools", 5), ("tools", "delegate_to_chat"), ("tools", {"name": "delegate_to_chat"}),
])
async def test_non_object_session_open_fields_are_invalid_session_open(call, fake, field, value):
    over = {field: value}
    if field == "opening":
        over["extensions"] = ["input_control"]
    if field == "tools":
        over["extensions"] = ["tools"]
    err = await failed_open(call, fake, **over)
    assert err["detail"] == {"field": field}


async def test_non_list_contract_versions_do_not_crash_the_handshake(call):
    h = await call(handshake=False)
    await h.send({"type": "hello", "contract_versions": 1})
    await h.wait_closed()
    assert h.of("error")[0]["error"]["code"] == "unsupported_contract_version"


# ---------------------------------------------------------------- malformed frames from the model must never hang a call
@pytest.mark.parametrize("raw", ["not-json", "[]", "7", "null"], ids=["text", "array", "number", "null"])
async def test_malformed_upstream_setup_frame_is_a_typed_error_not_a_hang(plugin_factory, raw):
    async with FakeAmphion(user_asr=True, pre_ready=[raw]) as odd:
        _, url = await plugin_factory(odd.url)
        import websockets
        ws = await websockets.connect(url, subprotocols=["baken.voice-backend.v1"])
        h = Host(ws)
        await h.send({"type": "hello", "contract_versions": [1]})
        await h.expect("hello.ack")
        await h.send(open_frame())
        await asyncio.wait_for(h.wait_closed(), 5)                    # the old code never closed: the setup task died
        err = h.of("error")[0]["error"]
        assert (err["code"], err["fatal"], err["retryable"]) == ("backend_error", True, True)
        assert h.of("ended")[0]["reason"] == "setup_failed" and not h.of("session.ready")
        assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_a_handler_crash_after_ready_ends_the_call_with_backend_error(call, fake, monkeypatch):
    h = await open_call(call, fake)
    from amphion_plugin import session as sess

    async def boom(self, frame):
        raise RuntimeError("model sent something unexpected")
    monkeypatch.setattr(sess.Session, "_on_amphion", boom)
    await fake.push({"type": "reply.started"})
    await asyncio.wait_for(h.wait_closed(), 5)
    assert h.of("error")[0]["error"]["code"] == "backend_error" and h.of("ended")[0]["reason"] == "error"


async def test_tool_call_with_non_object_arguments_is_answered_not_fatal(call, fake):
    h = await open_call(call, fake, extensions=["tools", "input_control"],
                        tools=[{"name": "delegate_to_chat", "description": "d", "parameters": {}}])
    await fake.push({"type": "tool_call", "frame": 3, "name": "delegate", "arguments": "not an object"})
    for _ in range(50):
        if fake.inputs:
            break
        await asyncio.sleep(0.05)
    assert [i["text"] for i in fake.inputs] == ["result failed"] and not h.of("ended")


# ---------------------------------------------------------------- audio.in base64 size limit
async def test_base64_audio_over_the_size_limit_is_invalid_event_and_never_decoded(call, fake, monkeypatch):
    from amphion_plugin import audio
    fed: list[int] = []
    real = audio.OggOpusToPcm16.feed
    monkeypatch.setattr(audio.OggOpusToPcm16, "feed", lambda self, data: (fed.append(len(data)), real(self, data))[1])
    h = await open_call(call, fake)
    await h.send({"type": "audio.in", "audio": base64.b64encode(b"\x00" * 65_537).decode()})
    err = await h.expect("error")
    assert err["error"] == {"code": "invalid_event", "fatal": False, "retryable": False, "detail": {"event": "audio.in"}}
    assert fed == []


async def test_base64_audio_at_the_size_limit_is_still_decoded(call, fake, monkeypatch):
    from amphion_plugin import audio
    fed: list[int] = []
    real = audio.OggOpusToPcm16.feed
    monkeypatch.setattr(audio.OggOpusToPcm16, "feed", lambda self, data: (fed.append(len(data)), real(self, data))[1])
    h = await open_call(call, fake)
    await h.send({"type": "audio.in", "audio": base64.b64encode(b"\x00" * 65_536).decode()})
    await h.expect("error")                          # not an Ogg page: AudioError, but it WAS handed to the decoder
    assert fed == [65_536]


# ---------------------------------------------------------------- run.sh
def test_run_sh_is_executable():
    assert os.stat(ROOT / "run.sh").st_mode & stat.S_IXUSR


def _run_sh(tmp_path, *, marker: bool, python_ok: bool = True):
    venv = tmp_path / "venv"
    (venv / "bin").mkdir(parents=True)
    log = tmp_path / "pip.log"
    (venv / "bin" / "python").write_text("#!/bin/sh\nexit 0\n")
    (venv / "bin" / "pip").write_text(f"#!/bin/sh\necho \"$@\" >> {log}\n")
    for name in ("python", "pip"):
        (venv / "bin" / name).chmod(0o755)
    if marker:
        subprocess.run(["bash", str(ROOT / "run.sh")], env={**os.environ, "VENV": str(venv)}, check=True, capture_output=True)
        log.unlink(missing_ok=True)
    return venv, log


def test_run_sh_installs_requirements_when_the_interpreter_exists_but_setup_never_finished(tmp_path):
    """A venv whose creation succeeded but whose pip install failed must be completed on the next run."""
    venv, log = _run_sh(tmp_path, marker=False)
    subprocess.run(["bash", str(ROOT / "run.sh")], env={**os.environ, "VENV": str(venv)}, check=True, capture_output=True)
    assert "-r" in log.read_text()


def test_run_sh_skips_install_once_setup_completed(tmp_path):
    venv, log = _run_sh(tmp_path, marker=True)
    subprocess.run(["bash", str(ROOT / "run.sh")], env={**os.environ, "VENV": str(venv)}, check=True, capture_output=True)
    assert not log.exists()


def test_run_sh_does_not_record_completion_when_pip_fails(tmp_path):
    venv, log = _run_sh(tmp_path, marker=False)
    (venv / "bin" / "pip").write_text("#!/bin/sh\nexit 1\n")
    first = subprocess.run(["bash", str(ROOT / "run.sh")], env={**os.environ, "VENV": str(venv)}, capture_output=True)
    assert first.returncode != 0
    (venv / "bin" / "pip").write_text(f"#!/bin/sh\necho \"$@\" >> {log}\n")
    subprocess.run(["bash", str(ROOT / "run.sh")], env={**os.environ, "VENV": str(venv)}, check=True, capture_output=True)
    assert "-r" in log.read_text()


def _symlinked_venv(tmp_path, *, target_mode: int, target_dir_mode: int = 0o755, only: str | None = None):
    """A venv whose bin/python and bin/pip are symlinks to stubs under tmp_path/real with the given modes."""
    venv, log = _run_sh(tmp_path, marker=False)
    real = tmp_path / "real"
    real.mkdir()
    for name in ("python", "pip"):
        link = venv / "bin" / name
        body = link.read_text()
        link.unlink()
        (real / name).write_text(body)
        (real / name).chmod(target_mode if only in (None, name) else 0o755)
        link.symlink_to(real / name)
    real.chmod(target_dir_mode)
    return venv, log


def _run_sh_rc(venv):
    return subprocess.run(["bash", str(ROOT / "run.sh")], env={**os.environ, "VENV": str(venv)}, capture_output=True, text=True)


@pytest.mark.parametrize("which", ["python", "pip"])
def test_run_sh_refuses_a_symlinked_interpreter_whose_target_is_world_writable(tmp_path, which):
    venv, log = _symlinked_venv(tmp_path, target_mode=0o777, only=which)
    done = _run_sh_rc(venv)
    assert done.returncode != 0 and "refusing" in done.stderr
    assert not log.exists()


def test_run_sh_refuses_a_symlinked_interpreter_in_a_directory_others_can_write(tmp_path):
    venv, log = _symlinked_venv(tmp_path, target_mode=0o755, target_dir_mode=0o777)
    done = _run_sh_rc(venv)
    assert done.returncode != 0 and "refusing" in done.stderr
    assert not log.exists()


def test_run_sh_accepts_a_symlinked_interpreter_with_a_safe_target(tmp_path):
    venv, log = _symlinked_venv(tmp_path, target_mode=0o755)
    done = _run_sh_rc(venv)
    assert done.returncode == 0, done.stderr
    assert "-r" in log.read_text()


def test_run_sh_accepts_a_root_owned_system_interpreter_symlink(tmp_path):
    venv, _ = _run_sh(tmp_path, marker=False)
    for name in ("python", "pip"):
        (venv / "bin" / name).unlink()
        (venv / "bin" / name).symlink_to("/usr/bin/true")
    assert _run_sh_rc(venv).returncode == 0


# ---------------------------------------------------------------- user_asr: never advertise a value outside the v1 closed set
async def no_captions_hello(plugin_factory, url, **cfg):
    import websockets
    _, plugin_url = await plugin_factory(url, **cfg)
    ws = await websockets.connect(plugin_url, subprotocols=["baken.voice-backend.v1"])
    h = Host(ws)
    await h.send({"type": "hello", "contract_versions": [1]})
    await asyncio.wait_for(h.wait_closed(), 5)
    return h


async def test_a_server_without_captions_is_refused_at_hello_not_advertised_as_none(plugin_factory):
    async with FakeAmphion(user_asr=False) as bare:
        h = await no_captions_hello(plugin_factory, bare.url)
    assert not h.of("hello.ack")
    err = h.of("error")[0]
    assert err["error"] == {"code": "backend_error", "fatal": True, "retryable": True}
    assert "t_ms" not in err and h.of("ended")[0]["reason"] == "setup_failed" and h.closed_code == 1000
    assert check_shapes(h.frames) == [] and check_invariants(h.frames) == []


async def test_an_unreachable_server_keeps_the_promise_and_fails_setup_as_backend_unavailable(plugin_factory, call):
    """Unknown is not "none": the server cannot be asked, so setup is where the promise is checked."""
    _, url = await plugin_factory("ws://127.0.0.1:19998")
    h = await call(url)
    assert h.of("hello.ack")[0]["manifest"]["user_asr"] == "partials"
    await h.send(open_frame())
    await h.wait_closed()
    assert h.of("error")[0]["error"] == {"code": "backend_unavailable", "fatal": True, "retryable": True}
    assert h.of("ended")[0]["reason"] == "setup_failed"


async def test_the_manifest_user_asr_is_always_in_the_v1_closed_set(call, asr_call):
    for connect in (call, asr_call):
        assert (await connect()).of("hello.ack")[0]["manifest"]["user_asr"] in ("partials", "final")


async def test_preflight_endpoint_refuses_rather_than_publish_none(plugin_factory):
    import urllib.error
    import urllib.request
    async with FakeAmphion(user_asr=False) as bare:
        _, url = await plugin_factory(bare.url)
        http = url.replace("ws://", "http://") + "/manifest"

        def get():
            try:
                return urllib.request.urlopen(http, timeout=3).status
            except urllib.error.HTTPError as error:
                return error.code
        assert await asyncio.get_running_loop().run_in_executor(None, get) == 503


def test_none_is_not_a_configurable_user_asr():
    with pytest.raises(ValueError, match="user_asr"):
        Config(user_asr="none")


async def test_an_untyped_object_before_session_ready_is_skipped_within_the_deadline(plugin_factory):
    async with FakeAmphion(user_asr=True, pre_ready=['{"no":"type"}']) as odd:
        _, url = await plugin_factory(odd.url)
        import websockets
        ws = await websockets.connect(url, subprotocols=["baken.voice-backend.v1"])
        h = Host(ws)
        await h.send({"type": "hello", "contract_versions": [1]})
        await h.expect("hello.ack")
        await h.send(open_frame())
        await h.expect("session.ready")


# ---------------------------------------------------------------- audio.in: one corrupt page must not leave the mic dead
def _ogg_pages(data: bytes) -> list[bytes]:
    out, i = [], 0
    while i < len(data):
        nseg = data[i + 26]
        end = i + 27 + nseg + sum(data[i + 27:i + 27 + nseg])
        out.append(data[i:end])
        i = end
    return out


async def test_microphone_recovers_after_a_corrupt_ogg_page(call, fake):
    from tests.conftest import opus_stream, wait_until
    h = await open_call(call, fake)
    pages = _ogg_pages(opus_stream(1.0))
    await h.send_audio(b"".join(pages[:10]))
    await wait_until(lambda: fake.pcm_samples > 0, what="PCM before the corrupt page")
    before = fake.pcm_samples
    bad = bytearray(pages[10])
    bad[0:4] = b"XggS"                                   # bad capture pattern exactly at a chunk (page) boundary
    await h.send_audio(bytes(bad))
    await h.expect("error")
    for page in pages[11:]:
        await h.send_audio(page)
    await wait_until(lambda: fake.pcm_samples - before >= (len(pages) - 12) * 640, what="PCM after the corrupt page")
    errs = h.of("error")
    assert len(errs) == 1 and errs[0]["error"] == {"code": "invalid_event", "fatal": False, "retryable": False,
                                                   "detail": {"event": "audio.in"}}
    assert not h.of("ended")


# ---------------------------------------------------------------- run.sh: never run code from a shared, guessable directory
def _run(env: dict) -> subprocess.CompletedProcess:
    """run.sh with stubs; a launcher that ignores the stubs and starts the real plugin would serve forever: fail fast."""
    try:
        return subprocess.run(["bash", str(ROOT / "run.sh")], env=env, capture_output=True, timeout=20)
    except subprocess.TimeoutExpired as error:
        raise AssertionError("run.sh did not use the stub venv (it started something that kept running)") from error


def _stub_venv(venv: pathlib.Path, log: pathlib.Path) -> None:
    (venv / "bin").mkdir(parents=True)
    (venv / "bin" / "python").write_text(f"#!/bin/sh\necho ran >> {log}\n")
    (venv / "bin" / "pip").write_text(f"#!/bin/sh\necho \"$@\" >> {log}\n")
    for name in ("python", "pip"):
        (venv / "bin" / name).chmod(0o755)


def _env_without_venv(**extra) -> dict:
    env = {k: v for k, v in os.environ.items() if k not in ("VENV", "XDG_DATA_HOME")}
    env.update(extra)
    return env


def test_run_sh_default_venv_is_private_under_the_users_data_dir_not_tmp(tmp_path):
    data = tmp_path / "data"
    log = tmp_path / "run.log"
    _stub_venv(data / "voice-amphion-plugin" / "venv", log)
    result = _run(env=_env_without_venv(XDG_DATA_HOME=str(data)))
    assert result.returncode == 0, result.stderr.decode()
    assert "ran" in log.read_text()                              # the private venv was used
    assert "/tmp/voice-amphion-plugin" not in (ROOT / "run.sh").read_text()


def test_run_sh_falls_back_to_home_local_share(tmp_path):
    log = tmp_path / "run.log"
    _stub_venv(tmp_path / ".local" / "share" / "voice-amphion-plugin" / "venv", log)
    result = _run(env=_env_without_venv(HOME=str(tmp_path)))
    assert result.returncode == 0, result.stderr.decode()
    assert "ran" in log.read_text()


@pytest.mark.parametrize("where", ["venv", "venv/bin", "parent"])
def test_run_sh_refuses_a_group_or_world_writable_venv_before_running_anything(tmp_path, where):
    data = tmp_path / "data"
    venv = data / "voice-amphion-plugin" / "venv"
    log = tmp_path / "run.log"
    _stub_venv(venv, log)
    target = {"venv": venv, "venv/bin": venv / "bin", "parent": venv.parent}[where]
    target.chmod(0o777)
    result = _run(env=_env_without_venv(XDG_DATA_HOME=str(data)))
    assert result.returncode != 0
    assert "unsafe" in result.stderr.decode()
    assert not log.exists()                                      # neither pip nor python was executed


def test_run_sh_refuses_an_explicit_venv_owned_by_another_user(tmp_path):
    if os.geteuid() != 0:
        pytest.skip("needs root to chown the stub venv to another user")
    venv = tmp_path / "venv"
    log = tmp_path / "run.log"
    _stub_venv(venv, log)
    os.chown(venv, 65534, 65534)
    result = _run(env=_env_without_venv(VENV=str(venv)))
    assert result.returncode != 0 and "unsafe" in result.stderr.decode() and not log.exists()


def test_run_sh_creates_a_missing_default_venv_privately(tmp_path):
    data = tmp_path / "data"
    bindir = tmp_path / "fakebin"
    bindir.mkdir()
    log = tmp_path / "run.log"
    # a stub python3 whose `-m venv DIR` lays down a stub venv, so the test is offline
    (bindir / "python3").write_text(
        "#!/bin/sh\n[ \"$1\" = -m ] && [ \"$2\" = venv ] || exit 1\n"
        f"mkdir -p \"$3/bin\" && printf '#!/bin/sh\\necho ran >> {log}\\n' > \"$3/bin/python\" && "
        f"printf '#!/bin/sh\\necho pip >> {log}\\n' > \"$3/bin/pip\" && chmod 755 \"$3/bin/python\" \"$3/bin/pip\"\n")
    (bindir / "python3").chmod(0o755)
    env = _env_without_venv(XDG_DATA_HOME=str(data), PATH=f"{bindir}:{os.environ['PATH']}")
    result = _run(env=env)
    assert result.returncode == 0, result.stderr.decode()
    base = data / "voice-amphion-plugin"
    assert stat.S_IMODE(os.stat(base).st_mode) & 0o077 == 0      # created private (no group/other access)
    assert log.read_text().split() == ["pip", "ran"]
