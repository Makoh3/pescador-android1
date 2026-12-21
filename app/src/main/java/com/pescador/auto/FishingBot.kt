package com.pescador.auto

import android.os.SystemClock

private class StopException : Exception()

/** Mismo ciclo que la version de PC: lanzar -> esperar "!" -> tocar -> seguir al pez. */
class FishingBot(private val cap: Capture, private val cfg: Cfg) : Thread("pescador") {
    @Volatile var stop = false
    private var failures = 0

    private fun now() = SystemClock.elapsedRealtime()

    private fun nap(ms: Long) {
        if (stop) throw StopException()
        if (ms > 0) sleep(ms)
        if (stop) throw StopException()
    }

    private fun gestures(): GestureService {
        return GestureService.instance ?: throw IllegalStateException("La accesibilidad no esta activada")
    }

    override fun run() {
        Shared.log("Listo. Pescando...")
        try {
            while (true) {
                nap(0)
                gestures()
                cap.ensure()
                cycle()
            }
        } catch (e: StopException) {
            // detenido por el usuario
        } catch (e: InterruptedException) {
            // detenido por el usuario
        } catch (e: Exception) {
            Shared.log("ERROR: ${e.message ?: e.toString()}")
        } finally {
            Shared.running = false
            Shared.log("Fin. Capturas: ${Shared.catches}")
        }
    }

    private fun cycle() {
        if (!cast()) return fail("no pude tocar la pantalla")
        if (!waitBite()) {
            Shared.log("Sin picada a tiempo; recojo y vuelvo a lanzar.")
            tap()
            nap(2000)
            return fail("sin picada")
        }
        nap(60 + (Math.random() * 100).toLong())
        tap()
        if (minigame()) {
            Shared.catches++
            failures = 0
            Shared.log("Pesca #${Shared.catches} completada")
            nap(2500)
        } else {
            Shared.log("El minijuego no aparecio / no termino.")
            fail("minijuego")
        }
    }

    private fun fail(why: String) {
        failures++
        if (failures >= 6) {
            Shared.log("Demasiados fallos seguidos ($why): me detengo. Revisa los ajustes.")
            stop = true
            throw StopException()
        }
    }

    private fun castPoint(): Pair<Float, Float> = Pair(cfg.castX * cap.realW, cfg.castY * cap.realH)

    private fun tap() {
        val (x, y) = castPoint()
        gestures().tap(x, y)
    }

    private fun cast(): Boolean {
        val (x, y) = castPoint()
        val ok = gestures().press(x, y, (cfg.castHold * 1000).toLong())
        nap(1500)
        return ok
    }

    private fun waitBite(): Boolean {
        val end = now() + 60_000
        while (now() < end) {
            cap.ensure()
            val fr = cap.grab()
            if (fr != null && Vision.biteVisible(fr, 0.15f, 0.08f, 0.85f, 0.62f)) return true
            nap(40)
        }
        return false
    }

    private fun minigame(): Boolean {
        // 1) localizar el anillo (posicion y tamaño cambian)
        var best: RingFit? = null
        var first = 0L
        val t0 = now()
        while (now() - t0 < 6000) {
            val fr = cap.grab()
            if (fr != null) {
                val fit = Vision.locateRing(fr)
                if (fit != null) {
                    if (first == 0L) first = now()
                    val b = best
                    if (b == null || fit.area > b.area) best = fit
                }
            }
            if (first != 0L && now() - first >= 200) break
            nap(30)
        }
        val fit = best ?: return false

        // 2) seguir al pez con el dedo apoyado
        val g = gestures()
        var down = false
        var lastActive = now()
        val t1 = now()
        try {
            while (true) {
                if (stop) throw StopException()
                val fr = cap.grab()
                if (fr == null) {
                    nap(15)
                    continue
                }
                val info = Vision.analyzeRing(fr, fit.cx, fit.cy, fit.r)
                if (info.active) {
                    lastActive = now()
                    if (info.hasTarget) {
                        val sx = cap.toScreenX(info.tx)
                        val sy = cap.toScreenY(info.ty)
                        if (!down) {
                            g.dragStart(sx, sy)
                            down = true
                        } else {
                            g.dragMove(sx, sy)
                        }
                    } else if (down) {
                        g.dragHold()      // el gancho ya esta sobre el pez: no soltar
                    } else {
                        nap(15)
                    }
                } else {
                    if (now() - lastActive >= 1500) return true
                    if (down) g.dragHold() else nap(15)
                }
                if (now() - t1 > 90_000) return false
            }
        } finally {
            if (down) g.dragEnd()
        }
    }
}
