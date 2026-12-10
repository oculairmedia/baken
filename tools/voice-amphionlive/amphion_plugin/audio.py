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
    """The chunk could not be decoded or is malformed. ``pcm`` holds what the chunk's valid pages still decoded to."""

    def __init__(self, message: str, pcm: np.ndarray | None = None):
        super().__init__(message)
        self.pcm = pcm if pcm is not None else np.zeros(0, dtype="<i2")


def _crc_table() -> list[int]:
    table = []
    for i in range(256):
        r = i << 24
        for _ in range(8):
            r = ((r << 1) ^ 0x04C11DB7) if r & 0x80000000 else (r << 1)
        table.append(r & 0xFFFFFFFF)
    return table


_CRC = _crc_table()


def ogg_crc(page: bytes) -> int:
    """Ogg's CRC-32 (polynomial 0x04C11DB7, not reflected, zero init: RFC 3533), over the page with its CRC field zeroed."""
    crc = 0
    for b in page:
        crc = ((crc << 8) & 0xFFFFFFFF) ^ _CRC[((crc >> 24) ^ b) & 0xFF]
    return crc


def _page_size(buf: bytes | bytearray) -> int | None:
    """Length of the Ogg page at the start of ``buf``, or None while its header or body is still incomplete."""
    if len(buf) < OGG_HEADER or len(buf) < OGG_HEADER + buf[26]:
        return None
    size = OGG_HEADER + buf[26] + sum(buf[OGG_HEADER:OGG_HEADER + buf[26]])
    return size if len(buf) >= size else None


def _page_valid(page: bytes) -> bool:
    return page[4] == 0 and ogg_crc(page[:22] + b"\0\0\0\0" + page[26:]) == int.from_bytes(page[22:26], "little")


class OggOpusToPcm16:
    """Streaming Ogg Opus -> PCM16 LE mono at ``out_rate`` (default 16 kHz). Chunks may be split anywhere.

    Pages are framed and CRC-checked here and only whole, valid pages reach the Opus reader. A damaged page, or bytes
    that are not a page, are skipped up to the next valid ``OggS`` page, and that ``feed`` raises ``AudioError`` (with the
    PCM the chunk's valid pages still gave in ``.pcm``), so one bad page costs one page of audio, never the rest of the
    call. (sphn's own reader keeps failing on every later chunk once it has seen a bad capture pattern.)"""

    def __init__(self, out_rate: int = INPUT_RATE):
        self.out_rate = out_rate
        self._reader = sphn.OpusStreamReader(out_rate)
        self._buf = bytearray()
        self.samples_out = 0

    def feed(self, data: bytes) -> np.ndarray:
        self._buf += data
        parts: list[np.ndarray] = []
        damaged = None
        while True:
            skipped = self._resync()
            damaged = damaged or skipped
            size = _page_size(self._buf)
            if size is None:
                if not self._valid_page_follows():
                    break
                del self._buf[:1]                       # a damaged header claims a body the stream never sends
                damaged = damaged or "invalid Ogg page (bad segment table)"
                continue
            page = bytes(self._buf[:size])
            if not _page_valid(page):
                del self._buf[:1]                       # resync after this capture pattern, not after the page it claims
                damaged = damaged or "invalid Ogg page (version or CRC)"
                continue
            del self._buf[:size]
            try:
                parts.append(np.asarray(self._reader.append_bytes(page), dtype=np.float32).reshape(-1))
            except Exception as error:      # a valid page the codec refuses: start a fresh reader, keep the call
                self._reader = sphn.OpusStreamReader(self.out_rate)
                damaged = damaged or str(error)
        pcm = np.concatenate(parts) if parts else np.zeros(0, dtype=np.float32)
        out = np.clip(np.rint(pcm * 32768.0), -32768, 32767).astype("<i2")
        self.samples_out += len(out)
        if damaged:
            raise AudioError(damaged, out)
        return out

    def _valid_page_follows(self) -> bool:
        """True when a complete, CRC-valid page starts after the incomplete one at the buffer's head. A real page still
        arriving cannot contain one (its body would have to embed a whole page with a matching CRC), so the head's header
        is damaged."""
        at = self._buf.find(b"OggS", 1)
        while at > 0:
            size = _page_size(self._buf[at:])
            if size is not None and _page_valid(bytes(self._buf[at:at + size])):
                return True
            at = self._buf.find(b"OggS", at + 1)
        return False

    def _resync(self) -> str | None:
        """Drop leading bytes that cannot start a page (keeping a possible split ``OggS`` prefix at the end)."""
        at = self._buf.find(b"OggS")
        if at == 0:
            return None
        if at < 0:
            keep = next((k for k in (3, 2, 1) if self._buf.endswith(b"OggS"[:k])), 0)
            at = len(self._buf) - keep
        if at == 0:
            return None
        del self._buf[:at]
        return "invalid Ogg capture pattern"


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


def encoder_lookahead(rate: int) -> int:
    """libopus's algorithmic delay at ``rate`` for sphn's (non-low-delay) encoder: 2.5 ms + 4 ms (``OPUS_GET_LOOKAHEAD``)."""
    return rate // 400 + rate // 250


class Pcm48ToOggOpus:
    """One reply item's outbound stream: 48 kHz PCM16 -> Ogg Opus at ``out_rate``, contiguous and monotonic.

    ``feed`` returns ``(ogg_bytes, samples)`` where ``samples`` is the count of PLAYABLE samples (at ``out_rate``) the bytes
    add: what a decoder that honours the OpusHead pre-skip (RFC 7845 section 4.2, as the Android client does) keeps. That
    is what ``reply.audio.samples`` must say, so truncate/playback positions line up with what the user heard.

    Pre-skip: sphn's writer declares the RFC-recommended 3840 (80 ms at 48 kHz) but puts no audio behind it, so a
    pre-skip-honouring player cut the first 80 ms (less the codec's 6.5 ms delay) of speech from every reply. sphn
    exposes no pre-skip control (``OpusStreamWriter(rate)`` with only ``append_pcm``) and its granules already count
    total decoded samples, which is exactly RFC 7845 for that pre-skip. So the stream starts with ``pre_skip - lookahead``
    samples of silence: the decoder discards that silence plus the codec delay, and plays the reply from its first
    sample, aligned. ``finish`` zero-pads at least one lookahead so the reply's last samples leave the encoder, and to a
    whole 960-sample frame; that padding is decoded and played, and counted.
    """

    def __init__(self, out_rate: int = 24_000):
        if out_rate not in (24_000, 48_000):
            raise AudioError(f"unsupported output rate {out_rate}")
        self.out_rate = out_rate
        self._writer = sphn.OpusStreamWriter(out_rate)
        self._dec = Decimate2() if out_rate == 24_000 else None
        self._fed = 0       # samples handed to the encoder at out_rate (lead-in included)
        self._reported = 0  # playable samples already reported
        self._lookahead = encoder_lookahead(out_rate)
        headers = bytes(self._writer.append_pcm(np.zeros(0, dtype=np.float32)))
        self.pre_skip = opus_head_pre_skip(headers) * out_rate // MODEL_OUT_RATE   # at out_rate
        if self.pre_skip < self._lookahead:
            raise AudioError(f"encoder pre-skip {self.pre_skip} is shorter than its lookahead {self._lookahead}")
        self._head = headers + self._feed_encoder(np.zeros(self.pre_skip - self._lookahead, dtype=np.float32))

    def feed(self, pcm48: bytes) -> tuple[bytes, int]:
        if len(pcm48) % 2:
            raise AudioError("PCM16 patch has an odd byte count")
        x = np.frombuffer(pcm48, dtype="<i2").astype(np.float32) / 32768.0
        if self._dec is not None:
            x = self._dec.process(x)
        return self._encode(x)

    def finish(self) -> tuple[bytes, int]:
        pad = self._lookahead + (-(self._fed + self._lookahead)) % OPUS_FRAME
        return self._encode(np.zeros(pad, dtype=np.float32))

    def _feed_encoder(self, x: np.ndarray) -> bytes:
        out = self._writer.append_pcm(x) if len(x) else b""
        self._fed += len(x)
        return bytes(out)

    def _encode(self, x: np.ndarray) -> tuple[bytes, int]:
        out = self._head + self._feed_encoder(x)
        self._head = b""
        playable = max(0, (self._fed // OPUS_FRAME) * OPUS_FRAME - self.pre_skip)
        samples = playable - self._reported
        self._reported = playable
        return out, samples


def opus_head_pre_skip(stream: bytes) -> int:
    """The OpusHead pre-skip (48 kHz samples) of the stream starting at ``stream``."""
    at = stream.find(b"OpusHead")
    if at < 0 or len(stream) < at + 12:
        raise AudioError("no OpusHead in the stream's first page")
    return int.from_bytes(stream[at + 10:at + 12], "little")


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
