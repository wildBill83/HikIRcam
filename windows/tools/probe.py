"""Diagnostic: check the camera protocol and save a few raw frames.

    python tools/probe.py [--seconds 10] [--out DIR] [--mode 8]
"""
import argparse
import collections
import os
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import numpy as np  # noqa: E402

from ircam.thermal import parse_frame  # noqa: E402
from ircam.usb_camera import HikCamera  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--seconds", type=float, default=10)
    ap.add_argument("--mode", type=int, default=3)
    ap.add_argument("--out", default=os.path.join(os.path.dirname(__file__), "..", "probe_out"))
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)

    cam = HikCamera(want_mode=a.mode)
    cam.open()
    print(f"protocol version : {cam.version!r}")
    print(f"mode at startup  : {cam.initial_mode}")
    print(f"payload size     : {cam.payload_size}  frame size hint: {cam.frame_size_hint}")
    print(f"bulk endpoint    : 0x{cam.ep_in.bEndpointAddress:02x} maxpkt {cam.ep_in.wMaxPacketSize}")

    sizes = collections.Counter()
    saved = 0
    good = 0
    t0 = time.time()
    try:
        for raw in cam.frames():
            sizes[len(raw)] += 1
            fr = parse_frame(raw)
            if fr is not None:
                good += 1
                if saved < 3 and fr.calibrated:
                    with open(os.path.join(a.out, f"frame{saved}_{len(raw)}.bin"), "wb") as f:
                        f.write(raw)
                    t = fr.temps
                    print(f"frame {saved}: calibrated={fr.calibrated} {fr.note} "
                          f"min={t.min():.2f} max={t.max():.2f} mean={t.mean():.2f} "
                          f"center={t[96, 128]:.2f}")
                    saved += 1
            if time.time() - t0 > a.seconds:
                break
    finally:
        mode_err = cam.mode_switch_error
        mode = cam.mode
        cam.close()
    dt = time.time() - t0
    total = sum(sizes.values())
    print(f"mode after switch: {mode}  error: {mode_err}")
    print(f"frames: {total} in {dt:.1f}s ({total / dt:.1f} fps), parsed OK: {good}")
    print("frame sizes:", dict(sizes.most_common(8)))


if __name__ == "__main__":
    main()
