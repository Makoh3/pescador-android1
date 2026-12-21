package com.pescador.auto

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Servicio de accesibilidad: es lo que toca la pantalla por vos. */
class GestureService : AccessibilityService() {
    companion object {
        @Volatile var instance: GestureService? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var stroke: GestureDescription.StrokeDescription? = null
    private var lastX = 0f
    private var lastY = 0f

    override fun onServiceConnected() {
        instance = this
        Shared.log("Accesibilidad conectada")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** Envia un gesto y espera a que termine. Se llama desde el hilo del bot, no desde el principal. */
    private fun dispatch(sd: GestureDescription.StrokeDescription): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val cb = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok.set(true)
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }
        val gd = GestureDescription.Builder().addStroke(sd).build()
        main.post { if (!dispatchGesture(gd, cb, null)) latch.countDown() }
        latch.await(4, TimeUnit.SECONDS)
        return ok.get()
    }

    /** Apoya el dedo en (x, y) durante ms milisegundos (sirve para tocar o para mantener y lanzar). */
    fun press(x: Float, y: Float, ms: Long): Boolean {
        val p = Path().apply { moveTo(x, y) }
        return dispatch(GestureDescription.StrokeDescription(p, 0, ms.coerceAtLeast(1)))
    }

    fun tap(x: Float, y: Float): Boolean = press(x, y, 60)

    // --- Dedo apoyado que se va moviendo (minijuego): trazos encadenados con continueStroke ---

    private fun seg(toX: Float, toY: Float, cont: Boolean, dur: Long): Boolean {
        val p = Path().apply {
            moveTo(lastX, lastY)
            if (toX != lastX || toY != lastY) lineTo(toX, toY)
        }
        val prev = stroke
        val sd = if (prev == null) GestureDescription.StrokeDescription(p, 0, dur, cont)
        else prev.continueStroke(p, 0, dur, cont)
        val ok = dispatch(sd)
        lastX = toX
        lastY = toY
        stroke = if (cont && ok) sd else null
        return ok
    }

    fun dragStart(x: Float, y: Float): Boolean {
        stroke = null
        lastX = x
        lastY = y
        return seg(x, y, true, 45)
    }

    fun dragMove(x: Float, y: Float): Boolean = if (stroke == null) dragStart(x, y) else seg(x, y, true, 45)

    /** Mantiene el dedo donde esta (no deja que se corte el toque). */
    fun dragHold(): Boolean = if (stroke == null) false else seg(lastX, lastY, true, 45)

    fun dragEnd() {
        if (stroke != null) seg(lastX, lastY, false, 10)
        stroke = null
    }
}
