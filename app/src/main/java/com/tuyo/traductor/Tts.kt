package com.tuyo.traductor

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/**
 * Configura la voz del teléfono en español.
 * La voz suena por el canal de "alarma" para poder bajar el volumen del video
 * (canal de multimedia) sin bajar también la voz del traductor.
 */
object Tts {
    private val latam = setOf("US", "MX", "419", "CO", "AR", "DO", "PR", "CL", "PE", "VE")

    /** Todas las voces en español que tiene el teléfono. */
    fun spanishVoices(tts: TextToSpeech): List<Voice> = try {
        (tts.voices ?: emptySet<Voice>()).filter { it.locale.language == "es" }.sortedBy { it.name }
    } catch (e: Exception) {
        emptyList()
    }

    fun configure(tts: TextToSpeech, ctx: Context): Boolean {
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        var ok = false
        for (loc in listOf(Locale("es", "US"), Locale("es", "MX"), Locale("es", "ES"), Locale("es"))) {
            val r = tts.setLanguage(loc)
            if (r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED) {
                ok = true
                break
            }
        }
        if (!ok) return false

        val spanish = spanishVoices(tts)
        val chosen = Config.voice(ctx)
        var best: Voice? = if (chosen.isNotEmpty()) spanish.firstOrNull { it.name == chosen } else null
        if (best == null) {
            // Automática: la de mejor calidad. Las voces "en línea" suenan mejor, pero necesitan internet.
            val pool = if (Config.online(ctx)) spanish else spanish.filter { !it.isNetworkConnectionRequired }
            best = pool.ifEmpty { spanish }.sortedWith(
                compareByDescending<Voice> { it.quality }.thenByDescending { it.locale.country in latam }
            ).firstOrNull()
        }
        if (best != null) tts.voice = best
        tts.setPitch(Config.pitch(ctx) / 100f)
        return true
    }
}
