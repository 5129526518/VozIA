package com.tuyo.traductor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val reqCapture = 1
    private val reqPerm = 2
    private lateinit var status: TextView
    private lateinit var download: TextView
    private var testTts: TextToSpeech? = null

    // Idiomas de texto que se descargan para la traducción dentro del teléfono.
    private val modelTags = listOf("en", "fr", "de", "pt", "it", "ja", "ko", "zh")

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = s
            textSize = size
            setTextColor(0xFF151C2C.toInt())
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(6))
        }

    private fun button(s: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = s
            isAllCaps = false
            setOnClickListener { onClick() }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }
        col.addView(text("Traductor de pantalla 0.2", 26f, true))
        col.addView(
            text(
                "Dobla al español el audio de tus videos y traduce lo que ves en pantalla. " +
                    "Todo se procesa dentro del teléfono. Haz los pasos en orden.",
                15f
            )
        )
        status = text("", 15f)
        col.addView(status)

        col.addView(button("1. Permitir mostrar encima de otras apps") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        })
        col.addView(button("2. Permitir micrófono y notificaciones") {
            requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS),
                reqPerm
            )
        })
        col.addView(button("3. Descargar voz e idiomas (con internet, una sola vez)") { downloadAll() })
        download = text("", 14f)
        col.addView(download)
        col.addView(button("Probar la voz en español") { testVoice() })
        col.addView(button("4. Quitar límite de batería (recomendado en Xiaomi)") {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        })
        col.addView(button("5. Activar traductor") { activate() })
        col.addView(button("Detener traductor") {
            startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_STOP))
            refresh()
        })
        col.addView(
            text(
                "Al activar, Android pide permiso para grabar la pantalla: elige 'Toda la pantalla'. " +
                    "Aparece una burbuja pequeña. Un toque la enciende (verde) o apaga (gris) el doblaje. " +
                    "Mantenerla pulsada traduce la pantalla una vez. También puedes usar los botones de la notificación.",
                14f
            )
        )

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        testTts?.shutdown()
        super.onDestroy()
    }

    private fun mark(ok: Boolean) = if (ok) "✓" else "✗"

    private fun refresh() {
        val overlay = Settings.canDrawOverlays(this)
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notif = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val voice = VoskModel.dir(this) != null
        status.text = "${mark(overlay)} Mostrar encima de otras apps\n" +
            "${mark(mic)} Micrófono (para capturar el audio interno)\n" +
            "${mark(notif)} Notificaciones\n" +
            "${mark(voice)} Voz en inglés descargada\n" +
            "${mark(OverlayService.running)} Traductor activo"
    }

    private fun ui(msg: String) {
        runOnUiThread { download.text = msg }
    }

    private fun downloadAll() {
        Toast.makeText(this, "Descargando. No cierres la app hasta que diga Listo.", Toast.LENGTH_LONG).show()
        Thread {
            val voiceOk = VoskModel.download(this) { ui(it) }
            var failed = 0
            modelTags.forEachIndexed { i, tag ->
                ui("Descargando idiomas ${i + 1} de ${modelTags.size} ($tag)…")
                try {
                    Engine.ensureModel(tag)
                } catch (e: Exception) {
                    failed++
                }
            }
            ui(
                when {
                    !voiceOk -> "No se pudo descargar la voz en inglés. Revisa tu internet y toca el botón 3 otra vez."
                    failed > 0 -> "Voz lista. Faltaron $failed idiomas: toca el botón 3 otra vez."
                    else -> "✓ Listo: voz en inglés e idiomas descargados."
                }
            )
            runOnUiThread { refresh() }
        }.start()
    }

    private fun testVoice() {
        testTts?.shutdown()
        var t: TextToSpeech? = null
        t = TextToSpeech(this) { s ->
            val e = t
            if (s != TextToSpeech.SUCCESS || e == null) {
                toast("No pude iniciar la voz del teléfono.")
            } else if (!Tts.configure(e)) {
                toast("Falta la voz en español. Ve a Ajustes > Texto a voz y descarga el idioma Español.")
            } else {
                toast("Si no oyes nada, sube el volumen de alarma.")
                e.speak(
                    "Hola, esta es la voz que traducirá tus videos al español.",
                    TextToSpeech.QUEUE_FLUSH, null, "prueba"
                )
            }
        }
        testTts = t
    }

    private fun toast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
    }

    private fun activate() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Primero haz el paso 1.", Toast.LENGTH_LONG).show()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Haz el paso 2: sin ese permiso no se puede capturar el audio.", Toast.LENGTH_LONG).show()
            return
        }
        if (VoskModel.dir(this) == null) {
            Toast.makeText(this, "Haz el paso 3: falta descargar la voz en inglés.", Toast.LENGTH_LONG).show()
            return
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqCapture) {
            if (resultCode == RESULT_OK && data != null) {
                val i = Intent(this, OverlayService::class.java)
                    .putExtra(OverlayService.EXTRA_CODE, resultCode)
                    .putExtra(OverlayService.EXTRA_DATA, data)
                startForegroundService(i)
                moveTaskToBack(true)
            } else {
                Toast.makeText(this, "No diste permiso para grabar la pantalla.", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }
}
