package com.pescador.auto

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Captura de pantalla en RGBA (4 bytes por pixel). */
class Frame(val w: Int, val h: Int, val data: ByteArray, val stride: Int)

class RingFit(val cx: Float, val cy: Float, val r: Float, val area: Int)

class RingInfo(val active: Boolean, val hasTarget: Boolean, val tx: Float, val ty: Float)

/**
 * Deteccion por color. Es un port de detect.py (version de PC), con los mismos umbrales
 * medidos en las grabaciones: "!" verde/naranja, anillo del minijuego y pez naranja.
 */
object Vision {
    private const val REF_R = 178f
    private const val FIT_TO_R = 0.18f / 0.158f
    private var qbuf = IntArray(0)

    /** HSV estilo OpenCV (H 0-179, S 0-255, V 0-255) empaquetado: h | s<<8 | v<<16 */
    private fun hsv(r: Int, g: Int, b: Int): Int {
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val d = mx - mn
        val s = if (mx == 0) 0 else d * 255 / mx
        var h = 0
        if (d != 0) {
            var deg = when (mx) {
                r -> 60f * (g - b) / d
                g -> 120f + 60f * (b - r) / d
                else -> 240f + 60f * (r - g) / d
            }
            if (deg < 0f) deg += 360f
            h = (deg / 2f).roundToInt() % 180
        }
        return h or (s shl 8) or (mx shl 16)
    }

    private fun comps(mask: BooleanArray, w: Int, h: Int): List<IntArray> {
        if (qbuf.size < w * h) qbuf = IntArray(w * h)
        val q = qbuf
        val out = ArrayList<IntArray>()
        for (i in mask.indices) {
            if (!mask[i]) continue
            var head = 0
            var tail = 0
            q[tail++] = i
            mask[i] = false
            var minX = w
            var minY = h
            var maxX = 0
            var maxY = 0
            while (head < tail) {
                val p = q[head++]
                val x = p % w
                val y = p / w
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= h) continue
                    for (dx in -1..1) {
                        val nx = x + dx
                        if (nx < 0 || nx >= w) continue
                        val k = ny * w + nx
                        if (mask[k]) {
                            mask[k] = false
                            q[tail++] = k
                        }
                    }
                }
            }
            out.add(intArrayOf(minX, minY, maxX, maxY, tail))
        }
        return out
    }

    /** Componente conectado mas grande, como lista de indices de pixel (o null). */
    private fun largest(mask: BooleanArray, w: Int, h: Int): IntArray? {
        if (qbuf.size < w * h) qbuf = IntArray(w * h)
        val q = qbuf
        var best: IntArray? = null
        for (i in mask.indices) {
            if (!mask[i]) continue
            var head = 0
            var tail = 0
            q[tail++] = i
            mask[i] = false
            while (head < tail) {
                val p = q[head++]
                val x = p % w
                val y = p / w
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= h) continue
                    for (dx in -1..1) {
                        val nx = x + dx
                        if (nx < 0 || nx >= w) continue
                        val k = ny * w + nx
                        if (mask[k]) {
                            mask[k] = false
                            q[tail++] = k
                        }
                    }
                }
            }
            val b = best
            if (b == null || tail > b.size) best = q.copyOf(tail)
        }
        return best
    }

    private fun dilate(mask: BooleanArray, w: Int, h: Int, rad: Int): BooleanArray {
        val tmp = BooleanArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (mask[y * w + x]) {
                    for (xx in max(0, x - rad)..min(w - 1, x + rad)) tmp[y * w + xx] = true
                }
            }
        }
        val out = BooleanArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (tmp[y * w + x]) {
                    for (yy in max(0, y - rad)..min(h - 1, y + rad)) out[yy * w + x] = true
                }
            }
        }
        return out
    }

    /**
     * True si se ve un "!" de picada (verde o naranja) en la region dada (fracciones de la pantalla).
     * Los "?" no cuentan: el "!" es mucho mas alto que ancho.
     */
    fun biteVisible(fr: Frame, rx0: Float, ry0: Float, rx1: Float, ry1: Float): Boolean {
        val x0 = (rx0 * fr.w).toInt()
        val y0 = (ry0 * fr.h).toInt()
        val w = (rx1 * fr.w).toInt() - x0
        val h = (ry1 * fr.h).toInt() - y0
        if (w <= 0 || h <= 0) return false
        val green = BooleanArray(w * h)
        val orange = BooleanArray(w * h)
        for (y in 0 until h) {
            var o = (y0 + y) * fr.stride + x0 * 4
            for (x in 0 until w) {
                val r = fr.data[o].toInt() and 0xff
                val g = fr.data[o + 1].toInt() and 0xff
                val b = fr.data[o + 2].toInt() and 0xff
                o += 4
                if (max(r, max(g, b)) <= 200) continue
                val p = hsv(r, g, b)
                val hh = p and 0xff
                val ss = (p shr 8) and 0xff
                if (hh in 45..70 && ss > 150) green[y * w + x] = true
                if (hh in 8..22 && ss > 180) orange[y * w + x] = true
            }
        }
        val scale = (fr.h / 990f) * (fr.h / 990f)
        for (m in listOf(green, orange)) {
            val d = dilate(m, w, h, 2)
            for (c in comps(d, w, h)) {
                val cw = c[2] - c[0] + 1
                val ch = c[3] - c[1] + 1
                if (ch >= 0.015f * fr.h && ch <= 0.12f * fr.h && cw <= 0.6f * ch && c[4] >= 120f * scale) return true
            }
        }
        return false
    }

    /** Busca el anillo del minijuego en toda la pantalla (su posicion y tamaño varian). */
    fun locateRing(fr: Frame): RingFit? {
        val w = fr.w
        val h = fr.h
        val mask = BooleanArray(w * h)
        for (y in 0 until h) {
            var o = y * fr.stride
            for (x in 0 until w) {
                val r = fr.data[o].toInt() and 0xff
                val g = fr.data[o + 1].toInt() and 0xff
                val b = fr.data[o + 2].toInt() and 0xff
                o += 4
                if (max(r, max(g, b)) >= 70) continue
                val p = hsv(r, g, b)
                val hh = p and 0xff
                val ss = (p shr 8) and 0xff
                if (hh in 80..102 && ss > 100) mask[y * w + x] = true
            }
        }
        val comp = largest(mask, w, h) ?: return null
        if (comp.size < 0.002f * w * h) return null
        val n = comp.size
        var mx = 0.0
        var my = 0.0
        for (idx in comp) {
            mx += idx % w
            my += idx / w
        }
        mx /= n
        my /= n
        var sxx = 0.0
        var sxy = 0.0
        var syy = 0.0
        var sxz = 0.0
        var syz = 0.0
        var sz = 0.0
        for (idx in comp) {
            val x = idx % w - mx
            val y = idx / w - my
            val z = x * x + y * y
            sxx += x * x
            sxy += x * y
            syy += y * y
            sxz += x * z
            syz += y * z
            sz += z
        }
        val det = sxx * syy - sxy * sxy
        if (det == 0.0) return null
        val p = (sxz * syy - syz * sxy) / det
        val q = (syz * sxx - sxz * sxy) / det
        val c = sz / n
        val cx = mx + p / 2
        val cy = my + q / 2
        val r2 = c + (p / 2) * (p / 2) + (q / 2) * (q / 2)
        if (r2 <= 0.0) return null
        val r = sqrt(r2)
        var sum = 0.0
        var sum2 = 0.0
        for (idx in comp) {
            val d = sqrt(((idx % w) - cx) * ((idx % w) - cx) + ((idx / w) - cy) * ((idx / w) - cy))
            sum += d
            sum2 += d * d
        }
        val mean = sum / n
        val std = sqrt(max(sum2 / n - mean * mean, 0.0))
        if (r < 0.08 * h || r > 0.45 * h || std > 0.12 * r) return null
        return RingFit(cx.toFloat(), cy.toFloat(), (r * FIT_TO_R).toFloat(), n)
    }

    /** Analiza el anillo ya localizado: si sigue activo y donde esta el pez (coordenadas de captura). */
    fun analyzeRing(fr: Frame, cx: Float, cy: Float, R: Float): RingInfo {
        val scale = (R / REF_R) * (R / REF_R)
        val side = (2.6f * R).toInt() / 2 * 2
        val x0 = (cx - side / 2f).toInt()
        val y0 = (cy - side / 2f).toInt()
        val fish = BooleanArray(side * side)
        val green = BooleanArray(side * side)
        val wIn = (0.7f * R) * (0.7f * R)
        val wOut = (1.2f * R) * (1.2f * R)
        val rIn = (0.8f * R) * (0.8f * R)
        val rOut = (1.12f * R) * (1.12f * R)
        var dark = 0
        var ringGreen = 0
        var greenTotal = 0
        for (y in 0 until side) {
            val yy = y0 + y
            if (yy < 0 || yy >= fr.h) continue
            for (x in 0 until side) {
                val xx = x0 + x
                if (xx < 0 || xx >= fr.w) continue
                val dx = xx - cx
                val dy = yy - cy
                val d2 = dx * dx + dy * dy
                if (d2 < wIn || d2 > wOut) continue
                val o = yy * fr.stride + xx * 4
                val p = hsv(fr.data[o].toInt() and 0xff, fr.data[o + 1].toInt() and 0xff, fr.data[o + 2].toInt() and 0xff)
                val hh = p and 0xff
                val ss = (p shr 8) and 0xff
                val vv = (p shr 16) and 0xff
                val isDark = vv < 70 && hh in 80..102 && ss > 100
                val isGreen = hh in 40..85 && ss > 110 && vv > 170
                val isFish = hh in 3..20 && ss > 90 && vv > 200
                if (d2 >= rIn && d2 <= rOut) {
                    if (isDark) dark++
                    if (isGreen) ringGreen++
                }
                if (isFish) fish[y * side + x] = true
                if (isGreen) {
                    green[y * side + x] = true
                    greenTotal++
                }
            }
        }
        val greenRing = ringGreen > 8000 * scale
        val active = dark > 2500 * scale || greenRing

        var blob = largest(fish, side, side)
        if (blob != null && blob.size < 25 * scale) blob = null
        if (blob == null && !greenRing && greenTotal >= 30 * scale && greenTotal <= 2500 * scale) {
            blob = largest(green, side, side)
            if (blob != null && blob.size < 30 * scale) blob = null
        }
        if (blob == null) return RingInfo(active, false, 0f, 0f)
        var sx = 0.0
        var sy = 0.0
        for (idx in blob) {
            sx += idx % side
            sy += idx / side
        }
        return RingInfo(active, true, x0 + (sx / blob.size).toFloat(), y0 + (sy / blob.size).toFloat())
    }
}
