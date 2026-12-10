"""Plugin-side energy VAD. AmphionLive emits no user-turn events (see the package docstring and the tracker), so ``user.speech_*`` are derived here
from the 16 kHz PCM that is forwarded to the model. This is the plugin's decision, hence ``speech_boundaries: plugin_vad``."""
from __future__ import annotations

import numpy as np

BLOCK = 320  # 20 ms at 16 kHz


class EnergyVad:
    def __init__(self, rms: float, start_ms: int, end_ms: int):
        self.rms = rms
        self.start_blocks = max(1, start_ms // 20)
        self.end_blocks = max(1, end_ms // 20)
        self._buf = np.zeros(0, dtype=np.int16)
        self._pos = 0            # 16 kHz sample index of the start of _buf
        self._voiced_run = 0
        self._run_start = 0
        self._quiet_run = 0
        self.speaking = False
        self._last_voiced_end = 0

    def force_start(self, at_sample: int | None = None) -> None:
        """The model heard speech first (a native yield): treat the user as speaking from now."""
        if not self.speaking:
            self.speaking = True
            self._quiet_run = 0
            self._last_voiced_end = self.position

    @property
    def position(self) -> int:
        """16 kHz samples consumed so far (whole blocks)."""
        return self._pos

    def feed(self, pcm: np.ndarray) -> list[tuple[str, int]]:
        """Returns ``[("start", onset_sample), ("end", end_sample)]`` events in order (16 kHz sample indices)."""
        out: list[tuple[str, int]] = []
        self._buf = np.concatenate([self._buf, pcm])
        while len(self._buf) >= BLOCK:
            block, self._buf = self._buf[:BLOCK], self._buf[BLOCK:]
            level = float(np.sqrt(np.mean((block.astype(np.float32) / 32768.0) ** 2)))
            voiced = level >= self.rms
            if voiced:
                if self._voiced_run == 0:
                    self._run_start = self._pos
                self._voiced_run += 1
                self._quiet_run = 0
                self._last_voiced_end = self._pos + BLOCK
                if not self.speaking and self._voiced_run >= self.start_blocks:
                    self.speaking = True
                    out.append(("start", self._run_start))
            else:
                self._voiced_run = 0
                if self.speaking:
                    self._quiet_run += 1
                    if self._quiet_run >= self.end_blocks:
                        self.speaking = False
                        out.append(("end", self._last_voiced_end))
            self._pos += BLOCK
        return out
