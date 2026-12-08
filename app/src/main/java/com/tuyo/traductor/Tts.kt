package com.tuyo.traductor

import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/**
 * Configura la voz del teléfono en español latino.
 * La voz suena por el canal de "alarma" para poder bajar el volumen del video
 * (canal de multimedia) sin bajar también la voz del traductor.
 */
object Tts {
    private val latam = setOf("US", "MX", "419", "CO", "AR", "DO", "PR", "CL", "PE", "VE")

    fun configure(tts: TextToSpeech): Boolean {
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

        val spanish: List<Voice> = try {
            tts.voices?.filter { it.locale.language == "es" } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        // Prefiere voces que funcionan sin internet (más privadas) y de español latino.
        val pool = spanish.filter { !it.isNetworkConnectionRequired }.ifEmpty { spanish }
        val best = pool.sortedWith(
            compareByDescending<Voice> { it.locale.country in latam }.thenByDescending { it.quality }
        ).firstOrNull()
        if (best != null) tts.voice = best
        return true
    }
}
