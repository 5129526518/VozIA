package com.tuyo.traductor

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * Servicio en primer plano: dibuja el botón flotante y hace dos cosas.
 *  1) Botón "文A": captura la pantalla, lee el texto y lo reemplaza por su traducción al español.
 *  2) Botón del micrófono: escucha y muestra subtítulos en español.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "com.tuyo.traductor.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "traductor"

        @Volatile
        var running = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val capThread = HandlerThread("captura").apply { start() }
    private val capHandler = Handler(capThread.looper)
    private val work = Executors.newSingleThreadExecutor()
    private val speechWork = Executors.newSingleThreadExecutor()
    private lateinit var wm: WindowManager

    // Captura de pantalla
    private val lock = Any()
    private var latest: Image? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var curW = 0
    private var curH = 0
    private var dpi = 0
    private var started = false
    private var busy = false

    // Botón flotante
    private var bubble: View? = null
    private lateinit var bubbleLp: WindowManager.LayoutParams
    private var btnMic: ImageView? = null
    private var resultView: ResultView? = null

    // Voz
    private val langs = listOf(
        "en-US" to "Inglés", "fr-FR" to "Francés", "de-DE" to "Alemán", "pt-BR" to "Portugués",
        "it-IT" to "Italiano", "ja-JP" to "Japonés", "ko-KR" to "Coreano", "zh-CN" to "Chino"
    )
    private var langIndex = 0
    private var listening = false
    private var preferOffline = true
    private var recognizer: SpeechRecognizer? = null
    private var seq = 0
    private var subtitle: View? = null
    private var chip: TextView? = null
    private var origTv: TextView? = null
    private var transTv: TextView? = null

    private val imageListener = ImageReader.OnImageAvailableListener { r ->
        val img = try {
            r.acquireLatestImage()
        } catch (e: Exception) {
            null
        }
        if (img != null) {
            synchronized(lock) {
                latest?.close()
                latest = img
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundNow()
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!started) {
            started = true
            running = true
            try {
                setupProjection(code, data)
                buildBubble()
            } catch (e: Exception) {
                toast("No pude iniciar la captura: ${e.message}")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundNow() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Traductor activo", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Traductor activo")
            .setContentText("Toca para abrir. El botón flotante está en pantalla.")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "Detener", stop
                ).build()
            )
            .build()

        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        startForeground(1, n, types)
    }

    // ---------------------------------------------------------------- captura de pantalla

    private fun setupProjection(code: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mpm.getMediaProjection(code, data)
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { stopSelf() }
            }
        }, main)
        projection = p

        val b = wm.currentWindowMetrics.bounds
        curW = b.width()
        curH = b.height()
        dpi = resources.displayMetrics.densityDpi
        setupReader(curW, curH)
        display = p.createVirtualDisplay(
            "traductor", curW, curH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, null
        )
    }

    private fun setupReader(w: Int, h: Int) {
        synchronized(lock) {
            latest?.close()
            latest = null
        }
        val old = reader
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener(imageListener, capHandler)
        reader = r
        display?.let {
            it.resize(w, h, dpi)
            it.surface = r.surface
        }
        old?.close()
    }

    private fun imageToBitmap(img: Image): Bitmap {
        val plane = img.planes[0]
        val buf = plane.buffer
        val rowW = plane.rowStride / plane.pixelStride
        val full = Bitmap.createBitmap(rowW, img.height, Bitmap.Config.ARGB_8888)
        buf.rewind()
        full.copyPixelsFromBuffer(buf)
        if (rowW == img.width) return full
        val cropped = Bitmap.createBitmap(full, 0, 0, img.width, img.height)
        full.recycle()
        return cropped
    }

    private fun onTranslateTap() {
        if (resultView != null) {
            dismissResult()
            return
        }
        if (busy) return
        busy = true

        val b = wm.currentWindowMetrics.bounds
        if (b.width() != curW || b.height() != curH) {
            curW = b.width()
            curH = b.height()
            setupReader(curW, curH)
        }

        bubble?.visibility = View.INVISIBLE
        subtitle?.visibility = View.INVISIBLE
        synchronized(lock) {
            latest?.close()
            latest = null
        }

        work.execute {
            var bmp: Bitmap? = null
            try {
                Thread.sleep(450)
                for (i in 0 until 4) {
                    bmp = synchronized(lock) { latest?.let { imageToBitmap(it) } }
                    if (bmp != null) break
                    Thread.sleep(300)
                }
            } catch (e: Exception) {
                bmp = null
            }
            main.post {
                bubble?.visibility = View.VISIBLE
                subtitle?.visibility = View.VISIBLE
            }
            if (bmp == null) {
                toast("No pude capturar la pantalla. Intenta otra vez.")
                busy = false
                return@execute
            }
            val shot: Bitmap = bmp
            toast("Traduciendo…")
            try {
                val items = Engine.translateScreen(shot)
                main.post { showResult(shot, items) }
            } catch (e: Exception) {
                toast("Error al traducir: ${e.message}")
                shot.recycle()
            } finally {
                busy = false
            }
        }
    }

    private fun showResult(bmp: Bitmap, items: List<Item>) {
        dismissResult()
        if (items.isEmpty()) {
            bmp.recycle()
            toast("No encontré texto para traducir. Puede que ya esté en español o que el idioma no se pudo detectar.")
            return
        }
        val v = ResultView(this, bmp, items) { dismissResult() }
        val lp = WindowManager.LayoutParams(
            curW, curH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        try {
            wm.addView(v, lp)
            resultView = v
            bringBubbleToFront()
        } catch (e: Exception) {
            v.release()
            toast("No pude mostrar la traducción: ${e.message}")
        }
    }

    private fun dismissResult() {
        resultView?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
            it.release()
        }
        resultView = null
    }

    private fun bringBubbleToFront() {
        bubble?.let {
            try {
                wm.removeView(it)
                wm.addView(it, bubbleLp)
            } catch (e: Exception) {
            }
        }
        subtitle?.let {
            try {
                wm.removeView(it)
                wm.addView(it, subtitleLp())
            } catch (e: Exception) {
            }
        }
    }

    // ---------------------------------------------------------------- botón flotante

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun round(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius.toFloat()
        }

    private fun circleButton(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(dp(46), dp(46)).apply { topMargin = dp(6) }

    private fun buildBubble() {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = round(0xDD101820.toInt(), dp(28))
            setPadding(dp(6), dp(2), dp(6), dp(8))
        }

        val grip = TextView(this).apply {
            text = "⋯"
            setTextColor(0xFFAAAAAA.toInt())
            textSize = 20f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(26))
        }

        val btnTr = TextView(this).apply {
            text = "文A"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            background = round(0xFF2F55D4.toInt(), dp(23))
            layoutParams = circleButton()
            setOnClickListener { onTranslateTap() }
        }

        val mic = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            setPadding(dp(11), dp(11), dp(11), dp(11))
            background = round(0xFF2F55D4.toInt(), dp(23))
            layoutParams = circleButton()
            setOnClickListener { toggleMic() }
        }
        btnMic = mic

        val close = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            background = round(0xFF555B66.toInt(), dp(23))
            layoutParams = circleButton()
            setOnClickListener { stopSelf() }
        }

        col.addView(grip)
        col.addView(btnTr)
        col.addView(mic)
        col.addView(close)

        bubbleLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(220)
        }

        var sx = 0f
        var sy = 0f
        var ox = 0
        var oy = 0
        grip.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = e.rawX
                    sy = e.rawY
                    ox = bubbleLp.x
                    oy = bubbleLp.y
                }
                MotionEvent.ACTION_MOVE -> {
                    bubbleLp.x = ox + (e.rawX - sx).toInt()
                    bubbleLp.y = oy + (e.rawY - sy).toInt()
                    try {
                        wm.updateViewLayout(col, bubbleLp)
                    } catch (ex: Exception) {
                    }
                }
            }
            true
        }

        wm.addView(col, bubbleLp)
        bubble = col
    }

    private fun updateMicButton() {
        btnMic?.background = round(if (listening) 0xFFD32F2F.toInt() else 0xFF2F55D4.toInt(), dp(23))
    }

    // ---------------------------------------------------------------- micrófono y subtítulos

    private fun subtitleLp(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            y = dp(110)
            horizontalMargin = 0.03f
        }

    private fun chipText(): String = "Escuchando en: ${langs[langIndex].second}  ▾ (toca para cambiar)"

    private fun showSubtitle() {
        if (subtitle != null) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = round(0xE6000000.toInt(), dp(14))
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }
        chip = TextView(this).apply {
            text = chipText()
            setTextColor(0xFF8FB4FF.toInt())
            textSize = 13f
            setPadding(0, 0, 0, dp(6))
            setOnClickListener { nextLang() }
        }
        origTv = TextView(this).apply {
            text = "Escuchando…"
            setTextColor(0xFFBBBBBB.toInt())
            textSize = 13f
        }
        transTv = TextView(this).apply {
            text = ""
            setTextColor(Color.WHITE)
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        box.addView(chip)
        box.addView(origTv)
        box.addView(transTv)
        wm.addView(box, subtitleLp())
        subtitle = box
    }

    private fun hideSubtitle() {
        subtitle?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        subtitle = null
        chip = null
        origTv = null
        transTv = null
    }

    private fun toggleMic() {
        if (listening) stopListening() else startListening()
    }

    private fun buildIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langs[langIndex].first)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, preferOffline)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }

    private val restartRunnable = Runnable {
        if (listening) {
            try {
                recognizer?.cancel()
                recognizer?.startListening(buildIntent())
            } catch (e: Exception) {
            }
        }
    }

    private fun scheduleRestart(ms: Long) {
        main.removeCallbacks(restartRunnable)
        main.postDelayed(restartRunnable, ms)
    }

    private val clearRunnable = Runnable {
        origTv?.text = "Escuchando…"
        transTv?.text = ""
    }

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Falta el permiso de micrófono. Dalo desde la app y vuelve a activar el traductor.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Este teléfono no tiene reconocimiento de voz disponible.")
            return
        }
        listening = true
        updateMicButton()
        showSubtitle()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(listener)
        }
        scheduleRestart(50)
    }

    private fun stopListening() {
        listening = false
        main.removeCallbacks(restartRunnable)
        main.removeCallbacks(clearRunnable)
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (e: Exception) {
        }
        recognizer = null
        hideSubtitle()
        updateMicButton()
    }

    private fun nextLang() {
        langIndex = (langIndex + 1) % langs.size
        chip?.text = chipText()
        origTv?.text = "Escuchando…"
        transTv?.text = ""
        if (listening) scheduleRestart(200)
    }

    private fun handleText(b: Bundle?, isFinal: Boolean) {
        val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim() ?: return
        if (t.isEmpty()) return
        origTv?.text = t
        val my = ++seq
        val tag = langs[langIndex].first.substringBefore('-')
        speechWork.execute {
            val tr = try {
                Engine.translate(t, tag)
            } catch (e: Exception) {
                null
            }
            main.post {
                if (my == seq && listening) {
                    transTv?.text = tr ?: "No pude traducir. ¿Descargaste el idioma en la app?"
                    main.removeCallbacks(clearRunnable)
                    main.postDelayed(clearRunnable, 12000)
                }
            }
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            handleText(partialResults, false)
        }

        override fun onResults(results: Bundle?) {
            handleText(results, true)
            if (listening) scheduleRestart(150)
        }

        override fun onError(error: Int) {
            if (!listening) return
            when (error) {
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                    if (preferOffline) {
                        preferOffline = false
                        toast("No hay modelo de voz sin conexión para este idioma. Uso el reconocimiento en línea de Google.")
                        scheduleRestart(500)
                    } else {
                        toast("Ese idioma no está disponible para voz en este teléfono.")
                        stopListening()
                    }
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    toast("Falta el permiso de micrófono.")
                    stopListening()
                }
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> scheduleRestart(150)
                else -> scheduleRestart(900)
            }
        }
    }

    // ---------------------------------------------------------------- utilidades y cierre

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }

    override fun onDestroy() {
        running = false
        stopListening()
        dismissResult()
        bubble?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        bubble = null
        synchronized(lock) {
            latest?.close()
            latest = null
        }
        try {
            display?.release()
            reader?.close()
            projection?.stop()
        } catch (e: Exception) {
        }
        work.shutdownNow()
        speechWork.shutdownNow()
        capThread.quitSafely()
        super.onDestroy()
    }
}
