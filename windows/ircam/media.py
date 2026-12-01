"""Snapshots (PNG + CSV + NPY) and MP4 recording."""
from __future__ import annotations

import datetime as _dt
import sys
from pathlib import Path
from typing import Optional

import cv2
import numpy as np
from PySide6.QtCore import QStandardPaths
from PySide6.QtGui import QImage

from .render import qimage_to_np


def _folder(kind) -> Path:
    base = QStandardPaths.writableLocation(kind) or str(Path.home())
    d = Path(base) / "IRCam"
    d.mkdir(parents=True, exist_ok=True)
    return d


def pictures_dir() -> Path:
    return _folder(QStandardPaths.StandardLocation.PicturesLocation)


def videos_dir() -> Path:
    return _folder(QStandardPaths.StandardLocation.MoviesLocation)


def _stamp() -> str:
    return _dt.datetime.now().strftime("IRCam_%Y%m%d_%H%M%S")


def save_snapshot(image: QImage, temps_c: np.ndarray) -> Path:
    """Save the displayed image as PNG plus the temperature matrix (°C) as CSV and NPY."""
    base = pictures_dir() / _stamp()
    image.save(str(base.with_suffix(".png")))
    np.savetxt(base.with_suffix(".csv"), temps_c, fmt="%.2f", delimiter=",")
    np.save(base.with_suffix(".npy"), temps_c.astype(np.float32))
    return base.with_suffix(".png")


class Recorder:
    def __init__(self, width: int, height: int, fps: float = 25.0):
        self.size = (width, height)
        self.path = videos_dir() / (_stamp() + ".mp4")
        self.writer: Optional[cv2.VideoWriter] = None
        # Prefer H.264 through Windows Media Foundation; fall back to MPEG-4 Part 2
        # (the only MP4 encoder in the pip OpenCV build on Linux).
        attempts = []
        if sys.platform == "win32" and hasattr(cv2, "CAP_MSMF"):
            attempts.append((cv2.CAP_MSMF, "H264"))
        attempts.append((cv2.CAP_ANY, "mp4v"))
        for api, cc in attempts:
            w = cv2.VideoWriter(str(self.path), api, cv2.VideoWriter_fourcc(*cc), fps, self.size)
            if w.isOpened():
                self.writer, self.codec = w, cc
                break
        if self.writer is None:
            raise RuntimeError("No MP4 encoder available")

    def write(self, image: QImage):
        rgb = qimage_to_np(image)
        W, H = self.size
        h, w = rgb.shape[:2]
        if (w, h) != (W, H):
            # orientation changed mid-recording: fit inside the frame, keep aspect
            s = min(W / w, H / h)
            nw, nh = max(1, int(w * s)), max(1, int(h * s))
            canvas = np.zeros((H, W, 3), np.uint8)
            x, y = (W - nw) // 2, (H - nh) // 2
            canvas[y:y + nh, x:x + nw] = cv2.resize(rgb, (nw, nh), interpolation=cv2.INTER_AREA)
            rgb = canvas
        self.writer.write(cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR))

    def close(self) -> Path:
        if self.writer is not None:
            self.writer.release()
            self.writer = None
        return self.path
