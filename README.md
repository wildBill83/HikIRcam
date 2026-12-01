# HikIRcam

IRCam is a simple viewer for the HIKMICRO / HTI 256×192 USB thermal camera (USB `2bdf:0102`). There is a Windows app, a Linux app (.deb) and an Android app.

| | Windows | Linux | Android |
|---|---|---|---|
| App | `IRCam.exe` (single file, no install) | `ircam_1.0.0_amd64.deb` (Ubuntu 22.04+, Debian 12+) | `IRCam.apk` (Android 10+) |
| Build | `pwsh windows\build.ps1` → `dist\IRCam.exe` | `pwsh linux\build.ps1` (WSL) or `bash linux/build.sh` → `dist/ircam_*.deb` | `pwsh android\build.ps1` → `dist\IRCam.apk` |
| Source | [windows/](windows/) (Python, PySide6, libusb) | same source as Windows; packaging in [linux/](linux/) | [android/](android/) (Kotlin, no libraries) |
| Camera access | WinUSB driver (one-time Zadig setup, see below) | udev rule installed by the .deb, no setup | USB-C / OTG, no setup |

Features in both apps:
- Live view at 25 fps with Iron, Rainbow, White-hot and Black-hot palettes. Rotate and flip.
- A temperature for every pixel at full 256×192 resolution, calibrated each frame from the camera's own min, max and center readings. Readouts show min, max and center, with markers on the image. Click or tap anywhere for a spot temperature. °C/°F.
- Auto range or locked range, with a color bar.
- **Smooth** applies light noise reduction to the display. It averages two frames and slightly blurs.
- Snapshot: saves the PNG as shown, plus the full temperature matrix as CSV. Windows also saves NPY.
- MP4 recording (H.264).
- Reconnects automatically when the camera is unplugged and plugged back in.

## Windows

### One-time driver setup (already done on this PC)
The app talks to the camera directly, which needs the **WinUSB** driver:
1. Run **Zadig** (`winget install akeo.ie.Zadig`).
2. Under **Options**, tick *List All Devices* and untick *Ignore Hubs or Composite Parents*.
3. Select **HikCamera (Composite Parent)**, USB ID `2BDF 0102` (no "MI_" suffix).
4. Choose **WinUSB** and click *Replace Driver*.
5. Unplug the camera and plug it back in.

While WinUSB is installed, the camera no longer shows up as a webcam in other apps. **To revert:**
1. In Device Manager, find *Universal Serial Bus devices → HikCamera*.
2. Choose *Uninstall device* and tick *Delete the driver*.
3. Replug the camera.

### Use
Run `dist\IRCam.exe`.

| Key / action | Does |
|---|---|
| Space | Snapshot |
| R | Start or stop recording |
| Ctrl+R | Rotate |
| F11 / Esc | Enter / leave full screen |
| Mouse over the image | Cursor temperature in the status bar |
| Left-click | Place a spot marker |
| Right-click | Clear the spot marker |

Files are saved here:
- Snapshots go to `Pictures\IRCam`.
- Videos go to `Videos\IRCam`.

### Build
`pwsh windows\build.ps1` creates a venv in `%LOCALAPPDATA%\IRCam\venv` and writes `dist\IRCam.exe`.

To run from source:
```
%LOCALAPPDATA%\IRCam\venv\Scripts\python.exe windows\run_ircam.py
```

Diagnostic: `python windows\tools\probe.py` prints the protocol version, the mode, the frame rate and frame sizes, and saves raw frames.

## Linux

### Install
```
sudo apt install ./ircam_1.0.0_amd64.deb
```
Then plug in the camera (replug it if it was already connected) and start **IRCam** from the app menu, or run `ircam`.

The package installs the app in `/opt/ircam`, a launcher, and a udev rule (`/lib/udev/rules.d/70-ircam.rules`) that lets the logged-in user open the camera without root. While IRCam runs it takes the camera from the `uvcvideo` webcam driver, and gives it back on exit.

Keys and mouse work as on Windows. Snapshots go to `~/Pictures/IRCam` and videos to `~/Videos/IRCam`. Video is MPEG-4 (mp4v) in an .mp4 file, because the Linux OpenCV build has no H.264 encoder.

Uninstall: `sudo apt remove ircam`.

### Build
Run `bash linux/build.sh` on any x86-64 Debian or Ubuntu with `python3-venv`, or `pwsh linux\build.ps1` from Windows (uses WSL `Ubuntu-22.04`). Build on the oldest distro you want to support: the package needs a glibc at least as new as the build host's (2.35 for Ubuntu 22.04). `IRCAM_VERSION` and `IRCAM_MAINTAINER` override the package version and maintainer.

## Android

### Install
1. Copy `dist\IRCam.apk` to the phone and open it. Allow "install unknown apps" if Android asks.
   - Alternatively, with USB debugging on: `pwsh android\build.ps1 -Install`.
2. Plug the camera into the phone's USB-C port, with an OTG adapter if needed.
3. Android asks whether to open IRCam. Tick *always* and accept.
4. Allow the **Camera** permission when IRCam asks. Android only gives apps access to a USB camera if they hold this permission. IRCam does not use the phone's own cameras. If you refused it, tap the message on screen to open IRCam's settings and allow it there.

### Use
- The buttons along the top are: palette, rotate, flip, °C/°F, markers, smooth, lock range, snapshot and record.
- Tap the image for a spot temperature. Long-press clears it.
- Files are saved here:
  - Snapshot PNGs go to `Pictures/IRCam`, which shows in the Gallery.
  - Snapshot CSVs go to `Download/IRCam`.
  - Videos go to `Movies/IRCam`.

### Build
`pwsh android\build.ps1` writes `dist\IRCam.apk`.

The toolchain lives in `%LOCALAPPDATA%\IRCam\toolchain`: JDK 17, Android SDK 35 and Gradle 8.11. Build output is kept outside OneDrive.

Unit tests: `android\gradlew testDebugUnitTest`. They check parity with the Windows decoder on a real captured frame.

## Notes
- Protocol details are in [PROTOCOL.md](PROTOCOL.md).
- Temperatures follow the camera's own factory measurements, with emissivity fixed at about 0.95. Treat them as indicative, not metrology-grade.
- Only one app can use the camera at a time.

## License
Copyright © 2026 wildBill83.

This program is free software: you can redistribute it and/or modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version. It is distributed WITHOUT ANY WARRANTY. See [LICENSE](LICENSE).

Credits:
- The USB protocol is based on the public-domain (CC0) work in [Krastanov/ht-203u-linux](https://github.com/Krastanov/ht-203u-linux).
- Third-party components keep their own licenses: PySide6/Qt (LGPL), libusb (LGPL), pyusb (BSD), NumPy (BSD), OpenCV (Apache 2.0).
