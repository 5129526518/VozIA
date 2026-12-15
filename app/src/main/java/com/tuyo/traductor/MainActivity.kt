package com.tuyo.traductor

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private val bg = Color.parseColor("#0E1120")
    private val card = Color.parseColor("#181C30")
    private val accent = Color.parseColor("#FF8A5B")
    private val accent2 = Color.parseColor("#7C5CFF")
    private val ok = Color.parseColor("#4ADE80")
    private val muted = Color.parseColor("#9AA0B8")

    private lateinit var statusPill: TextView
    private lateinit var mainBtn: Button
    private lateinit var hint: TextView
    private lateinit var checklist: LinearLayout
    private lateinit var updateCard: LinearLayout
    private lateinit var updateText: TextView
    private lateinit var updateBtn: Button
    private lateinit var updateBar: ProgressBar
    private lateinit var downloadBar: ProgressBar
    private lateinit var downloadText: TextView
    private lateinit var versionText: TextView
    private val chips = ArrayList<TextView>()
    private val langChips = ArrayList<TextView>()
    private lateinit var voiceLabel: TextView

    private var pendingUpdate: Updater.Info? = null
    private var downloading = false
    private var tts: TextToSpeech? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun round(color: Int, r: Int = 18): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }

    private fun prefs() = getSharedPreferences("cfg", Context.MODE_PRIVATE)

    // ---------------------------------------------------------------- ciclo de vida

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        buildUi()
        refresh()
        checkUpdate(manual = false)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        tts?.shutdown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- interfaz

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = s
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun cardBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(card)
        setPadding(dp(18), dp(16), dp(18), dp(16))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) }
    }

    private fun smallButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        setTextColor(Color.WHITE)
        background = round(accent2, 12)
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        val root = ScrollView(this).apply { setBackgroundColor(bg); isFillViewport = true }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(28), dp(18), dp(32))
        }
        root.addView(col)

        // Cabecera con el logo
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.logo)
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        }
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        titles.addView(text("Traductor", 26f, Color.WHITE, true))
        versionText = text("", 12f, muted)
        titles.addView(versionText)
        header.addView(logo)
        header.addView(titles)
        col.addView(header)

        // Aviso de actualización
        updateCard = cardBox().apply {
            background = round(Color.parseColor("#2A2150"))
            visibility = View.GONE
        }
        updateCard.addView(text("Actualización disponible", 16f, Color.WHITE, true))
        updateText = text("", 13f, Color.parseColor("#D8D4F5")).apply { setPadding(0, dp(4), 0, dp(10)) }
        updateCard.addView(updateText)
        updateBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        updateCard.addView(updateBar)
        updateBtn = Button(this).apply {
            text = "Actualizar ahora"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = round(accent, 14)
            setOnClickListener { pendingUpdate?.let { startUpdate(it) } }
        }
        updateCard.addView(updateBtn)
        col.addView(updateCard)

        // Estado + botón principal
        val main = cardBox()
        statusPill = text("", 13f, Color.WHITE, true).apply {
            setPadding(dp(12), dp(5), dp(12), dp(5))
        }
        main.addView(statusPill, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        mainBtn = Button(this).apply {
            isAllCaps = false
            textSize = 18f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener { onMainClick() }
        }
        main.addView(mainBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(58)).apply { topMargin = dp(14) })
        hint = text("", 12f, muted).apply { setPadding(0, dp(10), 0, 0) }
        main.addView(hint)
        col.addView(main)

        // Preparación
        val prep = cardBox()
        prep.addView(text("Preparación", 16f, Color.WHITE, true))
        checklist = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        prep.addView(checklist)
        downloadBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        prep.addView(downloadBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        downloadText = text("", 12f, muted)
        prep.addView(downloadText)
        col.addView(prep)

        // Ajustes
        val set = cardBox()
        set.addView(text("Ajustes", 16f, Color.WHITE, true))

        set.addView(text("Volumen del audio original", 13f, muted).apply { setPadding(0, dp(12), 0, 0) })
        val duckLabel = text("", 13f, Color.WHITE, true)
        set.addView(duckLabel)
        val seek = SeekBar(this).apply {
            max = 50
            progress = Config.duck(this@MainActivity).coerceIn(0, 50)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    duckLabel.text = "$p %"
                    if (fromUser) Config.setDuck(this@MainActivity, p)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        duckLabel.text = "${seek.progress} %"
        set.addView(seek)
        set.addView(text("Se aplica la próxima vez que actives el traductor.", 11f, muted))

        set.addView(text("Retraso de la voz", 13f, muted).apply { setPadding(0, dp(14), 0, dp(6)) })
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val names = listOf("Rápido", "Equilibrado", "Preciso")
        names.forEachIndexed { i, n ->
            val c = TextView(this).apply {
                text = n
                gravity = Gravity.CENTER
                textSize = 13f
                setPadding(dp(8), dp(10), dp(8), dp(10))
                setOnClickListener {
                    Config.setLatency(this@MainActivity, i)
                    paintChips()
                }
            }
            chips.add(c)
            chipRow.addView(c, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) leftMargin = dp(8)
            })
        }
        set.addView(chipRow)
        set.addView(text(
            "Rápido: ~2 s, frases cortas. Equilibrado: ~3 s. Preciso: ~4 s, traduce mejor.",
            11f, muted).apply { setPadding(0, dp(6), 0, 0) })
        paintChips()

        // Idioma de los videos
        set.addView(text("Idioma de los videos", 13f, muted).apply { setPadding(0, dp(16), 0, dp(6)) })
        val langRowA = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val langRowB = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        Config.LANGS.forEachIndexed { i, pair ->
            val c = TextView(this).apply {
                text = pair.second
                gravity = Gravity.CENTER
                textSize = 13f
                setPadding(dp(4), dp(10), dp(4), dp(10))
                setOnClickListener {
                    Config.setLang(this@MainActivity, pair.first)
                    paintLangs()
                    refresh()
                }
            }
            langChips.add(c)
            (if (i < 3) langRowA else langRowB).addView(
                c, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i % 3 > 0) leftMargin = dp(8)
                }
            )
        }
        set.addView(langRowA)
        set.addView(langRowB, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        set.addView(text(
            "Cada idioma necesita su voz (descarga única, en la lista de arriba). El texto de la pantalla se traduce de cualquier idioma.",
            11f, muted).apply { setPadding(0, dp(6), 0, 0) })
        paintLangs()

        // Traducción en línea
        val sw = Switch(this).apply {
            text = "Traducción en línea (mejor calidad)"
            setTextColor(Color.WHITE)
            isChecked = Config.online(this@MainActivity)
            setPadding(0, dp(16), 0, 0)
            setOnCheckedChangeListener { _, v -> Config.setOnline(this@MainActivity, v) }
        }
        set.addView(sw)
        set.addView(text(
            "Encendido: solo el texto (nunca el audio ni imágenes) se envía a Google Translate. Traduce mucho mejor. " +
                "Apagado: todo queda en tu teléfono, pero traduce peor.",
            11f, muted).apply { setPadding(0, dp(4), 0, 0) })

        // Voz
        set.addView(text("Voz en español", 13f, muted).apply { setPadding(0, dp(16), 0, 0) })
        voiceLabel = text("", 13f, Color.WHITE, true)
        set.addView(voiceLabel)
        paintVoice()
        set.addView(text("Tono de la voz (más bajo = más grave)", 11f, muted).apply { setPadding(0, dp(8), 0, 0) })
        set.addView(SeekBar(this).apply {
            max = 40
            progress = Config.pitch(this@MainActivity) - 80
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) Config.setPitch(this@MainActivity, 80 + p)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
        set.addView(text(
            "Para más voces: Ajustes del teléfono > Texto a voz > Google > Instalar datos de voz.",
            11f, muted))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(16), 0, 0)
        }
        row.addView(smallButton("Elegir voz") { pickVoice() })
        row.addView(smallButton("Probar") { testVoice() }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        set.addView(row)
        set.addView(smallButton("Buscar actualizaciones") { checkUpdate(manual = true) }.also {
            it.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        })
        col.addView(set)

        col.addView(text(
            "Toca la burbuja para activar o apagar el doblaje. Mantenla pulsada para traducir lo que hay en pantalla.",
            12f, muted).apply { setPadding(dp(4), dp(16), dp(4), 0) })

        setContentView(root)
    }

    private fun paintLangs() {
        val sel = Config.lang(this)
        langChips.forEachIndexed { i, c ->
            val on = Config.LANGS[i].first == sel
            c.background = round(if (on) accent2 else Color.parseColor("#252A44"), 12)
            c.setTextColor(if (on) Color.WHITE else muted)
        }
    }

    private fun paintVoice() {
        val v = Config.voice(this)
        voiceLabel.text = if (v.isEmpty()) "Automática" else v
    }

    private fun paintChips() {
        val sel = Config.latency(this)
        chips.forEachIndexed { i, c ->
            c.background = round(if (i == sel) accent2 else Color.parseColor("#252A44"), 12)
            c.setTextColor(if (i == sel) Color.WHITE else muted)
        }
    }

    // ---------------------------------------------------------------- estado

    private fun overlayOk() = Settings.canDrawOverlays(this)
    private fun micOk() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun voiceOk() = VoskModel.dir(this, Config.lang(this)) != null
    private fun batteryOk() =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    private fun refresh() {
        versionText.text = "Versión ${Updater.installedCode(this)}"
        val running = OverlayService.running
        val ready = overlayOk() && micOk() && voiceOk()

        statusPill.text = if (running) "● Activo" else "● Apagado"
        statusPill.background = round(if (running) Color.parseColor("#14532D") else Color.parseColor("#3A3F5C"), 20)
        statusPill.setTextColor(if (running) ok else Color.WHITE)

        mainBtn.text = if (running) "Detener" else "Activar traductor"
        mainBtn.background = round(if (running) Color.parseColor("#C2410C") else accent, 16)
        mainBtn.isEnabled = running || ready
        mainBtn.alpha = if (mainBtn.isEnabled) 1f else 0.4f
        hint.text = when {
            running -> "Abre TikTok, Instagram o YouTube. La burbuja flotante controla todo."
            ready -> "Todo listo. Al activar, Android te pedirá permiso para capturar la pantalla y el audio."
            else -> "Completa la preparación de abajo para poder activar."
        }

        checklist.removeAllViews()
        addRow("Mostrar burbuja sobre otras apps", overlayOk(), "Permitir") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        addRow("Micrófono y notificaciones", micOk(), "Permitir") {
            val p = ArrayList<String>()
            p.add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) p.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissions(p.toTypedArray(), 1)
        }
        addRow("Voz para entender ${Config.langName(this)} (descarga única)", voiceOk(), if (downloading) "Descargando…" else "Descargar") {
            if (!downloading) downloadVoice()
        }
        addRow("Sin límite de batería (recomendado)", batteryOk(), "Permitir") {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun addRow(label: String, done: Boolean, action: String, onClick: () -> Unit) {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(2))
        }
        r.addView(text(if (done) "✓" else "○", 18f, if (done) ok else muted, true).apply {
            setPadding(0, 0, dp(12), 0)
        })
        r.addView(text(label, 14f, Color.WHITE), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (!done) r.addView(smallButton(action, onClick))
        checklist.addView(r)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        refresh()
    }

    // ---------------------------------------------------------------- activar / detener

    private fun onMainClick() {
        if (OverlayService.running) {
            startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_STOP))
            window.decorView.postDelayed({ refresh() }, 400)
        } else {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), 100)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100) {
            if (resultCode == RESULT_OK && data != null) {
                val i = Intent(this, OverlayService::class.java)
                    .putExtra(OverlayService.EXTRA_CODE, resultCode)
                    .putExtra(OverlayService.EXTRA_DATA, data)
                startForegroundService(i)
                moveTaskToBack(true)
            } else {
                Toast.makeText(this, "Sin ese permiso no puedo capturar el audio.", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------------------------------------------------------------- descarga de voz e idiomas

    private fun downloadVoice() {
        val lang = Config.lang(this)
        downloading = true
        downloadBar.visibility = View.VISIBLE
        downloadBar.progress = 0
        refresh()
        thread {
            val good = VoskModel.download(this, lang) { msg, pct ->
                runOnUiThread {
                    downloadText.text = msg
                    if (pct >= 0) downloadBar.progress = pct * 90 / 100
                }
            }
            if (good) {
                runOnUiThread {
                    downloadText.text = "Descargando el traductor sin internet…"
                    downloadBar.progress = 92
                }
                try {
                    Engine.ensureModel(lang)
                } catch (e: Exception) {
                    // Es solo el respaldo sin internet; se reintenta cuando haga falta.
                }
            }
            runOnUiThread {
                downloading = false
                downloadBar.visibility = View.GONE
                downloadText.text = if (good) "Listo." else "No se pudo descargar. Revisa tu internet e inténtalo otra vez."
                refresh()
            }
        }
    }

    // ---------------------------------------------------------------- probar voz

    private fun testVoice() {
        tts?.shutdown()
        tts = TextToSpeech(this) { status ->
            val t = tts ?: return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) {
                runOnUiThread { Toast.makeText(this, "El teléfono no tiene voz de síntesis.", Toast.LENGTH_LONG).show() }
                return@TextToSpeech
            }
            if (!Tts.configure(t, this)) {
                runOnUiThread {
                    Toast.makeText(this, "Falta la voz en español. Instálala en Ajustes > Texto a voz.", Toast.LENGTH_LONG).show()
                }
                return@TextToSpeech
            }
            t.speak("Hola, esta es la voz que traducirá tus videos al español.", TextToSpeech.QUEUE_FLUSH, null, "test")
        }
    }

    private fun pickVoice() {
        tts?.shutdown()
        tts = TextToSpeech(this) { status ->
            val t = tts
            if (t == null || status != TextToSpeech.SUCCESS) {
                runOnUiThread { Toast.makeText(this, "El teléfono no tiene voz de síntesis.", Toast.LENGTH_LONG).show() }
                return@TextToSpeech
            }
            val voices = Tts.spanishVoices(t)
            runOnUiThread {
                if (voices.isEmpty()) {
                    Toast.makeText(this, "No hay voces en español. Instálalas en Ajustes > Texto a voz.", Toast.LENGTH_LONG).show()
                } else {
                    val names = ArrayList<String>()
                    names.add("Automática (la mejor disponible)")
                    for (v in voices) {
                        names.add(v.name + "  (" + v.locale.country + (if (v.isNetworkConnectionRequired) ", en línea" else "") + ")")
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Elige una voz")
                        .setItems(names.toTypedArray()) { _, i ->
                            Config.setVoice(this, if (i == 0) "" else voices[i - 1].name)
                            paintVoice()
                            Tts.configure(t, this)
                            t.speak("Hola, así sonará la traducción de tus videos.", TextToSpeech.QUEUE_FLUSH, null, "demo")
                        }
                        .show()
                }
            }
        }
    }

    // ---------------------------------------------------------------- actualizaciones

    private fun checkUpdate(manual: Boolean) {
        thread {
            val r = try {
                Updater.check(this)
            } catch (e: Exception) {
                Updater.Result(null, "No pude comprobar: ${e.message}")
            }
            runOnUiThread {
                val info = r.info
                when {
                    info != null -> {
                        pendingUpdate = info
                        updateText.text = "Hay una versión nueva (${info.tag}).\n" + info.notes.take(300)
                        updateCard.visibility = View.VISIBLE
                        if (!isFinishing) {
                            AlertDialog.Builder(this)
                                .setTitle("Actualización disponible")
                                .setMessage("Hay una versión nueva (${info.tag}). ¿Actualizar ahora? Tus ajustes se conservan.")
                                .setPositiveButton("Actualizar") { _, _ -> startUpdate(info) }
                                .setNegativeButton("Después", null)
                                .show()
                        }
                    }
                    r.error != null -> if (manual) Toast.makeText(this, r.error, Toast.LENGTH_LONG).show()
                    else -> if (manual) Toast.makeText(this, "Ya tienes la última versión.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun startUpdate(info: Updater.Info) {
        if (!packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "Permite instalar desde esta app y vuelve a tocar Actualizar.", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        if (downloading) return
        downloading = true
        updateBtn.isEnabled = false
        updateBar.visibility = View.VISIBLE
        updateBar.progress = 0
        thread {
            try {
                val apk = Updater.download(this, info.url) { p ->
                    runOnUiThread { updateBar.progress = p; updateBtn.text = "Descargando $p %" }
                }
                runOnUiThread { updateBtn.text = "Instalando…" }
                Updater.install(this, apk)
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "No se pudo actualizar: ${e.message}", Toast.LENGTH_LONG).show()
                    updateBtn.text = "Actualizar ahora"
                    updateBtn.isEnabled = true
                    updateBar.visibility = View.GONE
                }
            } finally {
                downloading = false
            }
        }
    }
}
