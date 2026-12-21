package com.pescador.auto

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var hold: EditText
    private lateinit var cx: EditText
    private lateinit var cy: EditText
    private val ui = Handler(Looper.getMainLooper())
    private val REQ_CAPTURE = 1

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun field(parent: LinearLayout, label: String, value: String): EditText {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(TextView(this).apply { text = label }, LinearLayout.LayoutParams(0, -2, 1f))
        val e = EditText(this).apply {
            setText(value)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            minEms = 4
        }
        row.addView(e)
        parent.addView(row)
        return e
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cfg = Cfg.load(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        root.addView(TextView(this).apply { text = "Pescador Auto"; textSize = 22f })
        status = TextView(this).apply { textSize = 15f }
        root.addView(status)

        root.addView(Button(this).apply {
            text = "1. Activar accesibilidad"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        root.addView(Button(this).apply {
            text = "2. Iniciar pesca"
            setOnClickListener { startFishing() }
        })
        root.addView(Button(this).apply {
            text = "Detener"
            setOnClickListener {
                startService(Intent(this@MainActivity, BotService::class.java).setAction("STOP"))
            }
        })

        root.addView(TextView(this).apply { text = "\nAjustes"; textSize = 16f })
        hold = field(root, "Segundos manteniendo el dedo al lanzar", cfg.castHold.toString())
        cx = field(root, "Donde tocar al lanzar: X (0 a 1)", cfg.castX.toString())
        cy = field(root, "Donde tocar al lanzar: Y (0 a 1)", cfg.castY.toString())

        logView = TextView(this).apply { textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE }
        val scroll = ScrollView(this)
        scroll.addView(logView)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    private fun num(e: EditText, def: Float) = e.text.toString().replace(',', '.').toFloatOrNull() ?: def

    private fun startFishing() {
        if (GestureService.instance == null) {
            Toast.makeText(this, "Primero activa la accesibilidad (paso 1)", Toast.LENGTH_LONG).show()
            return
        }
        if (Shared.running) {
            Toast.makeText(this, "Ya esta pescando", Toast.LENGTH_SHORT).show()
            return
        }
        Cfg.save(this, num(hold, 1f), num(cx, 0.5f).coerceIn(0f, 1f), num(cy, 0.35f).coerceIn(0f, 1f))
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode == RESULT_OK && data != null) {
            val i = Intent(this, BotService::class.java).putExtra("code", resultCode).putExtra("data", data)
            startForegroundService(i)
            packageManager.getLaunchIntentForPackage("com.roblox.client")?.let { startActivity(it) }
        } else {
            Toast.makeText(this, "Hace falta permitir la captura de pantalla", Toast.LENGTH_LONG).show()
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            val acc = if (GestureService.instance != null) "Accesibilidad: ACTIVA" else "Accesibilidad: apagada (paso 1)"
            val run = if (Shared.running) "Estado: PESCANDO  -  capturas: ${Shared.catches}" else "Estado: detenido"
            status.text = "$acc\n$run"
            logView.text = Shared.tail(25)
            ui.postDelayed(this, 500)
        }
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresh)
    }

    override fun onPause() {
        ui.removeCallbacks(refresh)
        super.onPause()
    }
}
