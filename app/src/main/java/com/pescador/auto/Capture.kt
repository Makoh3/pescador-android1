package com.pescador.auto

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.util.DisplayMetrics
import android.view.WindowManager

/** Captura de pantalla (MediaProjection) reducida a ~1280 px para que el analisis sea rapido. */
class Capture(private val ctx: Context, private val projection: MediaProjection) {
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var last: Frame? = null

    /** Tamaño real de la pantalla y tamaño de captura. */
    @Volatile var realW = 0
    @Volatile var realH = 0
    @Volatile var capW = 1
    @Volatile var capH = 1

    /** Convierte coordenadas de captura a pixeles reales de pantalla. */
    fun toScreenX(x: Float): Float = x * realW / capW
    fun toScreenY(y: Float): Float = y * realH / capH

    /** Llamar seguido: detecta si la pantalla giro (el juego va en horizontal) y rehace la captura. */
    fun ensure() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        if (display != null && dm.widthPixels == realW && dm.heightPixels == realH) return
        realW = dm.widthPixels
        realH = dm.heightPixels
        val sc = Math.max(1, Math.ceil(Math.max(realW, realH) / 1280.0).toInt())
        capW = realW / sc
        capH = realH / sc
        reader?.close()
        val r = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        reader = r
        val d = display
        if (d == null) {
            display = projection.createVirtualDisplay(
                "pescador", capW, capH, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
            )
        } else {
            d.resize(capW, capH, dm.densityDpi)
            d.surface = r.surface
        }
        last = null
        Shared.log("Captura: ${capW}x${capH} (pantalla ${realW}x${realH})")
    }

    /** Ultimo fotograma disponible (o null si todavia no llego ninguno). */
    fun grab(): Frame? {
        val r = reader ?: return last
        val img = r.acquireLatestImage() ?: return last
        try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val arr = ByteArray(buf.remaining())
            buf.get(arr)
            last = Frame(img.width, img.height, arr, plane.rowStride)
        } finally {
            img.close()
        }
        return last
    }

    fun release() {
        display?.release()
        reader?.close()
        display = null
        reader = null
    }
}
