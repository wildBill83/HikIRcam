"""IRCam - live viewer for the HIKMICRO/HTI 256x192 USB thermal camera."""
from __future__ import annotations

import os
import sys
import threading
import time
from typing import Optional

import cv2
import numpy as np
from PySide6.QtCore import QObject, QPointF, QRectF, Qt, QTimer, QUrl, Signal
from PySide6.QtGui import QAction, QDesktopServices, QImage, QKeySequence, QPainter
from PySide6.QtWidgets import (QApplication, QCheckBox, QComboBox, QDoubleSpinBox, QLabel,
                               QMainWindow, QMessageBox, QSizePolicy, QToolBar, QWidget)

from . import media
from .render import BAR_W, SCALE, View, render
from .thermal import PALETTES, Calibrator, ThermalFrame, fmt, orient, parse_frame
from .usb_camera import CameraNotFound, HikCamera


class CameraLink(QObject):
    """Owns the USB camera; hands the newest parsed frame to the GUI thread."""
    frameReady = Signal()
    lost = Signal(str)

    def __init__(self):
        super().__init__()
        self.cam: Optional[HikCamera] = None
        self.cal = Calibrator()
        self._latest: Optional[ThermalFrame] = None
        self._lock = threading.Lock()
        self._times: list[float] = []

    @property
    def connected(self) -> bool:
        return self.cam is not None

    def connect_camera(self):
        cam = HikCamera()
        cam.open()
        self.cal = Calibrator()
        self.cam = cam
        cam.start(self._on_raw, lambda e: self.lost.emit(str(e)))

    def disconnect_camera(self):
        cam, self.cam = self.cam, None
        if cam is not None:
            try:
                cam.close()
            except Exception:
                pass

    WARMUP_S = 2.0  # frames right after the mode switch are unsettled

    def _on_raw(self, raw: bytes):
        cam = self.cam
        if cam is None or cam.mode_switched_at is None \
                or time.monotonic() - cam.mode_switched_at < self.WARMUP_S:
            return
        fr = parse_frame(raw, self.cal)
        if fr is None:
            return
        now = time.monotonic()
        with self._lock:
            self._times = [t for t in self._times if now - t < 2.0] + [now]
            pending = self._latest is not None
            self._latest = fr
        if not pending:
            self.frameReady.emit()

    def take(self) -> Optional[ThermalFrame]:
        with self._lock:
            fr, self._latest = self._latest, None
        return fr

    def fps(self) -> float:
        with self._lock:
            t = self._times
            return (len(t) - 1) / (t[-1] - t[0]) if len(t) > 1 and t[-1] > t[0] else 0.0


class ThermalView(QWidget):
    """Draws the composed image scaled to fit and reports sensor coordinates."""
    hovered = Signal(object)   # (x, y) or None
    clicked = Signal(object)   # (x, y) or None (right click = clear)

    def __init__(self):
        super().__init__()
        self.image: Optional[QImage] = None
        self.sensor_size = (256, 192)   # oriented (w, h)
        self._target = QRectF()
        self.setMouseTracking(True)
        self.setMinimumSize(320, 240)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding)
        self.placeholder = "Waiting for camera…"

    def set_image(self, img: QImage, sensor_size):
        self.image, self.sensor_size = img, sensor_size
        self.update()

    def paintEvent(self, _):
        p = QPainter(self)
        p.fillRect(self.rect(), Qt.GlobalColor.black)
        if self.image is None:
            p.setPen(Qt.GlobalColor.lightGray)
            p.drawText(self.rect(), Qt.AlignmentFlag.AlignCenter, self.placeholder)
            return
        iw, ih = self.image.width(), self.image.height()
        s = min(self.width() / iw, self.height() / ih)
        w, h = iw * s, ih * s
        self._target = QRectF((self.width() - w) / 2, (self.height() - h) / 2, w, h)
        p.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform)
        p.drawImage(self._target, self.image)

    def _sensor_at(self, pos: QPointF):
        if self.image is None or self._target.isEmpty():
            return None
        s = self._target.width() / self.image.width()
        x = (pos.x() - self._target.x()) / s / SCALE
        y = (pos.y() - self._target.y()) / s / SCALE
        w, h = self.sensor_size
        if 0 <= x < w and 0 <= y < h:
            return int(x), int(y)
        return None

    def mouseMoveEvent(self, e):
        self.hovered.emit(self._sensor_at(e.position()))

    def leaveEvent(self, _):
        self.hovered.emit(None)

    def mousePressEvent(self, e):
        if e.button() == Qt.MouseButton.RightButton:
            self.clicked.emit(None)
        else:
            pt = self._sensor_at(e.position())
            if pt is not None:
                self.clicked.emit(pt)


class MainWindow(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle("IRCam")
        self.resize(1180, 800)
        self.link = CameraLink()
        self.link.frameReady.connect(self._on_frame)
        self.link.lost.connect(self._on_lost)
        self.view_state = View()
        self.rotation = 0
        self.temps: Optional[np.ndarray] = None      # displayed (maybe smoothed), oriented
        self.raw_temps: Optional[np.ndarray] = None  # camera values, oriented
        self._avg: Optional[np.ndarray] = None
        self.last_image: Optional[QImage] = None
        self.recorder: Optional[media.Recorder] = None
        self.hover = None
        self.calibrated = True

        self.view = ThermalView()
        self.view.hovered.connect(self._on_hover)
        self.view.clicked.connect(self._on_click)
        self.setCentralWidget(self.view)
        self._build_toolbar()

        self.status = QLabel()
        self.readout = QLabel()
        self.statusBar().addWidget(self.status, 1)
        self.statusBar().addPermanentWidget(self.readout)

        self.retry = QTimer(self, interval=1500, timeout=self._try_connect)
        self.retry.start()
        self.tick = QTimer(self, interval=500, timeout=self._update_status)
        self.tick.start()
        QTimer.singleShot(0, self._try_connect)

    # ------------------------------------------------------------ UI
    def _build_toolbar(self):
        tb = QToolBar("Controls")
        tb.setMovable(False)
        self.addToolBar(tb)

        tb.addWidget(QLabel(" Palette "))
        self.palette = QComboBox()
        self.palette.addItems(list(PALETTES))
        self.palette.currentTextChanged.connect(lambda t: self._set(palette=t))
        tb.addWidget(self.palette)
        tb.addSeparator()

        rot = QAction("Rotate ⟳", self, shortcut="Ctrl+R", triggered=self._rotate)
        tb.addAction(rot)
        self.flip_h = QAction("Flip ↔", self, checkable=True, triggered=self._redraw)
        self.flip_v = QAction("Flip ↕", self, checkable=True, triggered=self._redraw)
        tb.addAction(self.flip_h)
        tb.addAction(self.flip_v)
        tb.addSeparator()

        self.unit_f = QAction("°F", self, checkable=True,
                              triggered=lambda c: self._set(fahrenheit=c))
        tb.addAction(self.unit_f)
        self.markers = QCheckBox("Markers")
        self.markers.setChecked(True)
        self.markers.toggled.connect(lambda c: self._set(markers=c))
        tb.addWidget(self.markers)
        self.smooth = QCheckBox("Smooth")
        self.smooth.setToolTip("Average two frames and lightly blur (display and readouts only;\n"
                               "snapshot CSV/NPY always holds the camera's unfiltered values)")
        self.smooth.setChecked(True)
        tb.addWidget(self.smooth)
        tb.addSeparator()

        self.lock = QCheckBox("Lock range")
        self.lock.toggled.connect(self._lock_toggled)
        tb.addWidget(self.lock)
        self.lo_box, self.hi_box = QDoubleSpinBox(), QDoubleSpinBox()
        for b in (self.lo_box, self.hi_box):
            b.setRange(-40, 600)
            b.setDecimals(1)
            b.setSuffix(" °C")
            b.setEnabled(False)
            b.valueChanged.connect(self._range_edited)
            tb.addWidget(b)
        tb.addSeparator()

        self.snap_act = QAction("📷 Snapshot", self, shortcut=QKeySequence(Qt.Key.Key_Space),
                                triggered=self._snapshot)
        self.rec_act = QAction("⏺ Record", self, checkable=True, shortcut="R",
                               triggered=self._toggle_record)
        tb.addAction(self.snap_act)
        tb.addAction(self.rec_act)
        tb.addAction(QAction("📂 Folder", self, triggered=lambda: QDesktopServices.openUrl(
            QUrl.fromLocalFile(str(media.pictures_dir())))))
        tb.addSeparator()
        tb.addAction(QAction("⛶ Full screen", self, shortcut="F11", triggered=self._fullscreen))
        self.addAction(QAction(self, shortcut="Esc", triggered=lambda: self.isFullScreen()
                               and self.showNormal()))

    def _set(self, **kw):
        for k, val in kw.items():
            setattr(self.view_state, k, val)
        self._redraw()

    def _rotate(self):
        self.rotation = (self.rotation + 90) % 360
        self.view_state.spot = None
        self._redraw()

    def _fullscreen(self):
        self.showNormal() if self.isFullScreen() else self.showFullScreen()

    def _lock_toggled(self, on):
        for b in (self.lo_box, self.hi_box):
            b.blockSignals(True)
            b.setEnabled(on)
        self.lo_box.setValue(self.view_state.lo)
        self.hi_box.setValue(self.view_state.hi)
        for b in (self.lo_box, self.hi_box):
            b.blockSignals(False)

    def _range_edited(self):
        if self.lock.isChecked() and self.hi_box.value() > self.lo_box.value():
            self._set(lo=self.lo_box.value(), hi=self.hi_box.value())

    # ------------------------------------------------------------ camera
    def _try_connect(self):
        if self.link.connected:
            return
        try:
            self.link.connect_camera()
            self.view.placeholder = "Starting stream…"
            self.view.update()
        except CameraNotFound:
            hint = ("it must use the WinUSB driver - see README" if sys.platform == "win32"
                    else "USB 2bdf:0102")
            self.view.placeholder = ("Waiting for camera…\n\nPlug in the thermal camera "
                                     f"({hint}).")
            self.view.image = None
            self.view.update()
        except Exception as e:  # noqa: BLE001
            self.link.disconnect_camera()
            self.view.placeholder = f"Camera error: {e}\nRetrying…"
            self.view.image = None
            self.view.update()

    def _on_lost(self, msg):
        self.link.disconnect_camera()
        if self.recorder is not None:
            self._toggle_record(False)
            self.rec_act.setChecked(False)
        self.view.image = None
        self.view.placeholder = f"Camera disconnected ({msg}). Waiting…"
        self.view.update()

    def _on_frame(self):
        fr = self.link.take()
        if fr is None:
            return
        self.calibrated = fr.calibrated
        self.view_state.banner = "" if fr.calibrated else fr.note
        o = (self.rotation, self.flip_h.isChecked(), self.flip_v.isChecked())
        self.raw_temps = orient(fr.temps, *o)
        if self.smooth.isChecked():
            # Light noise reduction: short temporal average plus a slight blur.
            if self._avg is None or self._avg.shape != fr.temps.shape:
                self._avg = fr.temps.copy()
            else:
                self._avg += 0.5 * (fr.temps - self._avg)
            self.temps = cv2.GaussianBlur(orient(self._avg, *o), (0, 0), 0.6)
        else:
            self._avg = None
            self.temps = self.raw_temps
        if not self.lock.isChecked():
            lo, hi = float(self.temps.min()), float(self.temps.max())
            if hi - lo < 3.0:
                mid = (hi + lo) / 2
                lo, hi = mid - 1.5, mid + 1.5
            v = self.view_state
            a = 0.25 if v.hi > v.lo else 1.0
            v.lo += a * (lo - v.lo)
            v.hi += a * (hi - v.hi)
        self._redraw(record=True)

    def _redraw(self, *_, record=False):
        # Orientation changes take effect on the next frame (~40 ms).
        if self.temps is None:
            return
        img = render(self.temps, self.view_state)
        self.last_image = img
        h, w = self.temps.shape
        self.view.set_image(img, (w, h))
        if record and self.recorder is not None:
            self.recorder.write(img)
        self._update_readout()

    def _on_hover(self, pt):
        self.hover = pt
        self._update_readout()

    def _on_click(self, pt):
        self.view_state.spot = pt
        self._redraw()

    def _update_readout(self):
        t, v = self.temps, self.view_state
        if t is None:
            self.readout.setText("")
            return
        parts = [f"Min {fmt(t.min(), v.fahrenheit)}", f"Max {fmt(t.max(), v.fahrenheit)}",
                 f"Center {fmt(t[t.shape[0] // 2, t.shape[1] // 2], v.fahrenheit)}"]
        if self.hover is not None:
            x, y = self.hover
            if y < t.shape[0] and x < t.shape[1]:
                parts.append(f"Cursor {fmt(t[y, x], v.fahrenheit)}")
        self.readout.setText("   ".join(parts) + "  ")

    def _update_status(self):
        if not self.link.connected:
            self.status.setText("Disconnected")
            return
        cam = self.link.cam
        mode = ("°C" if self.calibrated else "relative scale only")
        if cam.mode_switch_error:
            mode += f" (mode switch failed: {cam.mode_switch_error})"
        rec = f"   ● REC {self.recorder.path.name}" if self.recorder else ""
        self.status.setText(f"Connected · {mode} · {self.link.fps():.1f} fps{rec}")

    # ------------------------------------------------------------ media
    def _snapshot(self):
        if self.last_image is None or self.raw_temps is None:
            return
        path = media.save_snapshot(self.last_image, self.raw_temps)
        self.statusBar().showMessage(f"Saved {path} (+ .csv, .npy)", 5000)

    def _toggle_record(self, on):
        if on:
            if self.last_image is None:
                self.rec_act.setChecked(False)
                return
            try:
                self.recorder = media.Recorder(self.last_image.width(), self.last_image.height())
            except Exception as e:  # noqa: BLE001
                self.rec_act.setChecked(False)
                QMessageBox.warning(self, "IRCam", f"Cannot start recording: {e}")
                return
            self.rec_act.setText("⏹ Stop")
        else:
            if self.recorder is not None:
                path = self.recorder.close()
                self.recorder = None
                self.statusBar().showMessage(f"Saved video {path}", 6000)
            self.rec_act.setText("⏺ Record")

    def closeEvent(self, e):
        if self.recorder is not None:
            self.recorder.close()
        self.retry.stop()
        self.link.disconnect_camera()
        super().closeEvent(e)


def main():
    app = QApplication(sys.argv)
    app.setApplicationName("IRCam")
    app.setDesktopFileName("ircam")  # Linux: match ircam.desktop for the taskbar icon
    w = MainWindow()
    w.show()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
