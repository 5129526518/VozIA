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
import android.media.AudioManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.hypot

/**
 * Servicio en primer plano con UNA burbuja pequeña:
 *  - Un toque: enciende o apaga el doblaje (audio interno traducido con voz en español).
 *  - Mantener pulsada: traduce la pantalla una vez.
 * También hay botones en la notificación: "Traducir pantalla" y "Detener".
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "com.tuyo.traductor.STOP"
        const val ACTION_SCREEN = "com.tuyo.traductor.SCREEN"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL = "traductor"

        // Cuánto queda el volumen del video mientras el doblaje está activo (0.2 = 20%).
        private const val DUCK = 0.2f

        // Segundos que se queda visible la traducción de pantalla.
        private const val RESULT_SECONDS = 8L

        @Volatile
        var running = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val capThread = HandlerThread("captura").apply { start() }
    private val capHandler = Handler(capThread.looper)
    private val work = Executors.newSingleThreadExecutor()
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
    private var frameSeq = 0L

    // Burbuja
    private var bubble: TextView? = null
    private lateinit var bubbleLp: WindowManager.LayoutParams
    private var resultView: ResultView? = null
    private val hideResult = Runnable { dismissResult() }

    // Doblaje
    private var dubber: Dubber? = null
    private var dubbing = false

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
                frameSeq++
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
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SCREEN -> {
                if (started) onTranslateTap()
                return START_NOT_STICKY
            }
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
                startDubbing()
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
        val screen = PendingIntent.getService(
            this, 2, Intent(this, OverlayService::class.java).setAction(ACTION_SCREEN),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Traductor activo")
            .setContentText("Burbuja: un toque enciende o apaga el doblaje.")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_view),
                    "Traducir pantalla", screen
                ).build()
            )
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

        val seq0 = synchronized(lock) { frameSeq }
        main.post { bubble?.visibility = View.INVISIBLE }

        work.execute {
            var bmp: Bitmap? = null
            try {
                // Espera un cuadro nuevo sin la burbuja. Si la pantalla está quieta no llega ninguno
                // y entonces se usa el último que hay (que es el mismo contenido).
                for (i in 0 until 8) {
                    Thread.sleep(150)
                    if (synchronized(lock) { frameSeq } > seq0) break
                }
                Thread.sleep(120)
                bmp = synchronized(lock) { latest?.let { imageToBitmap(it) } }
            } catch (e: Exception) {
                bmp = null
            }
            main.post { bubble?.visibility = View.VISIBLE }
            if (bmp == null) {
                toast("No pude capturar la pantalla. Intenta otra vez.")
                busy = false
                return@execute
            }
            val shot: Bitmap = bmp
            toast("Traduciendo pantalla…")
            try {
                val items = Engine.translateScreen(Config.online(this), shot)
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
            toast("No encontré texto para traducir. ${Engine.lastReport}")
            return
        }
        val v = ResultView(this, bmp, items) { dismissResult() }
        // No intercepta toques: puedes seguir usando la app debajo. Se quita sola.
        val lp = WindowManager.LayoutParams(
            curW, curH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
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
            main.removeCallbacks(hideResult)
            main.postDelayed(hideResult, RESULT_SECONDS * 1000)
        } catch (e: Exception) {
            v.release()
            toast("No pude mostrar la traducción: ${e.message}")
        }
    }

    private fun dismissResult() {
        main.removeCallbacks(hideResult)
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
    }

    // ---------------------------------------------------------------- burbuja

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun round(color: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius.toFloat()
        }

    private fun updateBubble() {
        bubble?.background = round(if (dubbing) 0xDD1E9E5A.toInt() else 0xDD555B66.toInt(), dp(21))
    }

    private fun buildBubble() {
        val v = TextView(this).apply {
            text = "文A"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
        }
        bubble = v

        bubbleLp = WindowManager.LayoutParams(
            dp(42), dp(42),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(6)
            y = dp(260)
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var longFired = false
        val longPress = Runnable {
            if (!moved) {
                longFired = true
                onTranslateTap()
            }
        }
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = bubbleLp.x
                    startY = bubbleLp.y
                    moved = false
                    longFired = false
                    main.postDelayed(longPress, 650)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && hypot(dx, dy) > dp(8)) {
                        moved = true
                        main.removeCallbacks(longPress)
                    }
                    if (moved) {
                        bubbleLp.x = startX + dx.toInt()
                        bubbleLp.y = startY + dy.toInt()
                        try {
                            wm.updateViewLayout(v, bubbleLp)
                        } catch (ex: Exception) {
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    if (!moved && !longFired) toggleDubbing()
                }
                MotionEvent.ACTION_CANCEL -> main.removeCallbacks(longPress)
            }
            true
        }

        wm.addView(v, bubbleLp)
        updateBubble()
    }

    // ---------------------------------------------------------------- doblaje

    private fun toggleDubbing() {
        if (dubbing) stopDubbing() else startDubbing()
    }

    private fun startDubbing() {
        if (dubbing) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Falta el permiso de micrófono (paso 2). Lo necesita Android para capturar el audio interno.")
            return
        }
        if (VoskModel.dir(this, Config.lang(this)) == null) {
            toast("Falta la voz para ${Config.langName(this)}. Descárgala en la app.")
            return
        }
        val p = projection ?: return
        val d = Dubber(
            this, p,
            { msg -> toast(msg) },
            {
                main.post {
                    if (dubbing) {
                        dubbing = false
                        restoreVolume()
                        updateBubble()
                    }
                }
            }
        )
        dubber = d
        dubbing = true
        duck()
        updateBubble()
        d.start()
    }

    private fun stopDubbing() {
        dubbing = false
        dubber?.stop()
        dubber = null
        restoreVolume()
        updateBubble()
    }

    /** Baja el volumen del video y sube el canal de alarma, por donde suena la voz en español. */
    private fun duck() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val p = getSharedPreferences("duck", Context.MODE_PRIVATE)
            if (!p.contains("music")) {
                p.edit()
                    .putInt("music", am.getStreamVolume(AudioManager.STREAM_MUSIC))
                    .putInt("alarm", am.getStreamVolume(AudioManager.STREAM_ALARM))
                    .apply()
            }
            val origM = p.getInt("music", am.getStreamVolume(AudioManager.STREAM_MUSIC))
            val origA = p.getInt("alarm", am.getStreamVolume(AudioManager.STREAM_ALARM))
            val low = if (origM <= 1) origM else maxOf(1, Math.round(origM * (Config.duck(this) / 100f)))
            am.setStreamVolume(AudioManager.STREAM_MUSIC, low, 0)
            val wantA = maxOf(origA, Math.round(am.getStreamMaxVolume(AudioManager.STREAM_ALARM) * 0.7f))
            am.setStreamVolume(AudioManager.STREAM_ALARM, wantA, 0)
        } catch (e: Exception) {
        }
    }

    private fun restoreVolume() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val p = getSharedPreferences("duck", Context.MODE_PRIVATE)
            if (p.contains("music")) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, p.getInt("music", 5), 0)
                am.setStreamVolume(AudioManager.STREAM_ALARM, p.getInt("alarm", 5), 0)
                p.edit().clear().apply()
            }
        } catch (e: Exception) {
        }
    }

    // ---------------------------------------------------------------- utilidades y cierre

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }

    override fun onDestroy() {
        running = false
        stopDubbing()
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
        capThread.quitSafely()
        super.onDestroy()
    }
}
