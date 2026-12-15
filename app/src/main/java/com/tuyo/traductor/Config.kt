package com.tuyo.traductor

import android.content.Context

/** Ajustes que el usuario cambia desde la pantalla principal. */
object Config {
    /** Idiomas de los videos: código y nombre. */
    val LANGS = listOf(
        "en" to "Inglés",
        "ru" to "Ruso",
        "zh" to "Chino",
        "ko" to "Coreano",
        "ja" to "Japonés",
        "it" to "Italiano"
    )

    private fun p(ctx: Context) = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    /** Volumen (en %) al que queda el audio original mientras el doblaje está activo. */
    fun duck(ctx: Context): Int = p(ctx).getInt("duck", 20)

    fun setDuck(ctx: Context, v: Int) {
        p(ctx).edit().putInt("duck", v).apply()
    }

    /** 0 = rápido, 1 = equilibrado, 2 = preciso. */
    fun latency(ctx: Context): Int = p(ctx).getInt("latency", 1).coerceIn(0, 2)

    fun setLatency(ctx: Context, v: Int) {
        p(ctx).edit().putInt("latency", v).apply()
    }

    /** Idioma que se habla en los videos. */
    fun lang(ctx: Context): String {
        val l = p(ctx).getString("lang", "en") ?: "en"
        return if (LANGS.any { it.first == l }) l else "en"
    }

    fun setLang(ctx: Context, v: String) {
        p(ctx).edit().putString("lang", v).apply()
    }

    fun langName(ctx: Context): String = LANGS.firstOrNull { it.first == lang(ctx) }?.second ?: "Inglés"

    /** Si es true, el texto se traduce con Google Translate por internet (mejor calidad). */
    fun online(ctx: Context): Boolean = p(ctx).getBoolean("online", true)

    fun setOnline(ctx: Context, v: Boolean) {
        p(ctx).edit().putBoolean("online", v).apply()
    }

    /** Tono de la voz, en % (80 a 120). */
    fun pitch(ctx: Context): Int = p(ctx).getInt("pitch", 100).coerceIn(80, 120)

    fun setPitch(ctx: Context, v: Int) {
        p(ctx).edit().putInt("pitch", v).apply()
    }

    /** Nombre de la voz elegida; vacío = automática. */
    fun voice(ctx: Context): String = p(ctx).getString("voice", "") ?: ""

    fun setVoice(ctx: Context, v: String) {
        p(ctx).edit().putString("voice", v).apply()
    }
}
