package com.tuyo.traductor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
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
        col.addView(text("Traductor de pantalla", 26f, true))
        col.addView(
            text(
                "Traduce al español lo que ves en pantalla y lo que escuchas. " +
                    "El texto se lee y se traduce dentro del teléfono. Prepara los pasos en orden.",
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
        col.addView(button("3. Descargar idiomas (con internet, una sola vez)") { downloadModels() })
        download = text("", 14f)
        col.addView(download)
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
                "Al activar, el teléfono pedirá permiso para grabar la pantalla. " +
                    "Elige 'Toda la pantalla'. Después aparece un botón flotante: " +
                    "'文A' traduce lo que ves y el micrófono traduce lo que escuchas.",
                14f
            )
        )

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun mark(ok: Boolean) = if (ok) "✓" else "✗"

    private fun refresh() {
        val overlay = Settings.canDrawOverlays(this)
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notif = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        status.text = "${mark(overlay)} Mostrar encima de otras apps\n" +
            "${mark(mic)} Micrófono\n" +
            "${mark(notif)} Notificaciones\n" +
            "${mark(OverlayService.running)} Traductor activo"
    }

    private fun downloadModels() {
        Toast.makeText(this, "Descargando idiomas…", Toast.LENGTH_SHORT).show()
        Thread {
            var failed = 0
            modelTags.forEachIndexed { i, tag ->
                runOnUiThread { download.text = "Descargando ${i + 1} de ${modelTags.size} ($tag)…" }
                try {
                    Engine.ensureModel(tag)
                } catch (e: Exception) {
                    failed++
                }
            }
            runOnUiThread {
                download.text = if (failed == 0) {
                    "✓ Idiomas listos."
                } else {
                    "Faltaron $failed idiomas. Revisa tu internet y vuelve a tocar el botón 3."
                }
            }
        }.start()
    }

    private fun activate() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Primero haz el paso 1.", Toast.LENGTH_LONG).show()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(
                this,
                "Sin permiso de micrófono solo funcionará la traducción de pantalla.",
                Toast.LENGTH_LONG
            ).show()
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

    @Suppress("unused")
    private fun unusedView(v: View) = v
}
