"""Frame parsing, temperature conversion, palettes and orientation."""
from __future__ import annotations

import struct
from collections import deque
from dataclasses import dataclass
from typing import Optional, Tuple

import numpy as np

W, H = 256, 192
DEFAULT_FRAME = W * 392 * 2          # 200704 bytes, YUYV 256x392
DEFAULT_META_OFF = 388 * W * 2       # 198656


def code_to_c(code):
    return code / 64.0 - 50.0


@dataclass
class ThermalFrame:
    temps: np.ndarray          # (H, W) float32 °C
    calibrated: bool           # True = absolute °C (anchored to the camera's readings)
    note: str = ""


class Calibrator:
    """Maps sensor counts to °C.

    The camera reports its own min / max / center temperatures (code/64-50) in the
    metadata block, refreshed ~2.5x per second. Each refresh contributes three
    (count, °C) reference points; a line is fitted through the points of the last
    few refreshes, with outlier rejection, so a lagging refresh on a moving scene
    does not throw the whole image off.
    """

    def __init__(self, refreshes: int = 6):
        self.points: deque = deque(maxlen=3 * refreshes)
        self.last_key = None
        self.fit: Optional[Tuple[float, float]] = None

    def update(self, counts: np.ndarray, meta) -> Optional[Tuple[float, float]]:
        key = (meta[2], meta[5], meta[9])
        if key != self.last_key:
            self.last_key = key
            t_max, t_min, t_cen = code_to_c(meta[2]), code_to_c(meta[5]), code_to_c(meta[9])
            c_min, c_max = float(counts.min()), float(counts.max())
            c_cen = float(counts[H // 2 - 1:H // 2 + 1, W // 2 - 1:W // 2 + 1].mean())
            if c_max > c_min and t_max > t_min and -60 < t_min and t_max < 700:
                self.points.extend([(c_min, t_min), (c_cen, t_cen), (c_max, t_max)])
                self._refit()
        return self.fit

    def _refit(self):
        p = np.array(self.points, dtype=np.float64)
        x, y = p[:, 0], p[:, 1]
        if len(p) < 3 or np.ptp(x) <= 0:
            return
        slope, icpt = np.polyfit(x, y, 1)
        r = np.abs(y - (icpt + slope * x))
        keep = r <= max(0.5, 3.0 * float(np.median(r)))
        if keep.sum() >= 3 and not keep.all() and np.ptp(x[keep]) > 0:
            slope, icpt = np.polyfit(x[keep], y[keep], 1)
        if slope > 0:
            self.fit = (float(slope), float(icpt))


def parse_frame(buf: bytes, cal: Optional[Calibrator] = None) -> Optional[ThermalFrame]:
    """Decode a default-stream frame (YUYV 256x392 container).

    Rows 0-191 hold the full-resolution sensor plane (LE u16 counts), converted to
    °C with ``cal`` (a fresh one-frame Calibrator if none is given). Returns None
    for frames of any other format.
    """
    if len(buf) < DEFAULT_FRAME:
        return None
    counts = np.frombuffer(buf, "<u2", count=W * H, offset=0).reshape(H, W).astype(np.float32)
    meta = struct.unpack_from("<10H", buf, DEFAULT_META_OFF)
    if meta[0] == 0xFFFF and meta[1] == 0xEEEE:
        fit = (cal or Calibrator()).update(counts, meta)
        if fit is not None:
            slope, icpt = fit
            return ThermalFrame((icpt + slope * counts).astype(np.float32), True)
    # No usable metadata: raw counts, relative scale only.
    return ThermalFrame(counts, False, "relative scale only (no camera reference data)")

def orient(a: np.ndarray, rotation: int, flip_h: bool, flip_v: bool) -> np.ndarray:
    if flip_h:
        a = a[:, ::-1]
    if flip_v:
        a = a[::-1, :]
    if rotation % 360:
        a = np.rot90(a, k=-(rotation // 90) % 4)
    return np.ascontiguousarray(a)


# ------------------------------------------------------------------ palettes
_STOPS = {
    "Iron": [(0.00, (0, 0, 0)), (0.15, (32, 0, 96)), (0.35, (150, 0, 150)),
             (0.55, (230, 60, 30)), (0.75, (255, 150, 0)), (0.90, (255, 225, 60)),
             (1.00, (255, 255, 255))],
    "Rainbow": [(0.00, (0, 0, 128)), (0.15, (0, 0, 255)), (0.35, (0, 255, 255)),
                (0.50, (0, 255, 0)), (0.65, (255, 255, 0)), (0.85, (255, 0, 0)),
                (1.00, (128, 0, 0))],
    "White hot": [(0.0, (0, 0, 0)), (1.0, (255, 255, 255))],
    "Black hot": [(0.0, (255, 255, 255)), (1.0, (0, 0, 0))],
}


def _lut(stops) -> np.ndarray:
    x = np.linspace(0, 1, 256)
    pos = [s[0] for s in stops]
    return np.stack([np.interp(x, pos, [s[1][c] for s in stops]) for c in range(3)],
                    axis=1).astype(np.uint8)


PALETTES = {name: _lut(stops) for name, stops in _STOPS.items()}


def colorize(temps: np.ndarray, palette: str, lo: float, hi: float) -> np.ndarray:
    """Map temperatures to an RGB uint8 image."""
    span = max(hi - lo, 1e-3)
    idx = np.clip((temps - lo) * (255.0 / span), 0, 255).astype(np.uint8)
    return PALETTES[palette][idx]


def to_unit(c: float, fahrenheit: bool) -> float:
    return c * 1.8 + 32.0 if fahrenheit else c


def fmt(c: float, fahrenheit: bool) -> str:
    return f"{to_unit(c, fahrenheit):.1f}°{'F' if fahrenheit else 'C'}"
