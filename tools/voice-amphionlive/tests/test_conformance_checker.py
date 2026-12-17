"""The conformance checker itself: it must reject what the contract forbids and accept what it allows."""
from __future__ import annotations

from tests.conformance import check_invariants, check_shapes


def ready(t=0):
    return {"type": "session.ready", "t_ms": t, "effective": {}}


def started(t=1, item="a1"):
    return {"type": "reply.started", "t_ms": t, "response_id": "r1", "item_id": item}


def audio(t, offset, samples=960, item="a1"):
    return {"type": "reply.audio", "t_ms": t, "response_id": "r1", "item_id": item, "sample_offset": offset, "samples": samples, "bytes": 3}


def done(t, total, item="a1"):
    return {"type": "reply.done", "t_ms": t, "response_id": "r1", "item_id": item, "status": "completed", "audio_samples": total}


def ended(t=None):
    f = {"type": "ended", "reason": "client_end"}
    if t is not None:
        f["t_ms"] = t
    return f


# 11: the t_ms exception is for events before session.open only
def test_ended_without_t_ms_after_session_ready_is_rejected():
    frames = [ready(), ended()]
    assert any("t_ms" in b for b in check_shapes(frames)) and check_invariants(frames)


def test_error_without_t_ms_after_a_stamped_event_is_rejected():
    frames = [ready(), {"type": "error", "error": {"code": "internal", "fatal": True, "retryable": True}}, ended(5)]
    assert any("t_ms" in b for b in check_shapes(frames))


def test_unstamped_error_and_ended_are_fine_when_session_open_was_never_received():
    frames = [{"type": "error", "error": {"code": "unsupported_contract_version", "fatal": True, "retryable": False}}, ended()]
    assert check_shapes(frames) == [] and check_invariants(frames) == []


def test_session_opened_flag_makes_a_lone_unstamped_failure_a_violation():
    frames = [{"type": "error", "error": {"code": "invalid_session_open", "fatal": True, "retryable": False}}, ended()]
    assert check_shapes(frames) == []
    assert check_shapes(frames, session_opened=True) and check_invariants(frames, session_opened=True)


# 12: no audio once the reply is done
def test_audio_after_reply_done_is_rejected():
    frames = [ready(), started(), audio(2, 0), done(3, 960), audio(4, 960), ended(5)]
    assert any("after reply.done" in b for b in check_invariants(frames))


def test_a_clean_reply_still_passes():
    frames = [ready(), started(), audio(2, 0), audio(3, 960), done(4, 1920), ended(5)]
    assert check_shapes(frames) == [] and check_invariants(frames) == []


# 13: nothing at all after the first ended
def test_two_ended_frames_are_rejected():
    frames = [ready(), ended(1), ended(2)]
    assert any("after ended" in b for b in check_invariants(frames))


def test_an_event_after_ended_is_rejected():
    frames = [ready(), ended(1), started(2)]
    assert any("after ended" in b for b in check_invariants(frames))


# host_followup (section 7): a follow-up reply echoes a contract followup_id and answers no user item
def test_a_valid_followup_reply_is_accepted():
    assert check_shapes([ready(), {**started(), "followup_id": "fu-1"}]) == []


def test_a_reply_carrying_both_followup_id_and_in_reply_to_is_rejected():
    frames = [ready(), {**started(), "followup_id": "fu-1", "in_reply_to": "u1"}]
    assert any("followup_id" in b and "in_reply_to" in b for b in check_shapes(frames))


def test_a_malformed_followup_id_is_rejected():
    for bad in ("bad id!", "", "x" * 129, 7):
        assert any("followup_id" in b for b in check_shapes([ready(), {**started(), "followup_id": bad}])), bad
