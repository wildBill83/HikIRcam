package app.ircam

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.roundToInt

/** Temperature image, row-major, °C. */
class Temps(val data: FloatArray, val w: Int, val h: Int) {
    operator fun get(x: Int, y: Int) = data[y * w + x]
    fun minIndex(): Int { var b = 0; for (i in data.indices) if (data[i] < data[b]) b = i; return b }
    fun maxIndex(): Int { var b = 0; for (i in data.indices) if (data[i] > data[b]) b = i; return b }
}

class RawFrame(val temps: Temps, val calibrated: Boolean, val note: String = "")

/**
 * Maps sensor counts to °C. The camera reports its own min / max / center temperatures
 * (code/64-50) in the metadata block ~2.5x per second; each refresh adds three (count, °C)
 * reference points and a line is fitted through the last few refreshes, with outlier
 * rejection. Same as Calibrator in windows/ircam/thermal.py.
 */
class Calibrator(refreshes: Int = 6) {
    private val maxPoints = 3 * refreshes
    private val xs = ArrayDeque<Double>()
    private val ys = ArrayDeque<Double>()
    private var lastKey: Triple<Int, Int, Int>? = null
    var slope = 0.0; private set
    var intercept = 0.0; private set
    var valid = false; private set

    fun update(counts: FloatArray, w: Int, h: Int, tMaxCode: Int, tMinCode: Int, tCenCode: Int): Boolean {
        val key = Triple(tMaxCode, tMinCode, tCenCode)
        if (key != lastKey) {
            lastKey = key
            val tMax = Thermal.codeToC(tMaxCode).toDouble()
            val tMin = Thermal.codeToC(tMinCode).toDouble()
            val tCen = Thermal.codeToC(tCenCode).toDouble()
            var cMin = Float.MAX_VALUE; var cMax = -Float.MAX_VALUE
            for (v in counts) { if (v < cMin) cMin = v; if (v > cMax) cMax = v }
            val cy = h / 2; val cx = w / 2
            val cCen = (counts[(cy - 1) * w + cx - 1] + counts[(cy - 1) * w + cx] +
                counts[cy * w + cx - 1] + counts[cy * w + cx]) / 4.0
            if (cMax > cMin && tMax > tMin && tMin > -60 && tMax < 700) {
                add(cMin.toDouble(), tMin); add(cCen, tCen); add(cMax.toDouble(), tMax)
                refit()
            }
        }
        return valid
    }

    private fun add(x: Double, y: Double) {
        xs.addLast(x); ys.addLast(y)
        while (xs.size > maxPoints) { xs.removeFirst(); ys.removeFirst() }
    }

    private fun lsq(keep: BooleanArray): Pair<Double, Double>? {
        var n = 0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        for (i in xs.indices) if (keep[i]) {
            n++; sx += xs[i]; sy += ys[i]; sxx += xs[i] * xs[i]; sxy += xs[i] * ys[i]
        }
        val d = n * sxx - sx * sx
        if (n < 3 || d <= 1e-9) return null
        val s = (n * sxy - sx * sy) / d
        return s to (sy - s * sx) / n
    }

    private fun refit() {
        val all = BooleanArray(xs.size) { true }
        var (s, b) = lsq(all) ?: return
        val r = DoubleArray(xs.size) { kotlin.math.abs(ys[it] - (b + s * xs[it])) }
        val med = r.sorted()[r.size / 2].let { if (r.size % 2 == 0) (it + r.sorted()[r.size / 2 - 1]) / 2 else it }
        val keep = BooleanArray(r.size) { r[it] <= maxOf(0.5, 3.0 * med) }
        if (!keep.all { it }) lsq(keep)?.let { s = it.first; b = it.second }
        if (s > 0) { slope = s; intercept = b; valid = true }
    }
}

/** Frame parsing and color mapping - same logic as windows/ircam/thermal.py. */
object Thermal {
    const val W = 256
    const val H = 192
    private const val DEFAULT_FRAME = W * 392 * 2      // YUYV 256x392 container
    private const val DEFAULT_META_OFF = 388 * W * 2

    fun codeToC(code: Int) = code / 64f - 50f

    /**
     * Decode a default-stream frame: rows 0-191 hold the full-resolution sensor plane
     * (LE u16 counts), converted to °C with [cal]. Returns null for other formats.
     */
    fun parse(buf: ByteArray, cal: Calibrator = Calibrator()): RawFrame? {
        if (buf.size < DEFAULT_FRAME) return null
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        val counts = FloatArray(W * H) { (bb.getShort(2 * it).toInt() and 0xFFFF).toFloat() }
        val meta = IntArray(10) { bb.getShort(DEFAULT_META_OFF + 2 * it).toInt() and 0xFFFF }
        if (meta[0] == 0xFFFF && meta[1] == 0xEEEE && cal.update(counts, W, H, meta[2], meta[5], meta[9])) {
            val s = cal.slope.toFloat(); val b = cal.intercept.toFloat()
            for (i in counts.indices) counts[i] = b + s * counts[i]
            return RawFrame(Temps(counts, W, H), true)
        }
        return RawFrame(Temps(counts, W, H), false, "relative scale only (no camera reference data)")
    }

    private val gauss: FloatArray = run {
        val k = FloatArray(5) { exp(-((it - 2) * (it - 2)) / (2f * 0.36f)) }    // sigma 0.6
        val s = k.sum(); FloatArray(5) { k[it] / s }
    }

    /** Separable 5-tap Gaussian, sigma 0.6. */
    fun blur(t: Temps): Temps {
        val w = t.w; val h = t.h; val a = t.data
        val tmp = FloatArray(a.size); val out = FloatArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (k in -2..2) s += gauss[k + 2] * a[y * w + reflect101(x + k, w)]
            tmp[y * w + x] = s
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (k in -2..2) s += gauss[k + 2] * tmp[reflect101(y + k, h) * w + x]
            out[y * w + x] = s
        }
        return Temps(out, w, h)
    }

    private fun reflect101(j: Int, n: Int) = when {
        j < 0 -> -j
        j >= n -> 2 * n - j - 2
        else -> j
    }
    /** Flip, then rotate clockwise by [rotation] degrees (0/90/180/270). */
    fun orient(t: Temps, rotation: Int, flipH: Boolean, flipV: Boolean): Temps {
        var w = t.w; var h = t.h
        var a = t.data
        if (flipH || flipV) {
            val b = FloatArray(a.size)
            for (y in 0 until h) for (x in 0 until w) {
                val sx = if (flipH) w - 1 - x else x
                val sy = if (flipV) h - 1 - y else y
                b[y * w + x] = a[sy * w + sx]
            }
            a = b
        }
        repeat(((rotation / 90) % 4 + 4) % 4) {
            val b = FloatArray(a.size)
            // clockwise: new (nx, ny) = (h-1-y, x), new width = h
            for (y in 0 until h) for (x in 0 until w) b[x * h + (h - 1 - y)] = a[y * w + x]
            a = b
            val tw = w; w = h; h = tw
        }
        return if (a === t.data) t else Temps(a, w, h)
    }

    // ------------------------------------------------------------------ palettes
    private val STOPS: Map<String, List<Pair<Float, Int>>> = linkedMapOf(
        "Iron" to listOf(0f to 0x000000, 0.15f to 0x200060, 0.35f to 0x960096, 0.55f to 0xE63C1E,
            0.75f to 0xFF9600, 0.90f to 0xFFE13C, 1f to 0xFFFFFF),
        "Rainbow" to listOf(0f to 0x000080, 0.15f to 0x0000FF, 0.35f to 0x00FFFF, 0.5f to 0x00FF00,
            0.65f to 0xFFFF00, 0.85f to 0xFF0000, 1f to 0x800000),
        "White hot" to listOf(0f to 0x000000, 1f to 0xFFFFFF),
        "Black hot" to listOf(0f to 0xFFFFFF, 1f to 0x000000),
    )

    val paletteNames: List<String> = STOPS.keys.toList()

    val palettes: Map<String, IntArray> = STOPS.mapValues { (_, stops) ->
        IntArray(256) { i ->
            val x = i / 255f
            var k = 0
            while (k < stops.size - 2 && x > stops[k + 1].first) k++
            val (p0, c0) = stops[k]; val (p1, c1) = stops[k + 1]
            val f = ((x - p0) / (p1 - p0)).coerceIn(0f, 1f)
            fun ch(c: Int, sh: Int) = (c shr sh) and 0xFF
            fun mix(sh: Int) = (ch(c0, sh) + (ch(c1, sh) - ch(c0, sh)) * f).roundToInt()
            (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
        }
    }

    fun colorize(t: Temps, palette: String, lo: Float, hi: Float, out: IntArray) {
        val lut = palettes.getValue(palette)
        val k = 255f / maxOf(hi - lo, 1e-3f)
        for (i in t.data.indices) out[i] = lut[((t.data[i] - lo) * k).toInt().coerceIn(0, 255)]
    }

    fun toUnit(c: Float, f: Boolean) = if (f) c * 1.8f + 32f else c
    fun fmt(c: Float, f: Boolean) = String.format(java.util.Locale.US, "%.1f°%s", toUnit(c, f), if (f) "F" else "C")
}
