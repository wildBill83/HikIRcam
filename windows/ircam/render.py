"""Compose the displayed image: colorized thermal view, markers and color bar.
The same image is shown on screen, saved by snapshots and written to video."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Optional, Tuple

import cv2
import numpy as np
from PySide6.QtCore import QPointF, QRectF, Qt
from PySide6.QtGui import QColor, QFont, QImage, QPainter, QPen

from .thermal import PALETTES, colorize, fmt

SCALE = 3
BAR_W = 76  # even, so video dimensions stay even


@dataclass
class View:
    palette: str = "Iron"
    lo: float = 20.0
    hi: float = 30.0
    fahrenheit: bool = False
    markers: bool = True
    spot: Optional[Tuple[int, int]] = None   # (x, y) in oriented sensor pixels
    banner: str = ""


def np_to_qimage(rgb: np.ndarray) -> QImage:
    rgb = np.ascontiguousarray(rgb)
    h, w, _ = rgb.shape
    return QImage(rgb.data, w, h, 3 * w, QImage.Format.Format_RGB888).copy()


def qimage_to_np(img: QImage) -> np.ndarray:
    img = img.convertToFormat(QImage.Format.Format_RGB888)
    w, h, bpl = img.width(), img.height(), img.bytesPerLine()
    a = np.frombuffer(img.constBits(), np.uint8, count=bpl * h).reshape(h, bpl)
    return a[:, : w * 3].reshape(h, w, 3).copy()


def render(temps: np.ndarray, v: View) -> QImage:
    h, w = temps.shape
    iw, ih = w * SCALE, h * SCALE
    big = cv2.resize(temps, (iw, ih), interpolation=cv2.INTER_CUBIC)
    rgb = colorize(big, v.palette, v.lo, v.hi)

    out = QImage(iw + BAR_W, ih, QImage.Format.Format_RGB888)
    out.fill(QColor(24, 24, 24))
    p = QPainter(out)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.drawImage(0, 0, np_to_qimage(rgb))
    font = QFont("Segoe UI", 10)
    font.setBold(True)
    p.setFont(font)

    def at(x, y):
        return QPointF((x + 0.5) * SCALE, (y + 0.5) * SCALE)

    def label(pt: QPointF, text: str, color: QColor):
        fm = p.fontMetrics()
        tw, th = fm.horizontalAdvance(text) + 10, fm.height() + 2
        lx = min(max(pt.x() + 10, 2), iw - tw - 2)
        ly = min(max(pt.y() - th - 8, 2), ih - th - 2)
        r = QRectF(lx, ly, tw, th)
        p.fillRect(r, QColor(0, 0, 0, 170))
        p.setPen(color)
        p.drawText(r, Qt.AlignmentFlag.AlignCenter, text)

    def cross(pt: QPointF, color: QColor, size=10):
        for pen in (QPen(QColor(0, 0, 0), 4), QPen(color, 2)):
            p.setPen(pen)
            p.drawLine(QPointF(pt.x() - size, pt.y()), QPointF(pt.x() + size, pt.y()))
            p.drawLine(QPointF(pt.x(), pt.y() - size), QPointF(pt.x(), pt.y() + size))

    def ring(pt: QPointF, color: QColor, r=7):
        for pen in (QPen(QColor(0, 0, 0), 4), QPen(color, 2)):
            p.setPen(pen)
            p.setBrush(Qt.BrushStyle.NoBrush)
            p.drawEllipse(pt, r, r)

    if v.markers:
        cy, cx = h // 2, w // 2
        c = at(cx, cy)
        cross(c, QColor(255, 255, 255))
        label(c, fmt(temps[cy, cx], v.fahrenheit), QColor(255, 255, 255))
        ymax, xmax = np.unravel_index(int(np.argmax(temps)), temps.shape)
        ymin, xmin = np.unravel_index(int(np.argmin(temps)), temps.shape)
        pmax, pmin = at(xmax, ymax), at(xmin, ymin)
        ring(pmax, QColor(255, 60, 60))
        label(pmax, "▲ " + fmt(temps[ymax, xmax], v.fahrenheit), QColor(255, 120, 120))
        ring(pmin, QColor(80, 160, 255))
        label(pmin, "▼ " + fmt(temps[ymin, xmin], v.fahrenheit), QColor(140, 200, 255))

    if v.spot is not None:
        sx, sy = v.spot
        if 0 <= sx < w and 0 <= sy < h:
            sp = at(sx, sy)
            cross(sp, QColor(60, 255, 120), 8)
            ring(sp, QColor(60, 255, 120), 5)
            label(sp, fmt(temps[sy, sx], v.fahrenheit), QColor(120, 255, 160))

    if v.banner:
        r = QRectF(0, 0, iw, 22)
        p.fillRect(r, QColor(160, 90, 0, 200))
        p.setPen(QColor(255, 255, 255))
        p.drawText(r, Qt.AlignmentFlag.AlignCenter, v.banner)

    # color bar
    lut = PALETTES[v.palette][::-1]
    bar = np.repeat(lut[:, None, :], 14, axis=1)
    top, bottom = 26, ih - 26
    bx = iw + 8
    p.drawImage(QRectF(bx, top, 14, bottom - top), np_to_qimage(bar))
    p.setPen(QColor(220, 220, 220))
    small = QFont("Segoe UI", 8)
    p.setFont(small)
    for frac in (0.0, 0.25, 0.5, 0.75, 1.0):
        y = bottom - frac * (bottom - top)
        val = v.lo + frac * (v.hi - v.lo)
        p.drawLine(QPointF(bx + 14, y), QPointF(bx + 18, y))
        p.drawText(QRectF(bx + 19, y - 8, BAR_W - 27, 16),
                   Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter,
                   fmt(val, v.fahrenheit))
    p.end()
    return out
