package com.pescador.auto

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Captura de pantalla en RGBA (4 bytes por pixel). */
class Frame(val w: Int, val h: Int, val data: ByteArray, val stride: Int)

class RingFit(val cx: Float, val cy: Float, val r: Float, val area: Int)

class RingInfo(val active: Boolean, val hasTarget: Boolean, val tx: Float, val ty: Float, val fishSeen: Boolean)

/**
 * Deteccion por color. Es un port de detect.py (version de PC), con los mismos umbrales
 * medidos en las grabaciones: "!" verde/naranja/azul, anillo del minijuego y pez de cada rareza.
 */
object Vision {
    // ---- COLORES EDITABLES: {matiz_min, matiz_max, saturacion_min, brillo_min} (matiz 0-179 como OpenCV) ----
    /** Color del "!" de picada: verde, naranja (legendario), azul (rare). */
    val BITE_COLORS = arrayOf(
        intArrayOf(45, 70, 150, 200),
        intArrayOf(8, 22, 180, 200),
        intArrayOf(105, 135, 150, 200)
    )

    /** Color del icono del pez en el minijuego: naranja y azul/lavanda. */
    val FISH_COLORS = arrayOf(
        intArrayOf(3, 22, 55, 190),
        intArrayOf(106, 135, 60, 170)
    )

    private const val REF_R = 178f
    private const val FIT_TO_R = 0.18f / 0.158f

    private var qbuf = IntArray(0)
    private var tmpA = BooleanArray(0)
    private var tmpB = BooleanArray(0)
    private var biteMasks = Array(0) { BooleanArray(0) }
    private var fishBuf = BooleanArray(0)
    private var greenBuf = BooleanArray(0)
    private var genBuf = BooleanArray(0)
    private var ringMask = BooleanArray(0)

    private fun ensure(a: BooleanArray, n: Int): BooleanArray = if (a.size >= n) a else BooleanArray(n)

    private fun cleared(a: BooleanArray, n: Int): BooleanArray {
        val b = ensure(a, n)
        java.util.Arrays.fill(b, 0, n, false)
        return b
    }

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

    private fun inAny(ranges: Array<IntArray>, h: Int, s: Int, v: Int): Boolean {
        for (r in ranges) {
            if (h >= r[0] && h <= r[1] && s > r[2] && v > r[3]) return true
        }
        return false
    }

    /** Componentes conectados (8 vecinos). Cada uno: [minX, minY, maxX, maxY, area]. Consume la mascara. */
    private fun comps(mask: BooleanArray, w: Int, h: Int): List<IntArray> {
        val total = w * h
        if (qbuf.size < total) qbuf = IntArray(total)
        val q = qbuf
        val out = ArrayList<IntArray>()
        for (i in 0 until total) {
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

    /** Componente conectado mas grande, como lista de indices de pixel (o null). Consume la mascara. */
    private fun largest(mask: BooleanArray, w: Int, h: Int): IntArray? {
        val total = w * h
        if (qbuf.size < total) qbuf = IntArray(total)
        val q = qbuf
        var best: IntArray? = null
        for (i in 0 until total) {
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

    /** Los k componentes conectados mas grandes (con al menos minArea pixeles), de mayor a menor. Consume la mascara. */
    private fun topComps(mask: BooleanArray, w: Int, h: Int, k: Int, minArea: Int): List<IntArray> {
        val total = w * h
        if (qbuf.size < total) qbuf = IntArray(total)
        val q = qbuf
        val found = ArrayList<IntArray>()
        for (i in 0 until total) {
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
                        val kk = ny * w + nx
                        if (mask[kk]) {
                            mask[kk] = false
                            q[tail++] = kk
                        }
                    }
                }
            }
            if (tail >= minArea) found.add(q.copyOf(tail))
        }
        found.sortByDescending { it.size }
        return if (found.size > k) found.subList(0, k) else found
    }

    /** Dilata la mascara (cuadrado de radio rad). Devuelve un buffer interno reutilizado: usarlo enseguida. */
    private fun dilate(src: BooleanArray, w: Int, h: Int, rad: Int): BooleanArray {
        val n = w * h
        tmpA = cleared(tmpA, n)
        tmpB = cleared(tmpB, n)
        val a = tmpA
        val b = tmpB
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (src[y * w + x]) {
                    for (xx in max(0, x - rad)..min(w - 1, x + rad)) a[y * w + xx] = true
                }
            }
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (a[y * w + x]) {
                    for (yy in max(0, y - rad)..min(h - 1, y + rad)) b[yy * w + x] = true
                }
            }
        }
        return b
    }

    /** Centro del mayor grupo de pixeles (une las partes del icono: cuerpo, ojo, contorno). */
    private fun fishBlob(mask: BooleanArray, w: Int, h: Int, minArea: Float): FloatArray? {
        val d = dilate(mask, w, h, 2)
        val total = w * h
        if (qbuf.size < total) qbuf = IntArray(total)
        val q = qbuf
        var bestCount = 0
        var bestX = 0.0
        var bestY = 0.0
        for (i in 0 until total) {
            if (!d[i]) continue
            var head = 0
            var tail = 0
            q[tail++] = i
            d[i] = false
            var cnt = 0
            var sx = 0.0
            var sy = 0.0
            while (head < tail) {
                val p = q[head++]
                val x = p % w
                val y = p / w
                if (mask[p]) {
                    cnt++
                    sx += x
                    sy += y
                }
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= h) continue
                    for (dx in -1..1) {
                        val nx = x + dx
                        if (nx < 0 || nx >= w) continue
                        val k = ny * w + nx
                        if (d[k]) {
                            d[k] = false
                            q[tail++] = k
                        }
                    }
                }
            }
            if (cnt > bestCount) {
                bestCount = cnt
                bestX = sx / cnt
                bestY = sy / cnt
            }
        }
        if (bestCount == 0 || bestCount < minArea) return null
        return floatArrayOf(bestX.toFloat(), bestY.toFloat())
    }

    /**
     * True si se ve un "!" de picada (de cualquiera de los colores de BITE_COLORS) en la region dada
     * (fracciones de la pantalla). Los "?" no cuentan: el "!" es mucho mas alto que ancho.
     */
    fun biteVisible(fr: Frame, rx0: Float, ry0: Float, rx1: Float, ry1: Float): Boolean {
        val x0 = (rx0 * fr.w).toInt()
        val y0 = (ry0 * fr.h).toInt()
        val w = (rx1 * fr.w).toInt() - x0
        val h = (ry1 * fr.h).toInt() - y0
        if (w <= 0 || h <= 0) return false
        val ranges = BITE_COLORS
        val n = w * h
        if (biteMasks.size != ranges.size) biteMasks = Array(ranges.size) { BooleanArray(0) }
        for (k in ranges.indices) biteMasks[k] = cleared(biteMasks[k], n)
        var minV = 255
        for (r in ranges) minV = min(minV, r[3])
        for (y in 0 until h) {
            var o = (y0 + y) * fr.stride + x0 * 4
            for (x in 0 until w) {
                val r = fr.data[o].toInt() and 0xff
                val g = fr.data[o + 1].toInt() and 0xff
                val b = fr.data[o + 2].toInt() and 0xff
                o += 4
                if (max(r, max(g, b)) <= minV) continue
                val p = hsv(r, g, b)
                val hh = p and 0xff
                val ss = (p shr 8) and 0xff
                val vv = (p shr 16) and 0xff
                for (k in ranges.indices) {
                    val c = ranges[k]
                    if (hh >= c[0] && hh <= c[1] && ss > c[2] && vv > c[3]) biteMasks[k][y * w + x] = true
                }
            }
        }
        val scale = (fr.h / 990f) * (fr.h / 990f)
        for (k in ranges.indices) {
            val d = dilate(biteMasks[k], w, h, 2)
            for (c in comps(d, w, h)) {
                val cw = c[2] - c[0] + 1
                val ch = c[3] - c[1] + 1
                if (ch >= 0.02f * fr.h && ch <= 0.09f * fr.h && cw <= 0.6f * ch && c[4] >= 120f * scale) return true
            }
        }
        return false
    }

    /** Busca el anillo del minijuego en toda la pantalla (su posicion y tamaño varian). */
    fun locateRing(fr: Frame): RingFit? {
        val w = fr.w
        val h = fr.h
        ringMask = cleared(ringMask, w * h)
        val mask = ringMask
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
        // Con la pantalla oscurecida (pesca legendaria) el pasto oscuro tambien entra en la mascara:
        // se prueban los componentes mas grandes y se elige el que mejor ajusta a un circulo.
        var best: RingFit? = null
        var bestScore = 0.0
        for (comp in topComps(mask, w, h, 8, (0.002f * w * h).toInt())) {
            var minX = w
            var maxX = 0
            var minY = h
            var maxY = 0
            for (idx in comp) {
                val x = idx % w
                val y = idx / w
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            if (maxX - minX > 0.6 * h || maxY - minY > 0.6 * h) continue
            val fit = fitCircle(comp, w, h) ?: continue
            val score = fit.second
            val cur = best
            if (cur == null || score < bestScore - 0.02 || (kotlin.math.abs(score - bestScore) <= 0.02 && fit.first.area > cur.area)) {
                best = fit.first
                bestScore = score
            }
        }
        return best
    }

    /** Ajuste de circulo (Kasa). Devuelve (anillo, desviacion/radio) o null si no parece un anillo. */
    private fun fitCircle(comp: IntArray, w: Int, h: Int): Pair<RingFit, Double>? {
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
            val dx = (idx % w) - cx
            val dy = (idx / w) - cy
            val d = sqrt(dx * dx + dy * dy)
            sum += d
            sum2 += d * d
        }
        val mean = sum / n
        val std = sqrt(max(sum2 / n - mean * mean, 0.0))
        if (r < 0.08 * h || r > 0.45 * h || std > 0.12 * r) return null
        return Pair(RingFit(cx.toFloat(), cy.toFloat(), (r * FIT_TO_R).toFloat(), n), std / r)
    }

    /** Analiza el anillo ya localizado: si sigue activo y donde esta el pez (coordenadas de captura). */
    fun analyzeRing(fr: Frame, cx: Float, cy: Float, R: Float, generic: Boolean): RingInfo {
        val scale = (R / REF_R) * (R / REF_R)
        val side = (2.6f * R).toInt() / 2 * 2
        val x0 = (cx - side / 2f).toInt()
        val y0 = (cy - side / 2f).toInt()
        val n = side * side
        fishBuf = cleared(fishBuf, n)
        greenBuf = cleared(greenBuf, n)
        genBuf = cleared(genBuf, n)
        val fish = fishBuf
        val green = greenBuf
        val gen = genBuf
        val wIn = (0.7f * R) * (0.7f * R)
        val wOut = (1.2f * R) * (1.2f * R)
        val rIn = (0.8f * R) * (0.8f * R)
        val rOut = (1.12f * R) * (1.12f * R)
        var dark = 0
        var ringGreen = 0
        var greenTotal = 0
        var genTotal = 0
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
                if (d2 >= rIn && d2 <= rOut) {
                    if (isDark) dark++
                    if (isGreen) ringGreen++
                }
                val idx = y * side + x
                if (inAny(FISH_COLORS, hh, ss, vv)) fish[idx] = true
                if (isGreen) {
                    green[idx] = true
                    greenTotal++
                }
                if (((hh in 105..165) || (hh in 3..40)) && ss > 70 && vv > 170) {
                    gen[idx] = true
                    genTotal++
                }
            }
        }
        val greenRing = ringGreen > 8000 * scale
        val active = dark > 2500 * scale || greenRing

        var tgt: FloatArray? = fishBlob(fish, side, side, 25 * scale)
        val fishSeen = tgt != null
        if (tgt == null && !greenRing) {
            // El gancho esta sobre el pez: el icono se pone verde
            if (greenTotal >= 30 * scale && greenTotal <= 2500 * scale) {
                val b = largest(green, side, side)
                if (b != null && b.size >= 30 * scale) {
                    var sx = 0.0
                    var sy = 0.0
                    for (idx in b) {
                        sx += idx % side
                        sy += idx / side
                    }
                    tgt = floatArrayOf((sx / b.size).toFloat(), (sy / b.size).toFloat())
                }
            }
            // Rarezas de color desconocido: cualquier icono "de color raro" que no sea agua, anillo ni rojo
            if (tgt == null && generic && genTotal >= 40 * scale && genTotal <= 2500 * scale) {
                tgt = fishBlob(gen, side, side, 40 * scale)
            }
        }
        if (tgt == null) return RingInfo(active, false, 0f, 0f, false)
        return RingInfo(active, true, x0 + tgt[0], y0 + tgt[1], fishSeen)
    }
}
