"""Direct-USB driver for the HIKMICRO / HTI 256x192 thermal camera (USB 2bdf:0102).

On Windows the camera must be bound to WinUSB (install it with Zadig on the
"HikCamera" composite parent). On Linux the uvcvideo driver is detached while the
app runs and reattached on close; a udev rule (linux/packaging/70-ircam.rules)
gives the logged-in user access to the device. The protocol is documented in ../../PROTOCOL.md.
"""
from __future__ import annotations

import struct
import sys
import threading
import time
from typing import Callable, Optional

import usb.core
import usb.util

try:
    import libusb_package
except ImportError:  # pragma: no cover
    libusb_package = None

VID, PID = 0x2BDF, 0x0102
IS_LINUX = sys.platform.startswith("linux")

# UVC request codes
SET_CUR, GET_CUR, GET_LEN = 0x01, 0x81, 0x85
VS_PROBE, VS_COMMIT = 0x01, 0x02
STREAM_INTF = 1
XU_UNIT = 10

# Vendor XU selectors
SEL_MODE, SEL_VERSION, SEL_CONFIG = 3, 4, 5
# Mode 3 = default stream: full-resolution 256x192 sensor plane + preview + metadata.
# (Mode 8, the "calibrated" stream documented for other units, produces a tiled,
# line-scrambled image on this camera, so it is not used.)
MODE_DEFAULT = 3

# UVC payload header flags
FID, EOF, ERR = 0x01, 0x02, 0x40


class CameraNotFound(RuntimeError):
    pass


def _backend():
    if libusb_package is not None:
        return libusb_package.get_libusb1_backend()
    return None


def find_device():
    return usb.core.find(idVendor=VID, idProduct=PID, backend=_backend())


class HikCamera:
    """Opens the camera, streams frames on a background thread and calls
    ``on_frame(bytes)`` with every complete raw frame."""

    def __init__(self, want_mode: int = MODE_DEFAULT, timeout_ms: int = 2000):
        self.want_mode = want_mode
        self.timeout_ms = timeout_ms
        self.dev = None
        self.ep_in = None
        self.payload_size = 0
        self.frame_size_hint = 0
        self.initial_mode: Optional[int] = None
        self.mode: Optional[int] = None
        self.version: Optional[str] = None
        self.mode_switch_error: Optional[str] = None
        self.mode_switched_at: Optional[float] = None  # time.monotonic()
        self._thread: Optional[threading.Thread] = None
        self._stop = threading.Event()
        self._claimed: list[int] = []
        self._detached: list[int] = []

    # ---------------------------------------------------------------- control
    def _ctrl(self, request: int, selector: int, index: int, data_or_len):
        req_type = 0xA1 if request & 0x80 else 0x21
        return self.dev.ctrl_transfer(req_type, request, selector << 8, index,
                                      data_or_len, self.timeout_ms)

    def _xu(self, request: int, selector: int, data_or_len):
        return self._ctrl(request, selector, XU_UNIT << 8, data_or_len)

    def _xu_len(self, selector: int) -> int:
        raw = bytes(self._xu(GET_LEN, selector, 4))
        n = int.from_bytes(raw.ljust(4, b"\0")[:4], "little")
        if not 2 <= n <= 512:
            raise IOError(f"XU selector {selector}: bad GET_LEN {n}")
        return n

    def read_version(self) -> str:
        n = self._xu_len(SEL_VERSION)
        return bytes(self._xu(GET_CUR, SEL_VERSION, n)).split(b"\0")[0].decode("ascii", "replace")

    def read_mode(self) -> int:
        self._xu(SET_CUR, SEL_CONFIG, bytes([3, 5]))
        n = self._xu_len(SEL_MODE)
        return bytes(self._xu(GET_CUR, SEL_MODE, n))[1]

    def write_mode(self, mode: int) -> int:
        """Set the stream mode and return the mode read back."""
        self._xu(SET_CUR, SEL_CONFIG, bytes([3, 5]))
        n = self._xu_len(SEL_MODE)
        self._xu(SET_CUR, SEL_MODE, bytes([1, mode]).ljust(n, b"\0"))
        return self.read_mode()

    # ---------------------------------------------------------------- open/close
    def open(self):
        dev = find_device()
        if dev is None:
            raise CameraNotFound("Thermal camera (2bdf:0102) not found. Is it plugged in" +
                                 ("?" if IS_LINUX else " and bound to the WinUSB driver?"))
        self.dev = dev
        try:
            self._open_claimed(dev)
        except usb.core.USBError as e:
            if IS_LINUX and e.errno == 13:
                raise PermissionError(
                    "No permission to open the camera (2bdf:0102). Install the udev rule "
                    "(the .deb does this), then unplug and replug the camera.") from e
            raise

    def _open_claimed(self, dev):
        if IS_LINUX:
            for i in (0, STREAM_INTF):
                try:
                    if dev.is_kernel_driver_active(i):
                        dev.detach_kernel_driver(i)
                        self._detached.append(i)
                except NotImplementedError:
                    pass
        try:
            cfg = dev.get_active_configuration()
        except usb.core.USBError:
            dev.set_configuration()
            cfg = dev.get_active_configuration()
        for i in (0, STREAM_INTF):
            usb.util.claim_interface(dev, i)
            self._claimed.append(i)

        intf = usb.util.find_descriptor(cfg, bInterfaceNumber=STREAM_INTF)
        self.ep_in = usb.util.find_descriptor(
            intf,
            custom_match=lambda e: usb.util.endpoint_direction(e.bEndpointAddress) == usb.util.ENDPOINT_IN
            and usb.util.endpoint_type(e.bmAttributes) == usb.util.ENDPOINT_TYPE_BULK)
        if self.ep_in is None:
            raise IOError("Bulk IN endpoint not found on streaming interface")

        try:
            self.version = self.read_version()
        except usb.core.USBError:
            self.version = None
        try:
            self.initial_mode = self.read_mode()
        except usb.core.USBError:
            self.initial_mode = None
        if self.initial_mode == self.want_mode:
            # Already in the wanted mode: no switch, no warm-up needed.
            self.mode = self.want_mode
            self.mode_switched_at = time.monotonic() - 3600
        self._probe_commit()

    def _probe_commit(self):
        probe = struct.pack("<HBBI", 1, 1, 1, 400000).ljust(34, b"\0")
        self._ctrl(SET_CUR, VS_PROBE, STREAM_INTF, probe)
        got = bytes(self._ctrl(GET_CUR, VS_PROBE, STREAM_INTF, 34))
        self.frame_size_hint = struct.unpack_from("<I", got, 18)[0]
        self.payload_size = struct.unpack_from("<I", got, 22)[0] or 16384
        self._ctrl(SET_CUR, VS_COMMIT, STREAM_INTF, got)

    def close(self):
        self.stop()
        if self.dev is None:
            return
        if self.initial_mode is not None and self.mode not in (None, self.initial_mode):
            try:
                self.write_mode(self.initial_mode)
            except usb.core.USBError:
                pass
        for i in self._claimed:
            try:
                usb.util.release_interface(self.dev, i)
            except usb.core.USBError:
                pass
        self._claimed.clear()
        usb.util.dispose_resources(self.dev)
        # Linux: hand the camera back to uvcvideo so other apps see the webcam again.
        for i in self._detached:
            try:
                self.dev.attach_kernel_driver(i)
            except (usb.core.USBError, NotImplementedError):
                pass
        self._detached.clear()
        self.dev = None

    # ---------------------------------------------------------------- streaming
    def start(self, on_frame: Callable[[bytes], None],
              on_error: Optional[Callable[[Exception], None]] = None):
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, args=(on_frame, on_error),
                                        name="hikcam-reader", daemon=True)
        self._thread.start()

    def stop(self):
        self._stop.set()
        t = self._thread
        if t is not None and t is not threading.current_thread():
            t.join(timeout=3)
        self._thread = None

    def frames(self):
        """Synchronous generator of raw frames (for tools / tests)."""
        yield from self._iter_frames()

    def _iter_frames(self):
        buf = bytearray()
        fid = None
        bad = False
        size = max(self.payload_size, 512)
        frames_seen = 0
        while not self._stop.is_set():
            try:
                data = self.ep_in.read(size, self.timeout_ms)
            except usb.core.USBTimeoutError:
                continue
            n = len(data)
            if n < 2:
                continue
            hlen, flags = data[0], data[1]
            if hlen < 2 or hlen > n:
                bad = True
                continue
            f = flags & FID
            if fid is not None and f != fid and buf:
                if not bad:
                    frames_seen += 1
                    yield bytes(buf)
                buf = bytearray()
                bad = False
            fid = f
            if flags & ERR:
                bad = True
            buf += data[hlen:]
            if flags & EOF:
                if not bad and buf:
                    frames_seen += 1
                    yield bytes(buf)
                buf = bytearray()
                bad = False
            # Mode switch only works once streaming is running.
            if self.mode is None and frames_seen >= 5:
                self._switch_mode()

    def _switch_mode(self):
        self.mode_switched_at = time.monotonic()
        try:
            self.mode = self.write_mode(self.want_mode)
            if self.mode != self.want_mode:
                self.mode_switch_error = f"camera reports mode {self.mode}"
        except usb.core.USBError as e:
            self.mode_switch_error = str(e)
            self.mode = -1

    def _run(self, on_frame, on_error):
        try:
            for frame in self._iter_frames():
                on_frame(frame)
        except Exception as e:  # device unplugged, etc.
            if on_error is not None and not self._stop.is_set():
                on_error(e)
