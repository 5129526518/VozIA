package com.tuyo.traductor

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.PlaybackParams
import android.media.projection.MediaProjection
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Doblaje: captura el audio interno del teléfono (sin usar el micrófono, así no pausa el video),
 * lo transcribe en inglés, lo traduce al español y lo reproduce con voz del teléfono.
 *
 * La voz se sintetiza a un archivo y se reproduce con un AudioTrack propio. Así:
 *  - sale por los audífonos (cable o Bluetooth) si están conectados,
 *  - se puede cortar al instante al apagar,
 *  - se acelera según el retraso acumulado, sin tirar frases.
 */
class Dubber(
    private val ctx: Context,
    private val projection: MediaProjection,
    private val say: (String) -> Unit,
    private val onEnded: () -> Unit
) {
    private class Clip(val pcm: ShortArray, val rate: Int, val channels: Int, val flushAt: Long)
    private class Job(val flushAt: Long, val file: File)

    companion object {
        private const val RATE = 16000

        // Si una frase lleva más de esto esperando y hay otras nuevas, se salta.
        private const val MAX_LAG_MS = 6000L

        // Preajustes: 0 rápido, 1 equilibrado, 2 preciso.
        private val MIN_WORDS = intArrayOf(5, 7, 10)
        private val MAX_WORDS = intArrayOf(10, 14, 20)
        private val WAIT_MS = longArrayOf(1700L, 2600L, 3800L)

        // Palabras donde conviene cortar la frase (se corta justo antes de ellas).
        private val CONJ = setOf(
            "and", "but", "so", "because", "that", "which", "when", "then", "or",
            "while", "if", "where", "who", "as", "since", "although"
        )
    }

    private val lang = Config.lang(ctx)
    private val online = Config.online(ctx)
    private val minWords = MIN_WORDS[Config.latency(ctx)]
    private val maxWords = MAX_WORDS[Config.latency(ctx)]
    private val waitMs = WAIT_MS[Config.latency(ctx)]

    @Volatile
    private var running = false
    private var capThread: Thread? = null
    private var playThread: Thread? = null
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsReady = false

    // Desde cuándo no llega audio del teléfono (0 = está sonando).
    @Volatile
    private var silentSince = 0L

    @Volatile
    private var track: AudioTrack? = null
    private val queue = LinkedBlockingQueue<Clip>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val seq = AtomicInteger(0)
    private val translator = Executors.newSingleThreadExecutor()
    private val tmpDir = File(ctx.cacheDir, "voz").apply { mkdirs() }

    // Estado de la frase que se está escuchando
    private var emitted = 0
    private var utterStart = 0L
    private var lastEmit = 0L

    fun start() {
        if (running) return
        running = true
        initTts()
        capThread = Thread({ captureLoop() }, "doblaje-captura").also { it.start() }
        playThread = Thread({ playLoop() }, "doblaje-voz").also { it.start() }
    }

    /** Corta todo al instante. */
    fun stop() {
        running = false
        queue.clear()
        jobs.clear()
        try {
            track?.let {
                it.pause()
                it.flush()
                it.release()
            }
        } catch (e: Exception) {
        }
        capThread?.interrupt()
        playThread?.interrupt()
        translator.shutdownNow()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Exception) {
        }
        tts = null
        try {
            tmpDir.listFiles()?.forEach { it.delete() }
        } catch (e: Exception) {
        }
    }

    // ---------------------------------------------------------------- voz

    private fun initTts() {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(ctx) { status ->
            val e = engine
            if (status != TextToSpeech.SUCCESS || e == null) {
                say("No pude iniciar la voz del teléfono.")
            } else if (!Tts.configure(e, ctx)) {
                say("Falta la voz en español. En Ajustes > Texto a voz, descarga el idioma Español.")
            } else {
                e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId != null) finish(utteranceId)
                    }

                    override fun onError(utteranceId: String?) {
                        if (utteranceId != null) jobs.remove(utteranceId)?.file?.delete()
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId != null) jobs.remove(utteranceId)?.file?.delete()
                    }
                })
                ttsReady = true
            }
        }
        tts = engine
    }

    private fun synth(text: String, flushAt: Long) {
        val engine = tts ?: return
        if (!ttsReady || !running) return
        val id = "u" + seq.incrementAndGet()
        val f = File(tmpDir, "$id.wav")
        jobs[id] = Job(flushAt, f)
        engine.setSpeechRate(1.05f)
        val r = engine.synthesizeToFile(text, Bundle(), f, id)
        if (r != TextToSpeech.SUCCESS) jobs.remove(id)
    }

    private fun finish(id: String) {
        val job = jobs.remove(id) ?: return
        val clip = readWav(job.file, job.flushAt)
        job.file.delete()
        if (clip != null && running) queue.offer(clip)
    }

    private fun readWav(f: File, flushAt: Long): Clip? {
        return try {
            val b = f.readBytes()
            if (b.size < 44) return null
            val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 12
            var rate = 22050
            var ch = 1
            var bits = 16
            var dataStart = -1
            var dataLen = 0
            while (pos + 8 <= b.size) {
                val tag = String(b, pos, 4, Charsets.US_ASCII)
                val size = bb.getInt(pos + 4)
                if (tag == "fmt ") {
                    ch = bb.getShort(pos + 10).toInt()
                    rate = bb.getInt(pos + 12)
                    bits = bb.getShort(pos + 22).toInt()
                } else if (tag == "data") {
                    dataStart = pos + 8
                    dataLen = if (size < 0 || dataStart + size > b.size) b.size - dataStart else size
                    break
                }
                if (size < 0) break
                pos += 8 + size + (size and 1)
            }
            if (dataStart < 0 || bits != 16 || dataLen <= 1) return null
            val shorts = ShortArray(dataLen / 2)
            ByteBuffer.wrap(b, dataStart, dataLen).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
            Clip(shorts, rate, if (ch == 2) 2 else 1, flushAt)
        } catch (e: Exception) {
            null
        }
    }

    private fun newTrack(rate: Int, channels: Int): AudioTrack {
        val mask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(min, rate * channels))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    /** Si hay audífonos (cable, USB o Bluetooth) fuerza la salida hacia ellos. */
    private fun routeToHeadphones(t: AudioTrack) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val wanted = setOf(
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET
            )
            val d = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type in wanted }
            if (d?.id != t.preferredDevice?.id) t.setPreferredDevice(d)
        } catch (e: Exception) {
        }
    }

    /** Cuanto más atrasada va la voz, más rápido habla. */
    private fun speedFor(lagMs: Long): Float = when {
        lagMs < 1200 -> 1.0f
        lagMs < 2200 -> 1.2f
        lagMs < 3500 -> 1.4f
        lagMs < 5000 -> 1.6f
        else -> 1.8f
    }

    private fun playLoop() {
        var curRate = 0
        var curCh = 0
        try {
            while (running) {
                val clip = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val lag = SystemClock.elapsedRealtime() - clip.flushAt
                if (lag > MAX_LAG_MS && queue.isNotEmpty()) continue
                // Si ya no suena nada en el teléfono (saliste del video), no reproduce frases viejas.
                val ss = silentSince
                if (ss != 0L && SystemClock.elapsedRealtime() - ss > 2000L && lag > 4500L) continue

                if (track == null || clip.rate != curRate || clip.channels != curCh) {
                    try {
                        track?.release()
                    } catch (e: Exception) {
                    }
                    val nt = newTrack(clip.rate, clip.channels)
                    track = nt
                    curRate = clip.rate
                    curCh = clip.channels
                    nt.play()
                }
                val t = track ?: continue
                routeToHeadphones(t)
                try {
                    t.playbackParams = PlaybackParams().setSpeed(speedFor(lag)).setPitch(1.0f)
                } catch (e: Exception) {
                }
                var off = 0
                while (running && off < clip.pcm.size) {
                    val n = minOf(2400, clip.pcm.size - off)
                    val w = t.write(clip.pcm, off, n)
                    if (w <= 0) break
                    off += w
                }
            }
        } catch (e: InterruptedException) {
            // se apagó el doblaje
        } catch (e: Exception) {
            say("Error al reproducir la voz: ${e.message}")
        } finally {
            try {
                track?.pause()
                track?.flush()
                track?.release()
            } catch (e: Exception) {
            }
            track = null
        }
    }

    // ---------------------------------------------------------------- captura y reconocimiento

    private fun captureLoop() {
        val dir = VoskModel.dir(ctx, lang)
        if (dir == null) {
            say("Falta la voz para entender ${Config.langName(ctx)}. Descárgala en la app.")
            running = false
            onEnded()
            return
        }
        var model: Model? = null
        var rec: Recognizer? = null
        var ar: AudioRecord? = null
        try {
            if (!online) {
                try {
                    Engine.ensureModel(lang)
                } catch (e: Exception) {
                    say("No pude preparar el traductor sin internet. Conéctate o enciende la traducción en línea.")
                }
            }
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            val m = Model(dir.absolutePath)
            model = m
            val r = Recognizer(m, RATE.toFloat())
            rec = r

            val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(Process.myUid())
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val record = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(maxOf(minBuf, RATE * 2) * 2)
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            ar = record
            record.startRecording()
            say("Doblaje activo. Reproduce un video.")

            val buf = ByteArray(3200) // 100 ms de audio
            val t0 = SystemClock.elapsedRealtime()
            var heard = false
            var warned = false
            var errors = 0
            while (running) {
                val n = record.read(buf, 0, buf.size)
                if (n <= 0) {
                    if (++errors > 50) break
                    Thread.sleep(30)
                    continue
                }
                errors = 0

                var peak = 0
                var i = 0
                while (i + 1 < n) {
                    val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
                    val a = abs(s)
                    if (a > peak) peak = a
                    i += 2
                }
                if (peak > 300) heard = true
                if (peak < 150) {
                    if (silentSince == 0L) silentSince = SystemClock.elapsedRealtime()
                } else {
                    silentSince = 0L
                }
                // Sube el volumen de lo que escucha el reconocedor si el video suena bajito.
                if (peak in 200..9000) {
                    val gain = minOf(4f, 14000f / peak)
                    var k = 0
                    while (k + 1 < n) {
                        val v = ((buf[k + 1].toInt() shl 8) or (buf[k].toInt() and 0xFF)).toShort().toInt()
                        val g = (v * gain).toInt().coerceIn(-32768, 32767)
                        buf[k] = (g and 0xFF).toByte()
                        buf[k + 1] = ((g shr 8) and 0xFF).toByte()
                        k += 2
                    }
                }
                if (!heard && !warned && SystemClock.elapsedRealtime() - t0 > 25000) {
                    warned = true
                    say("No recibo audio del teléfono. Puede que la app bloquee la captura o que no esté sonando nada.")
                }

                if (r.acceptWaveForm(buf, n)) {
                    onFinal(JSONObject(r.result).optString("text"))
                } else {
                    onPartial(JSONObject(r.partialResult).optString("partial"))
                }
            }
        } catch (e: InterruptedException) {
            // se apagó el doblaje
        } catch (e: Exception) {
            say("Error del doblaje: ${e.message}")
        } finally {
            try {
                ar?.stop()
            } catch (e: Exception) {
            }
            try {
                ar?.release()
            } catch (e: Exception) {
            }
            try {
                rec?.close()
            } catch (e: Exception) {
            }
            try {
                model?.close()
            } catch (e: Exception) {
            }
            running = false
            onEnded()
        }
    }

    private fun onPartial(p: String) {
        val w = p.trim().split(" ").filter { it.isNotEmpty() }
        if (w.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (utterStart == 0L) {
            utterStart = now
            lastEmit = now
        }
        if (w.size < emitted) emitted = w.size
        // Se deja la última palabra sin enviar porque el reconocedor aún puede cambiarla.
        val available = w.size - 1 - emitted
        if (available >= maxWords || (available >= minWords && now - lastEmit >= waitMs)) {
            val seg = w.subList(emitted, emitted + available)
            var cut = available
            if (lang == "en" && available < maxWords) {
                // Corta justo antes de una conjunción para no partir las ideas por la mitad.
                var i = available - 1
                while (i >= minWords) {
                    if (seg[i].lowercase() in CONJ) {
                        cut = i
                        break
                    }
                    i--
                }
            }
            send(seg.subList(0, cut), false)
            emitted += cut
            lastEmit = now
        }
    }

    private fun onFinal(text: String) {
        val w = text.trim().split(" ").filter { it.isNotEmpty() }
        if (w.size > emitted) {
            val rest = w.subList(emitted, w.size)
            // Una sola palabra suelta casi siempre es ruido ("the", "a").
            if (!(rest.size < 2 && emitted == 0)) send(rest, true)
        }
        emitted = 0
        utterStart = 0L
    }

    private fun send(words: List<String>, endOfSentence: Boolean) {
        if (words.isEmpty() || !running) return
        val cjk = lang == "zh" || lang == "ja"
        var t = words.joinToString(if (cjk) "" else " ")
        if (!cjk) t = t.replaceFirstChar { it.uppercase() }
        t += if (endOfSentence) "." else ","
        val text = t
        val flushAt = SystemClock.elapsedRealtime()
        try {
            translator.execute {
                val es = try {
                    Engine.translateAny(text, lang, online)
                } catch (e: Exception) {
                    null
                }
                if (!es.isNullOrBlank() && running) synth(es, flushAt)
            }
        } catch (e: Exception) {
        }
    }
}
