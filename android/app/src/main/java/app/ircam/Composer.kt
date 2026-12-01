package app.ircam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface

data class ViewState(
    var palette: String = "Iron",
    var lo: Float = 20f,
    var hi: Float = 30f,
    var fahrenheit: Boolean = false,
    var markers: Boolean = true,
    var spot: Pair<Int, Int>? = null,     // oriented sensor pixel
    var banner: String = "",
)

/**
 * Builds the displayed image (thermal view at SCALE x, markers, color bar). The same bitmap is
 * shown, saved as snapshot and fed to the video recorder. Mirrors windows/ircam/render.py.
 */
class Composer {
    companion object {
        const val SCALE = 3
        const val BAR_W = 112
    }

    private var small: Bitmap? = null
    private var pixels = IntArray(0)
    private var out: Bitmap? = null
    private var barBmp: Bitmap? = null
    private var barPalette = ""

    private val imgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 26f; typeface = Typeface.DEFAULT_BOLD
    }
    private val barText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 21f; color = Color.rgb(220, 220, 220) }
    private val box = Paint().apply { color = Color.argb(170, 0, 0, 0) }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    fun render(t: Temps, v: ViewState): Bitmap {
        val w = t.w; val h = t.h
        val iw = w * SCALE; val ih = h * SCALE
        if (small?.width != w || small?.height != h) {
            small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            pixels = IntArray(w * h)
        }
        if (out?.width != iw + BAR_W || out?.height != ih) {
            out = Bitmap.createBitmap(iw + BAR_W, ih, Bitmap.Config.ARGB_8888)
        }
        val sm = small!!; val o = out!!
        Thermal.colorize(t, v.palette, v.lo, v.hi, pixels)
        sm.setPixels(pixels, 0, w, 0, 0, w, h)

        val c = Canvas(o)
        c.drawColor(Color.rgb(24, 24, 24))
        c.drawBitmap(sm, null, RectF(0f, 0f, iw.toFloat(), ih.toFloat()), imgPaint)

        fun px(x: Int) = (x + 0.5f) * SCALE
        fun label(x: Float, y: Float, s: String, color: Int) {
            val tw = text.measureText(s) + 14f; val th = text.textSize + 8f
            val lx = (x + 12f).coerceIn(2f, iw - tw - 2f)
            val ly = (y - th - 10f).coerceIn(2f, ih - th - 2f)
            c.drawRect(lx, ly, lx + tw, ly + th, box)
            text.color = color
            c.drawText(s, lx + 7f, ly + th - 9f, text)
        }
        fun cross(x: Float, y: Float, color: Int, size: Float = 14f) {
            for ((col, sw) in listOf(Color.BLACK to 6f, color to 3f)) {
                stroke.color = col; stroke.strokeWidth = sw
                c.drawLine(x - size, y, x + size, y, stroke)
                c.drawLine(x, y - size, x, y + size, stroke)
            }
        }
        fun ring(x: Float, y: Float, color: Int, r: Float = 10f) {
            for ((col, sw) in listOf(Color.BLACK to 6f, color to 3f)) {
                stroke.color = col; stroke.strokeWidth = sw
                c.drawCircle(x, y, r, stroke)
            }
        }

        if (v.markers) {
            val cx = w / 2; val cy = h / 2
            cross(px(cx), px(cy), Color.WHITE)
            label(px(cx), px(cy), Thermal.fmt(t[cx, cy], v.fahrenheit), Color.WHITE)
            val iMax = t.maxIndex(); val iMin = t.minIndex()
            val mx = px(iMax % w); val my = px(iMax / w)
            ring(mx, my, Color.rgb(255, 60, 60))
            label(mx, my, "▲ " + Thermal.fmt(t.data[iMax], v.fahrenheit), Color.rgb(255, 130, 130))
            val nx = px(iMin % w); val ny = px(iMin / w)
            ring(nx, ny, Color.rgb(80, 160, 255))
            label(nx, ny, "▼ " + Thermal.fmt(t.data[iMin], v.fahrenheit), Color.rgb(150, 205, 255))
        }
        v.spot?.let { (sx, sy) ->
            if (sx in 0 until w && sy in 0 until h) {
                val green = Color.rgb(60, 255, 120)
                cross(px(sx), px(sy), green, 11f)
                ring(px(sx), px(sy), green, 7f)
                label(px(sx), px(sy), Thermal.fmt(t[sx, sy], v.fahrenheit), Color.rgb(130, 255, 170))
            }
        }
        if (v.banner.isNotEmpty()) {
            c.drawRect(0f, 0f, iw.toFloat(), 34f, Paint().apply { color = Color.argb(200, 160, 90, 0) })
            text.color = Color.WHITE
            c.drawText(v.banner, 10f, 26f, text)
        }

        // color bar
        if (barPalette != v.palette) {
            val lut = Thermal.palettes.getValue(v.palette)
            barBmp = Bitmap.createBitmap(IntArray(256) { lut[255 - it] }, 1, 256, Bitmap.Config.ARGB_8888)
            barPalette = v.palette
        }
        val top = 34f; val bottom = ih - 34f; val bx = iw + 10f
        c.drawBitmap(barBmp!!, null, RectF(bx, top, bx + 20f, bottom), imgPaint)
        stroke.color = Color.rgb(220, 220, 220); stroke.strokeWidth = 2f
        for (frac in floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val y = bottom - frac * (bottom - top)
            c.drawLine(bx + 20f, y, bx + 26f, y, stroke)
            c.drawText(Thermal.fmt(v.lo + frac * (v.hi - v.lo), v.fahrenheit), bx + 29f, y + 7f, barText)
        }
        return o
    }
}
