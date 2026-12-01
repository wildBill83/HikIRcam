package app.ircam

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.ircam.usb.HikThermalCamera
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A processed frame, ready to display. */
class Processed(val shown: Temps, val raw: Temps, val calibrated: Boolean, val note: String)

class MainActivity : Activity() {

    companion object {
        private const val ACTION_USB_PERMISSION = "app.ircam.USB_PERMISSION"
        private const val WARMUP_MS = 2000L
        private const val REQ_CAMERA = 1
    }

    private lateinit var usb: UsbManager
    private lateinit var view: ThermalView
    private lateinit var status: TextView
    private lateinit var readout: TextView
    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private var cam: HikThermalCamera? = null
    private var permissionAsked = false
    private var cameraAsked = false
    private var cameraDenied = false
    private var started = false

    // settings read by the USB thread
    @Volatile private var rotation = 0
    @Volatile private var flipH = false
    @Volatile private var flipV = false
    @Volatile private var smooth = true
    private var avg: FloatArray? = null
    private var cal = Calibrator()

    // UI-thread state
    private val vs = ViewState()
    private val composer = Composer()
    private var lockRange = false
    private var rangeInit = false
    private var current: Processed? = null
    private var lastImage: Bitmap? = null
    private var recorder: Recorder? = null
    private val latest = AtomicReference<Processed?>(null)
    private val pending = AtomicBoolean(false)
    private val frameTimes = ArrayDeque<Long>()

    private lateinit var btnPalette: Button
    private lateinit var btnUnit: Button
    private lateinit var btnSmooth: Button
    private lateinit var btnMarkers: Button
    private lateinit var btnLock: Button
    private lateinit var btnFlipH: Button
    private lateinit var btnFlipV: Button
    private lateinit var btnRec: Button

    // ------------------------------------------------------------------ lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(USB_SERVICE) as UsbManager
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, filter)
    }

    override fun onStart() {
        super.onStart()
        started = true
        connect()
    }

    override fun onStop() {
        started = false
        stopRecording()
        disconnect("Paused")
        super.onStop()
    }

    override fun onDestroy() {
        unregisterReceiver(receiver)
        io.shutdown()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) connect()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val dev = deviceExtra(intent)
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    permissionAsked = false
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect()
                    else view.placeholder = "USB permission denied.\n\nTap to try again, or replug the camera."
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (dev != null && HikThermalCamera.matches(dev)) connect()
                UsbManager.ACTION_USB_DEVICE_DETACHED ->
                    if (dev != null && HikThermalCamera.matches(dev)) { stopRecording(); disconnect("Camera unplugged") }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceExtra(i: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else i.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    // ------------------------------------------------------------------ camera
    private fun connect() {
        if (!started || cam != null) return
        val dev = usb.deviceList.values.firstOrNull { HikThermalCamera.matches(it) }
        if (dev == null) {
            view.placeholder = "Waiting for camera…\n\nPlug the thermal camera into the\nUSB-C port (use an OTG adapter if needed)."
            view.show(null, 0, 0)
            return
        }
        // Android 9+ refuses USB access to a UVC camera unless the app holds CAMERA,
        // so ask for it first: without it the USB request below is denied at once.
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!cameraAsked) {
                cameraAsked = true
                requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            }
            view.placeholder = if (cameraDenied)
                "Camera permission denied.\n\nAndroid only lets apps read a USB camera\nwith the Camera permission.\n\nTap to open IRCam's settings."
            else "Allow the Camera permission…\n\nAndroid requires it to read USB cameras.\nIRCam does not use the phone's cameras."
            view.show(null, 0, 0)
            return
        }
        cameraDenied = false
        if (!usb.hasPermission(dev)) {
            if (!permissionAsked) {
                permissionAsked = true
                val pi = PendingIntent.getBroadcast(this, 0,
                    Intent(ACTION_USB_PERMISSION).setPackage(packageName),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                usb.requestPermission(dev, pi)
            }
            view.placeholder = "Allow IRCam to access the camera…"
            return
        }
        val c = HikThermalCamera(usb, dev)
        cam = c
        cal = Calibrator()
        view.placeholder = "Starting stream…"
        io.execute {
            try {
                c.open()
                c.start(::onRawFrame) { e -> ui.post { if (cam === c) disconnect("Camera error: ${e.message}") } }
            } catch (e: Exception) {
                ui.post { if (cam === c) disconnect("Cannot open camera: ${e.message}") }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode != REQ_CAMERA) return
        cameraAsked = false
        cameraDenied = grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED
        connect()
    }

    /** Tap on the message screen: open settings if the Camera permission was refused, else retry. */
    private fun onPlaceholderTap() {
        if (cam != null) return
        if (cameraDenied && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } else {
            permissionAsked = false
            connect()
        }
    }

    private fun disconnect(reason: String) {
        val c = cam ?: return
        cam = null
        io.execute { runCatching { c.close() } }
        avg = null
        current = null
        lastImage = null
        view.placeholder = "$reason\n\nWaiting for camera…"
        view.show(null, 0, 0)
        status.text = "Disconnected"
    }

    /** USB thread: parse, clean up and orient. */
    private fun onRawFrame(raw: ByteArray) {
        val c = cam ?: return
        if (c.modeSwitchedAt == 0L || SystemClock.elapsedRealtime() - c.modeSwitchedAt < WARMUP_MS) return
        val fr = Thermal.parse(raw, cal) ?: return
        val rot = rotation; val fh = flipH; val fv = flipV
        val rawO = Thermal.orient(fr.temps, rot, fh, fv)
        val shown = if (smooth) {
            val a = avg?.takeIf { it.size == fr.temps.data.size } ?: fr.temps.data.copyOf()
            if (a !== avg) avg = a else {
                val d = fr.temps.data
                for (i in a.indices) a[i] += 0.5f * (d[i] - a[i])
            }
            Thermal.blur(Thermal.orient(Temps(a.copyOf(), fr.temps.w, fr.temps.h), rot, fh, fv))
        } else {
            avg = null
            rawO
        }
        latest.set(Processed(shown, rawO, fr.calibrated, fr.note))
        if (!pending.getAndSet(true)) ui.post(::onProcessed)
    }

    /** UI thread: auto-range, compose, display, record. */
    private fun onProcessed() {
        pending.set(false)
        val p = latest.getAndSet(null) ?: return
        if (cam == null) return
        current = p
        val now = SystemClock.elapsedRealtime()
        frameTimes.addLast(now)
        while (frameTimes.isNotEmpty() && now - frameTimes.first() > 2000) frameTimes.removeFirst()

        vs.banner = if (p.calibrated) "" else p.note
        val t = p.shown
        if (!lockRange) {
            var lo = t.data.min(); var hi = t.data.max()
            if (hi - lo < 3f) { val mid = (hi + lo) / 2; lo = mid - 1.5f; hi = mid + 1.5f }
            val a = if (rangeInit) 0.25f else 1f
            vs.lo += a * (lo - vs.lo); vs.hi += a * (hi - vs.hi); rangeInit = true
        }
        redraw()
        recorder?.let { r -> lastImage?.let { runCatching { r.write(it) } } }
        updateStatus()
    }

    private fun redraw() {
        val p = current ?: return
        val img = composer.render(p.shown, vs)
        lastImage = img
        view.show(img, p.shown.w, p.shown.h)
    }

    private fun updateStatus() {
        val c = cam ?: return
        val fps = if (frameTimes.size > 1) (frameTimes.size - 1) * 1000f / (frameTimes.last() - frameTimes.first()) else 0f
        val mode = (if (current?.calibrated == true) "°C" else "relative scale only") +
            (c.modeError?.let { " (mode switch failed: $it)" } ?: "")
        val rec = recorder?.let { "  ● REC" } ?: ""
        status.text = String.format("%s · %.1f fps%s", mode, fps, rec)
        val t = current?.shown ?: return
        val f = vs.fahrenheit
        readout.text = "Min ${Thermal.fmt(t.data.min(), f)}   Max ${Thermal.fmt(t.data.max(), f)}   " +
            "Center ${Thermal.fmt(t[t.w / 2, t.h / 2], f)}" +
            (vs.spot?.let { (x, y) -> if (x < t.w && y < t.h) "   Spot ${Thermal.fmt(t[x, y], f)}" else "" } ?: "")
    }

    // ------------------------------------------------------------------ actions
    private fun snapshot() {
        val img = lastImage ?: return
        val raw = current?.raw ?: return
        val copy = img.copy(Bitmap.Config.ARGB_8888, false)
        io.execute {
            val msg = runCatching { "Saved " + MediaSaver.saveSnapshot(this, copy, raw) }
                .getOrElse { "Snapshot failed: ${it.message}" }
            ui.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }
    }

    private fun toggleRecording() {
        if (recorder != null) { stopRecording(); return }
        val img = lastImage ?: return
        try {
            recorder = Recorder(this, img.width, img.height)
            btnRec.text = "⏹ Stop"
            btnRec.setTextColor(Color.rgb(255, 90, 90))
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot record: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        btnRec.text = "⏺ Rec"
        btnRec.setTextColor(Color.WHITE)
        val name = r.stop()
        Toast.makeText(this, name?.let { "Saved $it" } ?: "Recording discarded", Toast.LENGTH_LONG).show()
    }

    // ------------------------------------------------------------------ UI
    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
        }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(8, 4, 8, 4) }
        fun btn(label: String, onClick: (Button) -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 14f
            minWidth = 0; minimumWidth = 0
            setPadding(24, 0, 24, 0)
            setOnClickListener { onClick(this) }
            bar.addView(this, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        fun mark(b: Button, on: Boolean) { b.alpha = if (on) 1f else 0.5f }

        btnPalette = btn("Iron") {
            val names = Thermal.paletteNames
            vs.palette = names[(names.indexOf(vs.palette) + 1) % names.size]
            it.text = vs.palette; redraw()
        }
        btn("⟳ Rotate") { rotation = (rotation + 90) % 360; vs.spot = null }
        btnFlipH = btn("↔ Flip") { flipH = !flipH; mark(it, flipH); vs.spot = null }
        btnFlipV = btn("↕ Flip") { flipV = !flipV; mark(it, flipV); vs.spot = null }
        mark(btnFlipH, false); mark(btnFlipV, false)
        btnUnit = btn("°C") { vs.fahrenheit = !vs.fahrenheit; it.text = if (vs.fahrenheit) "°F" else "°C"; redraw(); updateStatus() }
        btnMarkers = btn("Markers") { vs.markers = !vs.markers; mark(it, vs.markers); redraw() }
        btnSmooth = btn("Smooth") { smooth = !smooth; mark(it, smooth) }
        btnLock = btn("Lock range") { lockRange = !lockRange; mark(it, lockRange) }
        mark(btnLock, false)
        btn("📷 Snap") { snapshot() }
        btnRec = btn("⏺ Rec") { toggleRecording() }

        root.addView(HorizontalScrollView(this).apply { addView(bar) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        view = ThermalView(this).apply {
            onTap = { pt -> vs.spot = pt; redraw(); updateStatus() }
            onPlaceholderTap = ::onPlaceholderTap
        }
        root.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        readout = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER; setPadding(8, 6, 8, 2) }
        status = TextView(this).apply { setTextColor(Color.LTGRAY); textSize = 12f; gravity = Gravity.CENTER; setPadding(8, 0, 8, 8); text = "Disconnected" }
        root.addView(readout, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(root)
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        view.contentDescription = "Thermal image. Tap for a spot temperature, long-press to clear."
    }
}
