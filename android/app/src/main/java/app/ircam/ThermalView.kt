package app.ircam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View

/** Shows the composed bitmap scaled to fit; reports taps in sensor coordinates. */
class ThermalView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    var onTap: ((Pair<Int, Int>?) -> Unit)? = null   // null = long-press (clear spot)
    /** Tap while no image is shown (the placeholder message is on screen). */
    var onPlaceholderTap: (() -> Unit)? = null
    var placeholder = "Waiting for camera…"
        set(value) { field = value; invalidate() }

    private var bitmap: Bitmap? = null
    private var sensorW = 256
    private var sensorH = 192
    private val target = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.LTGRAY; textSize = 42f; textAlign = Paint.Align.CENTER
    }

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (bitmap == null) onPlaceholderTap?.invoke()
            else sensorAt(e.x, e.y)?.let { onTap?.invoke(it) }
            return true
        }
        override fun onLongPress(e: MotionEvent) { onTap?.invoke(null) }
    })

    fun show(bmp: Bitmap?, sensorW: Int, sensorH: Int) {
        bitmap = bmp; this.sensorW = sensorW; this.sensorH = sensorH
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val b = bitmap
        if (b == null) {
            var y = height / 2f - (placeholder.lines().size - 1) * 28f
            for (line in placeholder.lines()) { canvas.drawText(line, width / 2f, y, textPaint); y += 56f }
            return
        }
        val s = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * s; val h = b.height * s
        target.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        canvas.drawBitmap(b, null, target, paint)
    }

    private fun sensorAt(px: Float, py: Float): Pair<Int, Int>? {
        val b = bitmap ?: return null
        if (target.isEmpty) return null
        val s = target.width() / b.width
        val x = ((px - target.left) / s / Composer.SCALE).toInt()
        val y = ((py - target.top) / s / Composer.SCALE).toInt()
        return if (x in 0 until sensorW && y in 0 until sensorH) x to y else null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event)
}
