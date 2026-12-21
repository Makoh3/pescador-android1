package com.pescador.auto

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Estado compartido entre el servicio y la pantalla. */
object Shared {
    @Volatile var running = false
    @Volatile var catches = 0
    private val lines = ArrayList<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun log(s: String) {
        lines.add(fmt.format(Date()) + "  " + s)
        while (lines.size > 60) lines.removeAt(0)
    }

    @Synchronized
    fun tail(n: Int): String = lines.takeLast(n).joinToString("\n")
}

class Cfg(val castHold: Float, val castX: Float, val castY: Float) {
    companion object {
        fun load(c: Context): Cfg {
            val p = c.getSharedPreferences("cfg", Context.MODE_PRIVATE)
            return Cfg(p.getFloat("hold", 1.0f), p.getFloat("cx", 0.5f), p.getFloat("cy", 0.35f))
        }

        fun save(c: Context, hold: Float, x: Float, y: Float) {
            c.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
                .putFloat("hold", hold).putFloat("cx", x).putFloat("cy", y).apply()
        }
    }
}
