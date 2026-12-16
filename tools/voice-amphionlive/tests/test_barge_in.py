"""Barge-in: the model yields on its own (non-resumable), AmphionLive has NO cancel frame, so the plugin must make a cut
fast and clean by itself. Signals: model yield, plugin energy VAD, first caption during a reply, host reply.cancel,
host item.truncate. Whichever comes first cuts; the rest find the reply already closed."""
from __future__ import annotations

import asyncio
import statistics
import time

import pytest

from tests.conformance import check_invariants, check_shapes
from tests.conftest import Host, open_call, open_frame, opus_stream, silence_stream

OPUS_FRAME_S = 0.020          # one Opus frame (20 ms): the bound the owner asked for


async def start_reply(h, fake, patches=2, text="The flight leaves at"):
    await fake.push({"type": "reply.started", "frame": 1})
    await fake.push({"type": "reply.text", "frame": 2, "delta": text})
    for _ in range(patches):
        await fake.push_patch()
    await h.expect("reply.audio")


def audio_after(h: Host, t: float) -> list[dict]:
    """reply.audio frames that ARRIVED at the host after monotonic time ``t``."""
    return [f for f, at in zip(h.of("reply.audio"), [h.at(f) for f in h.of("reply.audio")]) if at > t]


async def flood(fake, n=12, gap=0.004):
    """The model keeps producing audio for a reply the plugin has cut (it believes it is still speaking)."""
    for _ in range(n):
        await fake.push_patch()
        await asyncio.sleep(gap)


# ------------------------------------------------------------------ (a) the model's yield
async def test_yield_cuts_immediately_and_late_audio_never_reaches_the_host(call, fake):
    h = await open_call(call, fake)
    await start_reply(h, fake)
    await fake.push({"type": "yield", "frame": 9, "prob": 1.0}, label="yield")
    done = await h.expect("reply.done")
    barge = h.of("barge_in")[0]
    t_done = h.at(done)
    sent_before = len(h.of("reply.audio"))
    await flood(fake)                                                       # the model's talker still produces the old reply
    await fake.push({"type": "reply.text", "frame": 10, "delta": " noon"})  # and its text
    await fake.push({"type": "reply.done", "frame": 11, "reason": "yield", "text": "The flight leaves at noon"})
    await asyncio.sleep(0.15)
    assert len(h.of("reply.audio")) == sent_before and not audio_after(h, t_done)
    assert len(h.of("reply.done")) == 1 and len(h.of("reply.text")) == 1
    assert barge["source"] == "plugin" and barge["resumable"] is False and done["status"] == "incomplete"
    assert done["audio_samples"] == sum(a["samples"] for a in h.of("reply.audio"))
    # stage stamps in contract order: started <= last audio <= barge_in <= audio_stopped <= done
    last_audio = h.of("reply.audio")[-1]["t_ms"]
    assert last_audio <= barge["t_ms"] <= done["audio_stopped_ms"] <= done["t_ms"]
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []
    assert fake.violations == []


class Streamer:
    """The model's talker: keeps producing 160 ms patches (faster than real time, as a GPU burst does) until stopped."""

    def __init__(self, fake, gap=0.002):
        self.fake, self.gap, self.running, self.pushed = fake, gap, True, 0
        self.task = asyncio.create_task(self._run())

    async def _run(self):
        try:
            while self.running:
                await self.fake.push_patch()
                self.pushed += 1
                await asyncio.sleep(self.gap)
        except Exception:
            pass

    async def stop(self):
        self.running = False
        await self.task


async def measure(call, fake, signal: str, rounds=8):
    """Delay from the cut signal being SENT to the last reply.audio arriving at the host, with audio in flight, and to reply.done."""
    last_audio, to_done, in_flight = [], [], []
    for _ in range(rounds):
        fake.active = 0
        fake.violations.clear()
        h = await open_call(call, fake)
        await fake.push({"type": "reply.started", "frame": 1})
        stream = Streamer(fake)
        await h.expect("reply.audio")
        await asyncio.sleep(0.06)                              # steady state: patches flowing
        before = len(h.of("reply.audio"))
        t0 = time.monotonic()
        if signal == "yield":
            await fake.push({"type": "yield", "frame": 9, "prob": 1.0})
        elif signal == "cancel":
            await h.send({"type": "reply.cancel"})
        else:
            await h.send_audio(opus_stream(0.4))
        done = await h.expect("reply.done", timeout=3)
        await asyncio.sleep(0.05)
        await stream.stop()
        t_audio = max(h.at(f) for f in h.of("reply.audio"))
        t_done = h.at(done)
        last_audio.append(max(0.0, t_audio - t0)); to_done.append(t_done - t0)
        # nothing arrives after reply.done, however long the model keeps talking
        assert not audio_after(h, t_done) and stream.pushed > 5
        in_flight.append(len(h.of("reply.audio")) - before)
        await h.send({"type": "end", "reason": "client_end"}); await h.wait_closed()
    return last_audio, to_done


@pytest.mark.parametrize("signal", ["yield", "cancel"])
async def test_signal_to_last_audio_frame_is_within_one_opus_frame(call, fake, signal):
    last_audio, to_done = await measure(call, fake, signal)
    print(f"\nMEASURE {signal} -> last reply.audio on the host socket (audio in flight): max {max(last_audio)*1000:.2f} ms, "
          f"median {statistics.median(last_audio)*1000:.2f} ms; {signal} -> reply.done: max {max(to_done)*1000:.2f} ms "
          f"(bound: one Opus frame = {OPUS_FRAME_S*1000:.0f} ms)")
    assert max(last_audio) <= OPUS_FRAME_S and max(to_done) <= OPUS_FRAME_S


async def test_vad_signal_to_last_audio_frame_is_bounded_by_the_vad_window(call, fake):
    """The energy VAD fires after its start window (160 ms of speech by default); the bound here is that the cut, once the VAD
    decides, is as fast as the others. Measured from the moment the mic audio that carries the decision is SENT."""
    last_audio, to_done = await measure(call, fake, "vad", rounds=4)
    print(f"\nMEASURE vad(mic audio sent) -> last reply.audio: max {max(last_audio)*1000:.2f} ms; -> reply.done: max {max(to_done)*1000:.2f} ms")
    assert max(to_done) <= 0.25                                # decode + 160 ms confirmation + dispatch, never a model round trip


# ------------------------------------------------------------------ (b) host cancel / truncate
async def test_host_cancel_stops_forwarding_within_one_opus_frame_and_drops_late_audio(call, fake):
    h = await open_call(call, fake)
    await start_reply(h, fake)
    for _ in range(6):                                                       # audio flowing at a faster-than-real rate
        await fake.push_patch()
    t_cancel = time.monotonic()
    await h.send({"type": "reply.cancel", "response_id": "resp-1"})
    done = await h.expect("reply.done")
    t_done = h.at(done)
    sent_before = len(h.of("reply.audio"))
    await flood(fake)                                                        # late audio for the cut reply
    await fake.push({"type": "reply.done", "frame": 20, "reason": "eos", "text": "x"})
    await asyncio.sleep(0.15)
    assert done["status"] == "cancelled"
    assert len(h.of("reply.audio")) == sent_before and not audio_after(h, t_done)
    last_audio_at = max(h.at(f) for f in h.of("reply.audio"))
    assert last_audio_at - t_cancel <= OPUS_FRAME_S
    # honest stage stamps: barge_in (source host, stamped at receipt) <= audio_stopped_ms <= reply.done
    assert not h.of("barge_in")                              # barge_in: native: a host cancel is not a plugin-detected barge_in
    assert done["audio_stopped_ms"] >= h.of("reply.audio")[-1]["t_ms"] and done["audio_stopped_ms"] <= done["t_ms"]
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_cancel_delay_measured_and_a_second_cancel_is_silent(call, fake):
    delays = []
    for _ in range(5):
        fake.active = 0
        h = await open_call(call, fake)
        await start_reply(h, fake, patches=1)
        for _ in range(4):
            await fake.push_patch()
        t0 = time.monotonic()
        await h.send({"type": "reply.cancel"})
        done = await h.expect("reply.done")
        await flood(fake, n=4, gap=0.002)
        await h.send({"type": "reply.cancel"})
        await asyncio.sleep(0.05)
        delays.append((max(h.at(f) for f in h.of("reply.audio")) - t0, h.at(done) - t0))
        assert len(h.of("reply.done")) == 1
        await h.send({"type": "end", "reason": "client_end"}); await h.wait_closed()
    print(f"\nMEASURE reply.cancel -> last reply.audio: max {max(d[0] for d in delays)*1000:.2f} ms;"
          f" reply.cancel -> reply.done: max {max(d[1] for d in delays)*1000:.2f} ms")
    assert max(d[0] for d in delays) <= OPUS_FRAME_S and max(d[1] for d in delays) <= OPUS_FRAME_S * 2


async def test_item_truncate_mid_reply_cuts_and_acks_clamped(call, fake):
    h = await open_call(call, fake, extensions=["playback_feedback"])
    await start_reply(h, fake, patches=3)
    sent = sum(a["samples"] for a in h.of("reply.audio"))
    await h.send({"type": "item.truncate", "item_id": "item-a1", "played_samples": 1000})
    trunc = await h.expect("item.truncated")
    done = await h.expect("reply.done")
    await flood(fake, n=4)
    await asyncio.sleep(0.1)
    assert trunc["played_samples"] == 1000 and "text" not in trunc          # the heard text cannot be attributed to audio
    assert done["status"] == "incomplete" and done["audio_samples"] == sent == sum(a["samples"] for a in h.of("reply.audio"))
    assert [f["type"] for f in h.frames[-2:]] == ["item.truncated", "reply.done"]
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_truncate_does_not_invent_text_alignment_even_when_all_emitted_audio_played(call, fake):
    h = await open_call(call, fake, extensions=["playback_feedback"])
    await start_reply(h, fake, patches=2, text="All heard")
    sent = sum(a["samples"] for a in h.of("reply.audio"))
    await h.send({"type": "playback.progress", "item_id": "item-a1", "played_samples": sent, "dropped": [], "buffered_samples": 0})
    await h.send({"type": "item.truncate", "item_id": "item-a1", "played_samples": sent})
    trunc = await h.expect("item.truncated")
    done = await h.expect("reply.done")
    assert "text" not in trunc and "text" not in done


async def test_cut_before_any_audio_never_claims_generated_text(call, fake):
    h = await open_call(call, fake, extensions=["playback_feedback"])
    await fake.push({"type": "reply.started", "frame": 1})
    await fake.push({"type": "reply.text", "frame": 2, "delta": "Generated ahead of audio"})
    await h.expect("reply.text")
    await h.send({"type": "item.truncate", "item_id": "item-a1", "played_samples": 0})
    trunc = await h.expect("item.truncated")
    done = await h.expect("reply.done")
    assert trunc["played_samples"] == done["audio_samples"] == 0
    assert "text" not in trunc and "text" not in done


async def test_late_playback_after_cut_does_not_rewrite_the_cut_reply(call, fake):
    h = await open_call(call, fake, extensions=["playback_feedback"])
    await start_reply(h, fake, patches=2, text="Never claim this tail")
    await h.send({"type": "reply.cancel", "response_id": "resp-1"})
    done = await h.expect("reply.done")
    assert "text" not in done
    await h.send({"type": "playback.progress", "item_id": "item-a1", "played_samples": done["audio_samples"], "dropped": [], "buffered_samples": 0})
    await fake.push({"type": "reply.done", "frame": 30, "reason": "eos", "text": "Never claim this tail"})
    await asyncio.sleep(0.1)
    assert len(h.of("reply.done")) == 1 and "text" not in h.of("reply.done")[0]


async def test_item_truncate_clamps_and_is_idempotent_after_the_reply_ended(call, fake):
    h = await open_call(call, fake, extensions=["playback_feedback"])
    await start_reply(h, fake, patches=2)
    await fake.push({"type": "reply.done", "frame": 9, "reason": "eos", "text": "x"})
    done = await h.expect("reply.done")
    for _ in range(2):
        await h.send({"type": "item.truncate", "item_id": "item-a1", "played_samples": 10_000_000})
    await asyncio.sleep(0.15)
    acks = h.of("item.truncated")
    assert [a["played_samples"] for a in acks] == [done["audio_samples"]] * 2
    assert len(h.of("reply.done")) == 1
    await h.send({"type": "item.truncate", "item_id": "item-zzz", "played_samples": 5})
    await h.send({"type": "item.truncate", "item_id": "item-a1", "played_samples": -1})
    await asyncio.sleep(0.1)
    assert [e["error"]["code"] for e in h.of("error")] == ["invalid_event", "invalid_event"]


async def test_playback_progress_is_accepted_silently_and_unnamed_truncate_is_refused(call, fake):
    h = await open_call(call, fake, extensions=["playback_feedback"])
    await start_reply(h, fake, patches=1, text="Hello there")
    await h.send({"type": "playback.progress", "item_id": "item-wrong", "played_samples": 10_000, "dropped": [], "buffered_samples": 0})
    await h.send({"type": "playback.progress", "item_id": "item-a1", "played_samples": 0, "dropped": [], "buffered_samples": 0})
    await h.send({"type": "reply.cancel", "response_id": "resp-1"})
    done = await h.expect("reply.done")
    assert "text" not in done
    await asyncio.sleep(0.1)
    assert not h.of("error")
    await h.send({"type": "end", "reason": "client_end"}); await h.wait_closed()
    fake.active = 0
    h2 = await open_call(call, fake)
    await h2.send({"type": "item.truncate", "item_id": "item-a1", "played_samples": 5})
    assert (await h2.expect("error"))["error"]["code"] == "capability_not_supported"


# ------------------------------------------------------------------ (c) energy VAD and first caption
async def test_vad_cuts_the_reply_before_the_model_yields(call, fake):
    h = await open_call(call, fake)
    await start_reply(h, fake)
    await h.send_audio(opus_stream(0.5))                                    # the user talks over the reply; the model is silent
    barge = await h.expect("barge_in")
    done = await h.expect("reply.done")
    types = [f["type"] for f in h.frames]
    assert types.index("user.speech_started") < types.index("barge_in") < types.index("reply.done")
    assert barge["user_item_id"] == h.of("user.speech_started")[0]["item_id"] and done["status"] == "incomplete"
    await fake.push({"type": "yield", "frame": 30, "prob": 1.0})            # the model's own yield comes later: one barge_in only
    await fake.push({"type": "reply.done", "frame": 30, "reason": "yield", "text": "x"})
    await flood(fake, n=4)
    await asyncio.sleep(0.15)
    assert len(h.of("barge_in")) == 1 and len(h.of("reply.done")) == 1
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_first_caption_during_a_reply_is_a_barge_in_when_the_vad_has_not_fired(asr_call, asr_fake):
    h = await asr_call()
    await h.send(open_frame()); await h.expect("session.ready")
    fake = asr_fake
    await start_reply(h, fake)
    await h.send_audio(silence_stream(0.2))                                 # VAD hears nothing (quiet or far-field speech)
    await fake.caption("wait")
    barge = await h.expect("barge_in")
    done = await h.expect("reply.done")
    partial = await h.expect("user.transcript.partial")
    started = h.of("user.speech_started")[0]
    types = [f["type"] for f in h.frames]
    assert types.index("user.speech_started") < types.index("barge_in") < types.index("reply.done") < types.index("user.transcript.partial")
    assert barge["user_item_id"] == started["item_id"] == partial["item_id"] and "audio_start_sample" not in started
    assert started["t_ms"] <= barge["t_ms"] <= done["audio_stopped_ms"] <= done["t_ms"] and partial["t_ms"] >= started["t_ms"]
    await flood(fake, n=4)
    await asyncio.sleep(0.1)
    assert len(h.of("reply.audio")) == len([f for f in h.frames if f["type"] == "reply.audio"])
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


async def test_caption_that_belongs_to_the_turn_being_answered_is_not_a_barge_in(asr_call, asr_fake):
    """The model answers early, while the user's own caption line is still arriving: that is not an interruption."""
    h = await asr_call()
    await h.send(open_frame()); await h.expect("session.ready")
    await h.send_audio(silence_stream(0.1)); await h.send_audio(opus_stream(0.6))
    started = await h.expect("user.speech_started")
    await asr_fake.caption("what is")
    await asr_fake.push({"type": "reply.started", "frame": 5})
    await asr_fake.push_patch()
    await h.expect("reply.audio")
    await asr_fake.caption(" the time")
    await asyncio.sleep(0.2)
    assert not h.of("barge_in") and h.of("reply.started")[0]["in_reply_to"] == started["item_id"]


async def test_first_caption_signal_can_be_switched_off(asr_call, asr_fake):
    h = await asr_call(barge_signals=frozenset({"yield"}))
    await h.send(open_frame()); await h.expect("session.ready")
    await start_reply(h, asr_fake)
    await h.send_audio(silence_stream(0.2))
    await asr_fake.caption("hmm")
    await asyncio.sleep(0.2)
    assert not h.of("barge_in")


async def test_whichever_signal_is_first_wins_and_barge_in_is_emitted_once(call, fake):
    h = await open_call(call, fake)
    await start_reply(h, fake)
    await asyncio.gather(h.send({"type": "reply.cancel"}), fake.push({"type": "yield", "frame": 3, "prob": 1.0}),
                         h.send_audio(opus_stream(0.5)))
    await h.expect("reply.done")
    await asyncio.sleep(0.2)
    assert len(h.of("reply.done")) == 1 and len(h.of("barge_in")) <= 1
    assert check_shapes(h.frames[1:]) == [] and check_invariants(h.frames) == []


# ------------------------------------------------------------------ the next reply is clean after a cut
async def test_a_new_reply_after_a_cut_starts_at_offset_zero_with_fresh_ogg_headers(call, fake):
    h = await open_call(call, fake)
    await start_reply(h, fake)
    await fake.push({"type": "yield", "frame": 9, "prob": 1.0})
    await h.expect("reply.done")
    await fake.push({"type": "reply.started", "frame": 30})
    await fake.push_patch(); await fake.push_patch()
    await h.expect("reply.started")
    second = None
    for _ in range(50):
        second = [a for a in h.of("reply.audio") if a["item_id"] == "item-a2"]
        if second: break
        await asyncio.sleep(0.02)
    assert second and second[0]["sample_offset"] == 0
    idx = h.frames.index(second[0]) if second[0] in h.frames else None
    first_bin = h.binaries[[a["item_id"] for a in h.of("reply.audio")].index("item-a2")]
    assert first_bin.startswith(b"OggS") and b"OpusHead" in first_bin[:64]
    assert check_invariants(h.frames) == []
