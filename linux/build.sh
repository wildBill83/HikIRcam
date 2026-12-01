#!/usr/bin/env bash
# Builds dist/ircam_<version>_amd64.deb on Linux (or WSL). Run from anywhere:
#   bash linux/build.sh            (from Windows: pwsh linux\build.ps1)
# Needs python3 with venv, dpkg-deb. The venv and work files live in
# ~/.cache/ircam-build, not in the repo.
set -euo pipefail

VERSION="${IRCAM_VERSION:-1.0.0}"
MAINTAINER="${IRCAM_MAINTAINER:-IRCam <ircam@localhost>}"
ARCH="$(dpkg --print-architecture)"

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo="$(cd "$here/.." && pwd)"
work="${XDG_CACHE_HOME:-$HOME/.cache}/ircam-build"
venv="$work/venv"
py="$venv/bin/python"

mkdir -p "$work"
[ -x "$py" ] || python3 -m venv "$venv"
"$py" -m pip install -q --upgrade pip
"$py" -m pip install -q -r "$here/requirements.txt"

# Copy the source to a Linux-native folder (fast, and keeps build files out of OneDrive).
rm -rf "$work/src"
mkdir -p "$work/src"
cp -r "$repo/windows/ircam" "$repo/windows/run_ircam.py" "$work/src/"
find "$work/src" -name '__pycache__' -prune -exec rm -rf {} +

(cd "$work/src" && "$py" -m PyInstaller --noconfirm --clean --onedir --windowed --name ircam \
    --workpath "$work/pyi-build" --specpath "$work/pyi-build" --distpath "$work/pyi-dist" \
    --exclude-module tkinter \
    run_ircam.py)

# ---- package tree
pkg="$work/pkg"
rm -rf "$pkg"
install -d "$pkg/DEBIAN" "$pkg/opt" "$pkg/usr/bin" \
    "$pkg/usr/share/applications" "$pkg/usr/share/icons/hicolor/scalable/apps" \
    "$pkg/usr/share/doc/ircam" "$pkg/lib/udev/rules.d"
cp -a "$work/pyi-dist/ircam" "$pkg/opt/ircam"
ln -s /opt/ircam/ircam "$pkg/usr/bin/ircam"
install -m 644 "$here/packaging/ircam.desktop" "$pkg/usr/share/applications/ircam.desktop"
install -m 644 "$here/packaging/ircam.svg" "$pkg/usr/share/icons/hicolor/scalable/apps/ircam.svg"
install -m 644 "$here/packaging/70-ircam.rules" "$pkg/lib/udev/rules.d/70-ircam.rules"
install -m 644 "$repo/LICENSE" "$pkg/usr/share/doc/ircam/copyright"
install -m 755 "$here/packaging/postinst" "$pkg/DEBIAN/postinst"
install -m 755 "$here/packaging/postrm" "$pkg/DEBIAN/postrm"
find "$pkg/opt/ircam" -type d -exec chmod 755 {} +
find "$pkg/opt/ircam" -type f -exec chmod go+r,go-w {} +

size_kb="$(du -sk --exclude=DEBIAN "$pkg" | cut -f1)"
cat > "$pkg/DEBIAN/control" <<CONTROL
Package: ircam
Version: $VERSION
Architecture: $ARCH
Maintainer: $MAINTAINER
Installed-Size: $size_kb
Section: graphics
Priority: optional
Depends: libc6 (>= 2.35), libusb-1.0-0, libgl1, libegl1, libfontconfig1, libfreetype6, libdbus-1-3, libxkbcommon0, libxkbcommon-x11-0, libx11-xcb1, libxcb1, libxcb-cursor0, libxcb-icccm4, libxcb-image0, libxcb-keysyms1, libxcb-randr0, libxcb-render0, libxcb-render-util0, libxcb-shape0, libxcb-shm0, libxcb-xfixes0, libxcb-xinerama0, libxcb-xkb1, libwayland-client0, libwayland-cursor0, libwayland-egl1
Description: Viewer for the HIKMICRO / HTI 256x192 USB thermal camera
 Live thermal view with palettes, per-pixel temperatures, spot readings,
 snapshots (PNG + CSV + NPY) and MP4 recording for the USB 2bdf:0102 camera.
 Installs a udev rule so the logged-in user can open the camera without root.
CONTROL

mkdir -p "$repo/dist"
out="$repo/dist/ircam_${VERSION}_${ARCH}.deb"
dpkg-deb --root-owner-group -Zxz --build "$pkg" "$out"
echo "Built: $out"
