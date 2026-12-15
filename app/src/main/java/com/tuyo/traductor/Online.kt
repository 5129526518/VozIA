package com.tuyo.traductor

import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Traducción por internet con el servicio público de Google Translate (sin cuenta ni clave).
 * Traduce mucho mejor que los modelos pequeños del teléfono. Solo se envía texto, nunca audio ni imágenes.
 * Estas funciones bloquean: llamarlas desde un hilo de fondo.
 */
object Online {
    class Res(val text: String, val lang: String)

    /** [from] es un código de idioma ("en", "ja"…) o "auto". Devuelve null si falla. */
    fun translate(text: String, from: String): Res? {
        val src = text.trim().take(1500)
        if (src.isEmpty()) return null
        return try {
            val sl = if (from == "zh") "zh-CN" else from
            val q = URLEncoder.encode(src, "UTF-8")
            val url = URL(
                "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=es&dt=t&q=$q"
            )
            val c = url.openConnection() as HttpURLConnection
            c.connectTimeout = 3500
            c.readTimeout = 4500
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (c.responseCode != 200) {
                c.disconnect()
                return null
            }
            val body = c.inputStream.bufferedReader().use { it.readText() }
            c.disconnect()
            val root = JSONArray(body)
            val segs = root.getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until segs.length()) {
                val s = segs.optJSONArray(i) ?: continue
                sb.append(s.optString(0, ""))
            }
            val out = sb.toString().trim()
            if (out.isEmpty()) null else Res(out, root.optString(2, ""))
        } catch (e: Exception) {
            null
        }
    }
}
