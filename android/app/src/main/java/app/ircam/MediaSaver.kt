package app.ircam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun stamp() = "IRCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

object MediaSaver {
    /**
     * Saves the displayed image to Pictures/IRCam (PNG) and the temperature matrix in °C
     * to Download/IRCam (CSV). Call off the UI thread. Returns a short description.
     */
    fun saveSnapshot(ctx: Context, image: Bitmap, temps: Temps): String {
        val cr = ctx.contentResolver
        val name = stamp()

        val img = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/IRCam")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val imgUri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, img)
            ?: error("Cannot create image file")
        cr.openOutputStream(imgUri)!!.use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        cr.update(imgUri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)

        val csv = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "$name.csv")
            put(MediaStore.Downloads.MIME_TYPE, "text/csv")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/IRCam")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val csvUri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, csv)
            ?: error("Cannot create CSV file")
        cr.openOutputStream(csvUri)!!.bufferedWriter().use { wr ->
            val sb = StringBuilder(temps.w * 7)
            for (y in 0 until temps.h) {
                sb.setLength(0)
                for (x in 0 until temps.w) {
                    if (x > 0) sb.append(',')
                    sb.append(Math.round(temps[x, y] * 100f) / 100f)
                }
                wr.write(sb.toString()); wr.newLine()
            }
        }
        cr.update(csvUri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        return "Pictures/IRCam/$name.png + Download/IRCam/$name.csv"
    }
}

/** Records composed frames as H.264 MP4 files in Movies/IRCam, through a MediaRecorder input surface. */
class Recorder(private val ctx: Context, srcW: Int, srcH: Int, fps: Int = 25) {
    private val w = (srcW + 15) / 16 * 16
    private val h = (srcH + 15) / 16 * 16
    val name = stamp() + ".mp4"
    private val uri: Uri
    private val pfd: ParcelFileDescriptor
    private val mr: MediaRecorder
    private val surface: Surface
    private var frames = 0

    init {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/IRCam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Cannot create video file")
        pfd = ctx.contentResolver.openFileDescriptor(uri, "w") ?: error("Cannot open video file")
        @Suppress("DEPRECATION")
        mr = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
        try {
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            mr.setVideoSize(w, h)
            mr.setVideoFrameRate(fps)
            mr.setVideoEncodingBitRate(6_000_000)
            mr.setOutputFile(pfd.fileDescriptor)
            mr.prepare()
            surface = mr.surface
            mr.start()
        } catch (e: Exception) {
            mr.release(); pfd.close(); ctx.contentResolver.delete(uri, null, null)
            throw e
        }
    }

    fun write(bmp: Bitmap) {
        val c = surface.lockHardwareCanvas()
        try {
            c.drawColor(android.graphics.Color.BLACK)
            val s = minOf(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
            val dw = bmp.width * s; val dh = bmp.height * s
            c.drawBitmap(bmp, null, android.graphics.RectF((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2), null)
        } finally {
            surface.unlockCanvasAndPost(c)
        }
        frames++
    }

    /** Returns the saved file name, or null if nothing was recorded. */
    fun stop(): String? {
        val ok = runCatching { mr.stop() }.isSuccess && frames > 0
        mr.release()
        pfd.close()
        return if (ok) {
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            "Movies/IRCam/$name"
        } else {
            ctx.contentResolver.delete(uri, null, null)
            null
        }
    }
}
