package app.ircam.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Direct-USB driver for the HIKMICRO / HTI 256x192 thermal camera (USB 2bdf:0102).
 * Same protocol as windows/ircam/usb_camera.py - see PROTOCOL.md.
 */
class HikThermalCamera(private val manager: UsbManager, val device: UsbDevice) {

    companion object {
        const val VID = 0x2BDF
        const val PID = 0x0102
        /** Default stream: full-res sensor plane + metadata. (Mode 8 scrambles the image on this camera.) */
        const val MODE_DEFAULT = 3

        private const val SET_CUR = 0x01
        private const val GET_CUR = 0x81
        private const val GET_LEN = 0x85
        private const val VS_PROBE = 1
        private const val VS_COMMIT = 2
        private const val STREAM_INTF = 1
        private const val XU_UNIT = 10
        private const val SEL_MODE = 3
        private const val SEL_VERSION = 4
        private const val SEL_CONFIG = 5
        private const val TIMEOUT_MS = 1000

        fun matches(d: UsbDevice) = d.vendorId == VID && d.productId == PID
    }

    private var conn: UsbDeviceConnection? = null
    private var epIn: UsbEndpoint? = null
    private val claimed = mutableListOf<UsbInterface>()
    private var thread: Thread? = null
    @Volatile private var running = false

    var payloadSize = 0; private set
    var version: String? = null; private set
    var initialMode: Int? = null; private set
    @Volatile var mode: Int? = null; private set
    @Volatile var modeError: String? = null; private set
    /** SystemClock.elapsedRealtime() of the mode switch, 0 until it happened. */
    @Volatile var modeSwitchedAt = 0L; private set

    // ------------------------------------------------------------------ control
    private fun ctrl(request: Int, selector: Int, index: Int, buf: ByteArray): Int {
        val type = if (request and 0x80 != 0) 0xA1 else 0x21
        val c = conn ?: throw IOException("not open")
        val n = c.controlTransfer(type, request, selector shl 8, index, buf, buf.size, TIMEOUT_MS)
        if (n < 0) throw IOException("control transfer failed (req 0x${request.toString(16)}, sel $selector)")
        return n
    }

    private fun xu(request: Int, selector: Int, buf: ByteArray) = ctrl(request, selector, XU_UNIT shl 8, buf)

    private fun xuLen(selector: Int): Int {
        val b = ByteArray(4)               // this camera answers GET_LEN with 4 bytes
        xu(GET_LEN, selector, b)
        val n = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int
        if (n !in 2..512) throw IOException("XU selector $selector: bad GET_LEN $n")
        return n
    }

    fun readVersion(): String {
        val b = ByteArray(xuLen(SEL_VERSION))
        xu(GET_CUR, SEL_VERSION, b)
        return String(b, Charsets.US_ASCII).substringBefore('\u0000')
    }

    fun readMode(): Int {
        xu(SET_CUR, SEL_CONFIG, byteArrayOf(3, 5))
        val b = ByteArray(xuLen(SEL_MODE))
        xu(GET_CUR, SEL_MODE, b)
        return b[1].toInt() and 0xFF
    }

    fun writeMode(m: Int): Int {
        xu(SET_CUR, SEL_CONFIG, byteArrayOf(3, 5))
        val b = ByteArray(xuLen(SEL_MODE))
        b[0] = 1
        b[1] = m.toByte()
        xu(SET_CUR, SEL_MODE, b)
        return readMode()
    }

    // ------------------------------------------------------------------ open / close
    fun open() {
        val c = manager.openDevice(device) ?: throw IOException("Cannot open USB device")
        conn = c
        for (i in 0 until device.interfaceCount) {
            val itf = device.getInterface(i)
            if ((itf.id == 0 || itf.id == STREAM_INTF) && itf.alternateSetting == 0) {
                if (!c.claimInterface(itf, true)) throw IOException("Cannot claim interface ${itf.id}")
                claimed += itf
            }
            if (itf.id == STREAM_INTF && epIn == null) {
                for (e in 0 until itf.endpointCount) {
                    val ep = itf.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN) {
                        epIn = ep
                        break
                    }
                }
            }
        }
        if (epIn == null) throw IOException("Bulk IN endpoint not found")
        version = runCatching { readVersion() }.getOrNull()
        initialMode = runCatching { readMode() }.getOrNull()
        if (initialMode == MODE_DEFAULT) {          // already right: no switch, no warm-up
            mode = MODE_DEFAULT
            modeSwitchedAt = 1L
        }
        probeCommit()
    }

    private fun probeCommit() {
        val probe = ByteBuffer.allocate(34).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(1)            // bmHint: dwFrameInterval
            .put(1)                 // bFormatIndex
            .put(1)                 // bFrameIndex
            .putInt(400_000)        // 25 fps
            .array()
        ctrl(SET_CUR, VS_PROBE, STREAM_INTF, probe)
        val got = ByteArray(34)
        ctrl(GET_CUR, VS_PROBE, STREAM_INTF, got)
        payloadSize = ByteBuffer.wrap(got).order(ByteOrder.LITTLE_ENDIAN).getInt(22).takeIf { it > 0 } ?: 16384
        ctrl(SET_CUR, VS_COMMIT, STREAM_INTF, got)
    }

    fun close() {
        running = false
        thread?.let { if (it !== Thread.currentThread()) it.join(1500) }
        thread = null
        val c = conn ?: return
        val init = initialMode
        if (init != null && mode != null && mode != init) runCatching { writeMode(init) }
        claimed.forEach { runCatching { c.releaseInterface(it) } }
        claimed.clear()
        c.close()
        conn = null
    }

    // ------------------------------------------------------------------ streaming
    fun start(onFrame: (ByteArray) -> Unit, onError: (Exception) -> Unit) {
        running = true
        thread = Thread({
            try {
                loop(onFrame)
            } catch (e: Exception) {
                if (running) onError(e)
            }
        }, "hikcam-usb").apply { start() }
    }

    private fun loop(onFrame: (ByteArray) -> Unit) {
        val c = conn ?: return
        val ep = epIn ?: return
        val pkt = ByteArray(maxOf(payloadSize, 512))
        val frame = ByteArrayOutputStream(210_000)
        var fid = -1
        var bad = false
        var frames = 0
        var failures = 0
        while (running) {
            val n = c.bulkTransfer(ep, pkt, pkt.size, TIMEOUT_MS)
            if (n < 0) {                      // timeout or error (e.g. unplugged)
                if (++failures > 5) throw IOException("USB read failed")
                continue
            }
            failures = 0
            if (n < 2) continue
            val hlen = pkt[0].toInt() and 0xFF
            val flags = pkt[1].toInt() and 0xFF
            if (hlen < 2 || hlen > n) { bad = true; continue }
            val f = flags and 0x01
            if (fid != -1 && f != fid && frame.size() > 0) {
                if (!bad) { frames++; onFrame(frame.toByteArray()) }
                frame.reset(); bad = false
            }
            fid = f
            if (flags and 0x40 != 0) bad = true
            frame.write(pkt, hlen, n - hlen)
            if (flags and 0x02 != 0) {
                if (!bad && frame.size() > 0) { frames++; onFrame(frame.toByteArray()) }
                frame.reset(); bad = false
            }
            // The mode switch only takes effect once streaming is running.
            if (mode == null && frames >= 5) switchMode()
        }
    }

    private fun switchMode() {
        modeSwitchedAt = SystemClock.elapsedRealtime()
        try {
            val m = writeMode(MODE_DEFAULT)
            if (m != MODE_DEFAULT) modeError = "camera reports mode $m"
            mode = m
        } catch (e: IOException) {
            modeError = e.message
            mode = -1
        }
    }
}
