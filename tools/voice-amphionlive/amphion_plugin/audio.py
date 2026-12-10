"""Audio conversion both ways.

Inbound : Ogg Opus mono (any rate the host chose, 24 kHz today) -> PCM16 LE mono 16 kHz (AmphionLive's input).
Outbound: PCM16 LE mono 48 kHz (AmphionLive's speech patches) -> Ogg Opus mono at the negotiated rate, ONE continuous
          stream per reply item (headers in the first chunk, granule positions monotonic).

Opus library: ``sphn`` (Rust bindings over libopus with an Ogg muxer and demuxer built in). The host's only audio format
is a continuous Ogg Opus stream, so the Ogg layer (page framing, granules, OpusHead/OpusTags, continuation across
arbitrarily split chunks) is half the work; ``opuslib`` is a bare libopus binding and would need a hand-written
Ogg writer and reader. ``sphn`` is also what Kyutai's Moshi/PersonaPlex stack uses for exactly this stream shape.
"""
from __future__ import annotations

import numpy as np
import sphn

INPUT_RATE = 16_000
MODEL_OUT_RATE = 48_000
#: sphn's Opus encoder frame, in samples at the writer's rate (it buffers a partial frame internally).
OPUS_FRAME = 960
#: Fixed part of an Ogg page header (RFC 3533): capture pattern through the segment count.
OGG_HEADER = 27


class AudioError(ValueError):
    """The chunk could not be decoded or is malformed."""


class OggOpusToPcm16:
    """Streaming Ogg Opus -> PCM16 LE mono at ``out_rate`` (default 16 kHz). Chunks may be split anywhere."""

    def __init__(self, out_rate: int = INPUT_RATE):
        self.out_rate = out_rate
        self._reader = sphn.OpusStreamReader(out_rate)
        self.samples_out = 0

    def feed(self, data: bytes) -> np.ndarray:
        try:
            pcm = self._reader.append_bytes(bytes(data))
        except Exception as error:  # sphn raises ValueError/RuntimeError for bad Ogg capture patterns
            raise AudioError(str(error)) from error
        pcm = np.asarray(pcm, dtype=np.float32).reshape(-1)
        out = np.clip(np.rint(pcm * 32768.0), -32768, 32767).astype("<i2")
        self.samples_out += len(out)
        return out


class Decimate2:
    """Streaming 2:1 low-pass decimator (48 kHz -> 24 kHz) with state carried across chunks.

    Windowed-sinc FIR, cutoff 0.45 of the output Nyquist-adjusted band, so patch boundaries do not click (a per-chunk
    stateless resample would). Output length is exactly floor(total_in / 2): no samples are invented or lost.
    """

    TAPS = 63

    def __init__(self):
        n = np.arange(self.TAPS) - (self.TAPS - 1) / 2
        cutoff = 0.5 * 0.9  # of the input Nyquist/2: 0.9 of the 24 kHz output Nyquist (10.8 kHz)
        h = np.sinc(cutoff * n) * cutoff * np.kaiser(self.TAPS, 8.0)
        self._h = (h / h.sum()).astype(np.float32)
        self._hist = np.zeros(self.TAPS - 1, dtype=np.float32)
        self._odd = np.zeros(0, dtype=np.float32)

    def process(self, x: np.ndarray) -> np.ndarray:
        x = np.concatenate([self._odd, x.astype(np.float32, copy=False)])
        even = len(x) - (len(x) % 2)
        self._odd = x[even:]
        x = x[:even]
        if not len(x):
            return np.zeros(0, dtype=np.float32)
        ext = np.concatenate([self._hist, x])
        full = np.convolve(ext, self._h, mode="valid")  # len == len(x)
        self._hist = ext[-(self.TAPS - 1):]
        return full[::2].astype(np.float32)


class Pcm48ToOggOpus:
    """One reply item's outbound stream: 48 kHz PCM16 -> Ogg Opus at ``out_rate``, contiguous and monotonic.

    ``feed`` returns ``(ogg_bytes, samples)`` where ``samples`` is the count of DECODED samples (at ``out_rate``) the bytes
    add, which is what ``reply.audio.samples`` must say. The encoder works in whole 960-sample frames, so a partial
    frame is held back (counted by a later call, or by ``finish``, which zero-pads it: the padding is real decoded audio
    and is counted).
    """

    def __init__(self, out_rate: int = 24_000):
        if out_rate not in (24_000, 48_000):
            raise AudioError(f"unsupported output rate {out_rate}")
        self.out_rate = out_rate
        self._writer = sphn.OpusStreamWriter(out_rate)
        self._dec = Decimate2() if out_rate == 24_000 else None
        self._fed = 0       # samples handed to the encoder at out_rate
        self._reported = 0  # decoded samples already reported

    def feed(self, pcm48: bytes) -> tuple[bytes, int]:
        if len(pcm48) % 2:
            raise AudioError("PCM16 patch has an odd byte count")
        x = np.frombuffer(pcm48, dtype="<i2").astype(np.float32) / 32768.0
        if self._dec is not None:
            x = self._dec.process(x)
        return self._encode(x)

    def finish(self) -> tuple[bytes, int]:
        pad = (-self._fed) % OPUS_FRAME
        if not pad:
            return b"", 0
        return self._encode(np.zeros(pad, dtype=np.float32))

    def _encode(self, x: np.ndarray) -> tuple[bytes, int]:
        out = self._writer.append_pcm(x) if len(x) else b""
        self._fed += len(x)
        whole = (self._fed // OPUS_FRAME) * OPUS_FRAME
        samples = whole - self._reported
        self._reported = whole
        return bytes(out), samples


def ogg_page_granules(data: bytes) -> list[int]:
    """Granule position of every Ogg page in ``data`` (a complete stream); raises on a malformed page."""
    i, out = 0, []
    while i < len(data):
        if data[i:i + 4] != b"OggS":
            raise AudioError("not an Ogg page boundary")
        if i + OGG_HEADER > len(data):
            raise AudioError("truncated Ogg page header")
        nseg = data[i + 26]
        table_end = i + OGG_HEADER + nseg
        if table_end > len(data):
            raise AudioError("truncated Ogg segment table")
        end = table_end + sum(data[i + OGG_HEADER:table_end])
        if end > len(data):
            raise AudioError("truncated Ogg page body")
        out.append(int.from_bytes(data[i + 6:i + 14], "little", signed=True))
        i = end
    return out
