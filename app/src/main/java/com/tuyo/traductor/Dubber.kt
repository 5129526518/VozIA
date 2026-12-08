package com.tuyo.traductor

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Doblaje: captura el audio interno del teléfono (sin usar el micrófono, así no pausa el video),
 * lo transcribe en inglés, lo traduce al español y lo lee con voz del teléfono.
 */
class Dubber(
    private val ctx: Context,
    private val projection: MediaProjection,
    private val say: (String) -> Unit,
    private val onEnded: () -> Unit
) {
    companion object {
        // Menos palabras = menos retraso, pero frases más cortadas y peor traducción.
        private const val MAX_WORDS = 9
        private const val MIN_WORDS = 4
        private const val MAX_WAIT_MS = 1800L
        private const val RATE = 16000
    }

    @Volatile
    private var running = false
    private var thread: Thread? = null
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsReady = false
    private val pending = AtomicInteger(0)
    private val translator = Executors.newSingleThreadExecutor()

    // Estado de la frase que se está escuchando
    private var emitted = 0
    private var utterStart = 0L
    private var lastEmit = 0L

    fun start() {
        if (running) return
        running = true
        initTts()
        thread = Thread({ loop() }, "doblaje").also { it.start() }
    }

    fun stop() {
        running = false
        thread?.interrupt()
        translator.shutdownNow()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Exception) {
        }
        tts = null
    }

    private fun initTts() {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(ctx) { status ->
            val e = engine
            if (status != TextToSpeech.SUCCESS || e == null) {
                say("No pude iniciar la voz del teléfono.")
            } else if (!Tts.configure(e)) {
                say("Falta la voz en español. En Ajustes > Texto a voz, descarga el idioma Español.")
            } else {
                e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        pending.updateAndGet { maxOf(0, it - 1) }
                    }

                    override fun onError(utteranceId: String?) {
                        pending.updateAndGet { maxOf(0, it - 1) }
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        pending.updateAndGet { maxOf(0, it - 1) }
                    }
                })
                ttsReady = true
            }
        }
        tts = engine
    }

    private fun loop() {
        val dir = VoskModel.dir(ctx)
        if (dir == null) {
            say("Falta la voz en inglés. Descárgala en la app (botón 3).")
            running = false
            onEnded()
            return
        }
        var model: Model? = null
        var rec: Recognizer? = null
        var ar: AudioRecord? = null
        try {
            try {
                Engine.ensureModel("en")
            } catch (e: Exception) {
                say("No pude preparar el traductor de inglés. ¿Descargaste los idiomas (botón 3)?")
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
        val text = p.trim()
        if (text.isEmpty()) return
        val w = text.split(" ")
        val now = SystemClock.elapsedRealtime()
        if (utterStart == 0L) {
            utterStart = now
            lastEmit = now
        }
        if (w.size < emitted) emitted = w.size
        // Se deja la última palabra sin enviar porque el reconocedor aún puede cambiarla.
        val available = w.size - 1 - emitted
        if (available >= MAX_WORDS || (available >= MIN_WORDS && now - lastEmit > MAX_WAIT_MS)) {
            send(w.subList(emitted, emitted + available), false)
            emitted += available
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
        var t = words.joinToString(" ")
        t = t.replaceFirstChar { it.uppercase() }
        if (endOfSentence) t += "."
        val text = t
        try {
            translator.execute {
                val es = try {
                    Engine.translate(text, "en")
                } catch (e: Exception) {
                    null
                }
                if (!es.isNullOrBlank() && running) speak(es)
            }
        } catch (e: Exception) {
        }
    }

    private fun speak(t: String) {
        val engine = tts ?: return
        if (!ttsReady) return
        val q = pending.get()
        if (q >= 6) {
            // Se atrasó demasiado: salta lo viejo para volver a estar al día.
            engine.stop()
            pending.set(0)
        }
        // El español dura más que el inglés: acelera la voz si se acumula cola.
        val rate = when {
            q >= 4 -> 1.6f
            q >= 2 -> 1.4f
            else -> 1.15f
        }
        engine.setSpeechRate(rate)
        pending.incrementAndGet()
        engine.speak(t, TextToSpeech.QUEUE_ADD, null, "u" + System.nanoTime())
    }
}
