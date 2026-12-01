# HIKMICRO / HTI 256×192 USB thermal camera: protocol notes

| | |
|---|---|
| Device | USB `2bdf:0102`. Reports as "HikCamera" / "UVC Camera". Sold as HTI HT-203U / HT-105 and similar |
| Firmware tested | REV 0409 (4.09) |
| Sensor | 256 × 192 |
| Credits | Protocol from [Krastanov/ht-203u-linux](https://github.com/Krastanov/ht-203u-linux) (CC0). Verified against the camera here on 2026-12-01 |

## USB layout
The camera has two interfaces:
- Interface 0 is UVC control. Vendor extension unit **10** lives here.
- Interface 1 is UVC streaming. Frames arrive on bulk IN endpoint `0x81` (max packet 512).

The standard OS webcam driver can't send the vendor commands reliably. Both apps claim the device directly instead:
- **Windows:** WinUSB, installed with Zadig, accessed through libusb.
- **Android:** `UsbManager`, which claims the interfaces with force.

## Start streaming (UVC probe/commit)
| Step | Request | Type / bRequest | wValue | wIndex | Data |
|---|---|---|---|---|---|
| Probe | SET_CUR | `0x21` / `0x01` | `0x0100` | 1 | 34 bytes: `bmHint=1, bFormatIndex=1, bFrameIndex=1, dwFrameInterval=400000` (25 fps) |
| Read back | GET_CUR | `0xA1` / `0x81` | `0x0100` | 1 | 34 bytes; `dwMaxPayloadTransferSize` is at offset 22 (5210 on this unit) |
| Commit | SET_CUR | `0x21` / `0x01` | `0x0200` | 1 | the 34 bytes read back |

Don't send GET_MIN, because the camera stalls on it.

Read bulk transfers of `payload size` bytes. Each one is a single UVC payload:
- Byte 0 is the header length.
- Byte 1 holds the flags: FID `0x01`, EOF `0x02`, error `0x40`.

A frame ends when FID toggles or EOF is set. Throw away any frame that contains an error payload.

## Vendor extension unit (XU 10)
All XU requests use wIndex `0x0A00` (unit 10, interface 0) and wValue `selector << 8`.

| Purpose | Sequence |
|---|---|
| Version | GET_LEN sel 4 (4-byte reply: LE u32 length) → GET_CUR sel 4 → `"2.0\0"` |
| Read mode | SET_CUR sel 5 `03 05` → GET_LEN sel 3 (4 bytes → L) → GET_CUR sel 3 (L bytes); byte 1 = mode |
| Set mode | SET_CUR sel 5 `03 05` → GET_LEN sel 3 → SET_CUR sel 3 `01 <mode>`, zero-padded to L bytes |

Notes:
- GET_LEN must read **4** bytes. The standard reply is 2 bytes, but this camera sends 4.
- A mode change only takes effect **after streaming has started**. The apps send it after 5 frames and read the mode back.

## Which stream to use (measured on this camera, 2026-12-01)
- **Mode 3** is the camera's default and what both apps use. It gives a clean, full-resolution 256×192 image.
- **Mode 8** is the "calibrated" stream documented for other HT-203U units. **On this camera it is unusable.** The temperature plane and the camera's own preview both come out as four horizontally squeezed copies of the scene, with interlace-like line scrambling.

If the camera is found in any mode other than 3, the apps switch it to 3 after streaming starts, then restore the original mode when they close.

## Default stream (mode 3): YUYV 256×392 container, 200,704 bytes
| Rows / offset | Content |
|---|---|
| Rows 0–191 | 256×192 LE u16 **sensor counts**, full resolution, row-major |
| Rows 192–195 | Parameters / padding |
| Rows 196–387 | 256×192 YUYV preview (the camera's colorized image) |
| Byte 198656 (row 388) | Ten LE u16 metadata words, listed below |

The metadata words, in order:

| Word | Content |
|---|---|
| 1 | `0xFFFF` (signature) |
| 2 | `0xEEEE` (signature) |
| 3 | max code |
| 4–5 | max x, max y |
| 6 | min code |
| 7–8 | min x, min y |
| 9 | mean code |
| 10 | center code |

- Metadata codes are temperatures: **°C = code / 64 − 50**.
- Coordinates are scaled 0–1000: x = enc·255/1000 and y = enc·191/1000. The positions match the extreme pixels in the counts plane.
- The metadata refreshes about every 10 frames (~2.5 Hz).

## Counts → °C
The counts plane is not in °C, but it is linear in temperature over the scene. That is about 0.029 °C per count on this unit.

The apps calibrate it from the camera's own measurements:
- Each metadata refresh adds three reference points: (min count, min °C), (center 2×2 count, center °C) and (max count, max °C).
- A least-squares line is fitted through the points of the last 6 refreshes, which is about 2.5 s of data.
- Points with a residual above max(0.5 °C, 3 × median residual) are dropped and the line is refitted.

Measured against the camera's own readings at each refresh:
- mean absolute error is 0.04–0.07 °C
- 95th percentile is at most 0.16 °C
- the slope stays steady to within ±0.04 % (about 0.07 °C across the scene)

Absolute accuracy is whatever the camera's factory calibration gives, with emissivity at about 0.95.