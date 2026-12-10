"""Audio round trips through the real codec (no mocks)."""
from __future__ import annotations

import numpy as np
import pytest
import sphn

from amphion_plugin.audio import OGG_HEADER, OPUS_FRAME, AudioError, Decimate2, OggOpusToPcm16, Pcm48ToOggOpus, ogg_page_granules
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
    # the contract's `samples` sum equals what a decoder produces from the whole continuous stream, after the OpusHead
    # pre-skip it must discard (RFC 7845 section 4.2; sphn's reader does not discard it, so it is subtracted here)
    reader = sphn.OpusStreamReader(out_rate)
    raw = len(reader.append_bytes(stream))
    decoded = raw - enc.pre_skip
    assert reported == decoded == len(rfc7845_decode(stream, out_rate))
    assert abs(decoded - out_rate) <= 960 * out_rate // 48_000 + 960   # right duration: within one Opus frame (zero padded)
    granules = ogg_page_granules(stream)
    assert granules[0] == 0 and all(b >= a for a, b in zip(granules, granules[1:]))
    last = granules[-1] * out_rate // 48_000          # RFC 7845: granule positions are always in 48 kHz units, pre-skip included
    assert raw - 1 <= last <= raw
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


# ---------------------------------------------------------------- RFC 7845 pre-skip (what the Android client plays)
def _pages(data: bytes) -> list[tuple[int, int, bytes]]:
    """(flags, granule, body) of every complete Ogg page in ``data``."""
    out, i = [], 0
    while i + OGG_HEADER <= len(data):
        nseg = data[i + 26]
        end = i + OGG_HEADER + nseg + sum(data[i + OGG_HEADER:i + OGG_HEADER + nseg])
        out.append((data[i + 5], int.from_bytes(data[i + 6:i + 14], "little", signed=True), data[i + OGG_HEADER + nseg:end]))
        i = end
    return out


def rfc7845_decode(stream: bytes, rate: int) -> np.ndarray:
    """Decode like a pre-skip-honouring player (RFC 7845 section 4.2, as android OpusPcmPath does): drop the OpusHead
    pre-skip from the start of the decoded PCM and, if the stream ends on an end-of-stream page, keep only
    ``final granule - pre-skip`` samples (48 kHz units, scaled to ``rate``)."""
    pages = _pages(stream)
    head = next(body for _, _, body in pages if body.startswith(b"OpusHead"))
    pre_skip = int.from_bytes(head[10:12], "little")
    raw = np.asarray(sphn.OpusStreamReader(rate).append_bytes(stream), dtype=np.float32).reshape(-1)
    kept = raw[pre_skip * rate // 48_000:]
    eos = [granule for flags, granule, _ in pages if flags & 4]
    if eos:
        kept = kept[:max(0, (eos[-1] - pre_skip) * rate // 48_000)]
    return kept


def _speechlike48(seconds: float) -> np.ndarray:
    """Voiced-speech-like test signal (gliding fundamental, 4 Hz syllable envelope) that is loud from sample 0."""
    t = np.arange(int(48_000 * seconds))
    f0 = 180 + 60 * np.sin(2 * np.pi * 1.3 * t / 48_000)
    phase = 2 * np.pi * np.cumsum(f0) / 48_000
    voiced = np.sin(phase) + 0.5 * np.sin(2 * phase) + 0.25 * np.sin(3 * phase)
    return (0.25 * voiced * (0.6 + 0.4 * np.cos(2 * np.pi * 4 * t / 48_000))).astype(np.float32)


def _encode_reply(out_rate: int, x48: np.ndarray, patch: int = 7680):
    enc = Pcm48ToOggOpus(out_rate)
    pcm = np.clip(np.rint(x48 * 32768), -32768, 32767).astype("<i2").tobytes()
    chunks = [enc.feed(pcm[i:i + patch * 2]) for i in range(0, len(pcm), patch * 2)]
    chunks.append(enc.finish())
    return chunks


def _reference(out_rate: int, x48: np.ndarray) -> np.ndarray:
    """What the reply should sound like at ``out_rate``: the 48 kHz input, or its decimation (same filter, same delay)."""
    q = np.clip(np.rint(x48 * 32768), -32768, 32767).astype(np.float32) / 32768
    return q if out_rate == 48_000 else Decimate2().process(q)


def _lag(ref: np.ndarray, out: np.ndarray, span: int = 40) -> int:
    a, b = span, min(len(ref), len(out)) - span
    return max(range(-span, span + 1), key=lambda k: float(np.dot(ref[a:b], out[a + k:b + k])))


@pytest.mark.parametrize("seconds", [0.16, 1.0], ids=["one-patch", "one-second"])
@pytest.mark.parametrize("out_rate", [24_000, 48_000])
def test_reply_plays_the_whole_input_from_its_first_sample_with_a_pre_skip_aware_decoder(out_rate, seconds):
    """Regression: sphn declares an 80 ms pre-skip without encoding audio to cover it, so a player that honours
    pre-skip (the Android client) cut the first ~74 ms of every reply. The whole input must play, aligned, and the
    reported sample counts must be what the player keeps."""
    x48 = _speechlike48(seconds)
    chunks = _encode_reply(out_rate, x48)
    stream = b"".join(ogg for ogg, _ in chunks)
    kept = rfc7845_decode(stream, out_rate)
    ref = _reference(out_rate, x48)
    reported = sum(n for _, n in chunks)
    assert reported == len(kept), f"reported {reported} samples, a pre-skip-aware player keeps {len(kept)}"
    assert len(ref) <= len(kept) < len(ref) + OPUS_FRAME * out_rate // 48_000 + OPUS_FRAME, \
        f"player keeps {len(kept)} samples of a {len(ref)}-sample reply"
    head = 20 * out_rate // 1000                                   # the first 20 ms play the reply's first 20 ms
    assert np.sqrt(np.mean(kept[:head] ** 2)) > 0.5 * np.sqrt(np.mean(ref[:head] ** 2))
    # alignment, on broadband noise (a harmonic signal's phase is not kept by Opus, so its cross-correlation peak wanders):
    # sample k of the reply is played as sample k, not shifted by the pre-skip or the codec delay
    noise = (0.2 * np.random.default_rng(7).standard_normal(len(x48))).astype(np.float32)
    played = rfc7845_decode(b"".join(ogg for ogg, _ in _encode_reply(out_rate, noise)), out_rate)
    lag = _lag(_reference(out_rate, noise), played)
    assert lag == 0, f"reply audio shifted by {lag} samples"


@pytest.mark.parametrize("out_rate", [24_000, 48_000])
def test_first_reply_chunk_reports_the_samples_a_pre_skip_aware_decoder_plays_from_it(out_rate):
    enc = Pcm48ToOggOpus(out_rate)
    pcm = np.clip(np.rint(_speechlike48(0.16) * 32768), -32768, 32767).astype("<i2").tobytes()
    ogg, samples = enc.feed(pcm)
    assert samples > 0 and samples == len(rfc7845_decode(ogg, out_rate))


# ---------------------------------------------------------------- a corrupt inbound page must not kill the microphone
def _split_pages(data: bytes) -> list[bytes]:
    out, i = [], 0
    while i < len(data):
        nseg = data[i + 26]
        end = i + OGG_HEADER + nseg + sum(data[i + OGG_HEADER:i + OGG_HEADER + nseg])
        out.append(data[i:end])
        i = end
    return out


@pytest.mark.parametrize("corrupt", ["capture-pattern", "crc", "garbage-between-pages"])
def test_decoder_recovers_at_the_next_valid_page_after_a_corrupt_one(corrupt):
    pages = _split_pages(opus_stream(1.0))
    dec = OggOpusToPcm16()
    before = dec.feed(b"".join(pages[:10]))
    bad = bytearray(pages[10])
    if corrupt == "capture-pattern":
        bad[0:4] = b"XggS"
    elif corrupt == "crc":
        bad[-1] ^= 0xFF
    else:
        bad = bytearray(b"not ogg at all " * 7) + bad
    with pytest.raises(AudioError):
        dec.feed(bytes(bad))
    after = np.concatenate([dec.feed(p) for p in pages[11:]])
    assert len(before) > 0
    assert len(after) >= (len(pages) - 12) * 640, f"only {len(after)} samples decoded after the corrupt page"
    assert np.sqrt(np.mean((after.astype(np.float32) / 32768) ** 2)) > 0.1      # real audio, not silence


def test_valid_pages_in_the_same_chunk_as_garbage_still_decode():
    pages = _split_pages(opus_stream(1.0))
    dec = OggOpusToPcm16()
    dec.feed(b"".join(pages[:10]))
    with pytest.raises(AudioError) as caught:
        dec.feed(b"junk" * 9 + b"".join(pages[10:]))
    assert len(caught.value.pcm) >= (len(pages) - 11) * 640


def test_a_corrupt_header_claiming_a_huge_body_does_not_swallow_the_pages_after_it():
    """A damaged segment table can claim ~65 KB of body (seconds of mic audio): the next valid page proves it bogus."""
    pages = _split_pages(opus_stream(1.0))
    dec = OggOpusToPcm16()
    dec.feed(b"".join(pages[:10]))
    bad = bytearray(pages[10][:OGG_HEADER])
    bad[26] = 255                                              # 255 segments ...
    bad += b"\xff" * 255                                       # ... of 255 bytes each, none of which will ever arrive
    try:
        dec.feed(bytes(bad))
    except AudioError:
        pass
    got, errors = [], 0
    for page in pages[11:]:
        try:
            got.append(dec.feed(page))
        except AudioError as error:
            errors += 1
            got.append(error.pcm)
    assert errors == 1                                         # reported once, when the bogus page is dropped
    assert sum(len(g) for g in got) >= (len(pages) - 12) * 640
