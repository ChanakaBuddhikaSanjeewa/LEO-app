package lk.leo.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import java.io.ByteArrayOutputStream

/**
 * Holds the MediaProjection screen capture. A VirtualDisplay keeps feeding an ImageReader and we keep
 * only the newest frame; [captureBase64] turns that frame into a JPEG (base64) when LEO asks to look.
 * Started by [ScreenCaptureService] (a foreground service is mandatory for MediaProjection).
 */
object ScreenShare {
    @Volatile var active = false
    var onChange: ((Boolean) -> Unit)? = null

    private val lock = Any()
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var latest: Image? = null
    private var thread: HandlerThread? = null

    fun start(ctx: Context, p: MediaProjection) {
        stop()
        projection = p
        val dm = ctx.resources.displayMetrics
        val scale = minOf(1f, 1280f / maxOf(dm.widthPixels, dm.heightPixels))
        val w = (dm.widthPixels * scale).toInt() and 1.inv()
        val h = (dm.heightPixels * scale).toInt() and 1.inv()
        val t = HandlerThread("leo-screen").also { it.start() }
        thread = t
        val handler = Handler(t.looper)
        // Android 14+: a callback must be registered before creating the VirtualDisplay.
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stop() }
        }, handler)
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader = r
        r.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireLatestImage() } catch (e: Exception) { null }
            if (img != null) synchronized(lock) { latest?.close(); latest = img }
        }, handler)
        display = p.createVirtualDisplay(
            "LEO-screen", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler
        )
        active = true
        onChange?.invoke(true)
    }

    fun stop() {
        val p = projection
        projection = null
        synchronized(lock) { latest?.close(); latest = null }
        try { display?.release() } catch (_: Exception) {}
        display = null
        try { reader?.close() } catch (_: Exception) {}
        reader = null
        try { thread?.quitSafely() } catch (_: Exception) {}
        thread = null
        try { p?.stop() } catch (_: Exception) {}
        if (active) {
            active = false
            onChange?.invoke(false)
        }
    }

    /** Newest frame as base64 JPEG (long side <= 1280 px), or null if no frame arrived yet. */
    fun captureBase64(): String? {
        synchronized(lock) {
            val img = latest ?: return null
            val plane = img.planes[0]
            val pixelStride = plane.pixelStride
            val rowPadding = plane.rowStride - pixelStride * img.width
            val bmp = Bitmap.createBitmap(img.width + rowPadding / pixelStride, img.height, Bitmap.Config.ARGB_8888)
            plane.buffer.rewind()
            bmp.copyPixelsFromBuffer(plane.buffer)
            val cropped = Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, 70, out)
            bmp.recycle()
            cropped.recycle()
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
    }
}
