"""Audio round trips through the real codec (no mocks)."""
from __future__ import annotations

import numpy as np
import pytest
import sphn

from amphion_plugin.audio import AudioError, Decimate2, OggOpusToPcm16, Pcm48ToOggOpus, ogg_page_granules
from tests.conftest import opus_stream


@pytest.mark.parametrize("rate", [16_000, 24_000, 48_000])
def test_opus_in_to_pcm16_16k_sample_count_within_one_frame(rate):
    seconds = 1.5
    data = opus_stream(seconds, rate)
    dec = OggOpusToPcm16(16_000)
    total = 0
    for i in range(0, len(data), 333):           # arbitrary chunking
        out = dec.feed(data[i:i + 333])
        assert out.dtype == np.dtype("<i2")
        total += len(out)
    frame_16k = 16_000 * 20 // 1000 * 3          # generous: one 60 ms (largest) Opus frame
    assert abs(total - int(seconds * 16_000)) <= frame_16k
    assert abs(total - int(seconds * 16_000)) <= 960
    assert total == dec.samples_out


def test_opus_in_preserves_signal_not_silence():
    data = opus_stream(0.5, 24_000, tone=0.4)
    pcm = OggOpusToPcm16().feed(data)
    assert np.sqrt(np.mean((pcm.astype(np.float32) / 32768) ** 2)) > 0.15


def test_bad_ogg_is_audio_error():
    with pytest.raises(AudioError):
        OggOpusToPcm16().feed(b"this is not an ogg stream at all")


def _pcm48(seconds: float) -> bytes:
    n = int(48_000 * seconds)
    return (np.sin(np.arange(n) * 0.05) * 9000).astype("<i2").tobytes()


@pytest.mark.parametrize("out_rate", [24_000, 48_000])
def test_pcm48_to_opus_decodes_to_right_duration_with_monotonic_granules(out_rate):
    enc = Pcm48ToOggOpus(out_rate)
    pcm = _pcm48(1.0)                              # six 160 ms patches' worth, fed as 7 680-sample patches
    chunks, reported = [], 0
    step = 7680 * 2
    for i in range(0, len(pcm), step):
        ogg, n = enc.feed(pcm[i:i + step])
        chunks.append(ogg)
        reported += n
    ogg, n = enc.finish()
    chunks.append(ogg)
    reported += n
    stream = b"".join(chunks)
    # the contract's `samples` sum equals what a decoder produces from the whole continuous stream
    reader = sphn.OpusStreamReader(out_rate)
    decoded = len(reader.append_bytes(stream))
    assert reported == decoded
    assert abs(decoded - out_rate) <= 960 * out_rate // 48_000 + 960   # right duration: within one Opus frame (zero padded)
    granules = ogg_page_granules(stream)
    assert granules[0] == 0 and all(b >= a for a, b in zip(granules, granules[1:]))
    last = granules[-1] * out_rate // 48_000          # RFC 7845: granule positions are always in 48 kHz units
    assert decoded - 1 <= last <= decoded
    assert stream.startswith(b"OggS") and b"OpusHead" in stream[:64]


def test_stream_is_continuous_headers_only_in_first_chunk():
    enc = Pcm48ToOggOpus(24_000)
    first, _ = enc.feed(_pcm48(0.16)[: 7680 * 2])
    second, _ = enc.feed(_pcm48(0.16)[: 7680 * 2])
    assert b"OpusHead" in first and b"OpusHead" not in second and b"OpusTags" not in second


def test_chunk_split_decodes_identically_to_whole():
    enc = Pcm48ToOggOpus(24_000)
    stream = b"".join(enc.feed(_pcm48(0.5)[i:i + 7680 * 2])[0] for i in range(0, 48_000, 7680 * 2))
    whole = len(sphn.OpusStreamReader(24_000).append_bytes(stream))
    r = sphn.OpusStreamReader(24_000)
    parts = sum(len(r.append_bytes(stream[i:i + 211])) for i in range(0, len(stream), 211))
    assert parts == whole


def test_decimator_is_stateful_and_length_exact():
    x = (np.sin(np.arange(48_000) * 0.03)).astype(np.float32)
    whole = Decimate2().process(x)
    d = Decimate2()
    pieces = np.concatenate([d.process(x[i:i + 777]) for i in range(0, len(x), 777)])
    assert len(whole) == 24_000 and abs(len(pieces) - 24_000) <= 1
    assert np.allclose(whole[: len(pieces)], pieces[: len(whole)], atol=1e-5)    # no seam artefacts at chunk joins


def test_decimator_attenuates_above_output_nyquist():
    t = np.arange(48_000)
    alias = np.sin(2 * np.pi * 18_000 * t / 48_000).astype(np.float32)   # would alias to 6 kHz at 24 kHz without a filter
    assert np.sqrt(np.mean(Decimate2().process(alias) ** 2)) < 0.03


def test_odd_byte_patch_is_rejected():
    with pytest.raises(AudioError):
        Pcm48ToOggOpus().feed(b"\x00\x01\x02")
