package com.tuyo.traductor

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

/** Un bloque de texto de la pantalla ya traducido al español. */
data class Item(val box: Rect, val text: String)

/**
 * Lee el texto de una imagen y lo traduce al español.
 * Con internet usa Google Translate (mejor calidad, detecta el idioma solo).
 * Sin internet, o si el usuario lo apaga, usa los modelos pequeños del teléfono.
 * Estas funciones bloquean: llamarlas siempre desde un hilo de fondo.
 */
object Engine {
    private val translators = HashMap<String, Translator>()
    private val ready = HashSet<String>()
    private val pool = Executors.newFixedThreadPool(6) { r -> Thread(r).also { it.isDaemon = true } }

    /** Resumen de la última traducción de pantalla, para entender por qué no apareció nada. */
    @Volatile
    var lastReport: String = ""

    private val langId by lazy {
        LanguageIdentification.getClient(
            LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.4f).build()
        )
    }

    // Orden importa: si dos lectores ven el mismo texto, gana el primero.
    private val recognizers: List<Pair<String, TextRecognizer>> by lazy {
        listOf(
            "latin" to TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS),
            "ko" to TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()),
            "ja" to TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()),
            "zh" to TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        )
    }

    private fun translatorFor(src: String): Translator = synchronized(translators) {
        translators.getOrPut(src) {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(src)
                    .setTargetLanguage(TranslateLanguage.SPANISH)
                    .build()
            )
        }
    }

    private fun ensureReady(src: String) {
        if (synchronized(ready) { ready.contains(src) }) return
        Tasks.await(translatorFor(src).downloadModelIfNeeded(DownloadConditions.Builder().build()))
        synchronized(ready) { ready.add(src) }
    }

    fun ensureModel(tag: String) {
        val src = TranslateLanguage.fromLanguageTag(tag) ?: return
        ensureReady(src)
    }

    /** Traduce con el modelo del teléfono. Devuelve null si no aplica. */
    fun translate(text: String, tag: String): String? {
        val src = TranslateLanguage.fromLanguageTag(tag) ?: return null
        if (src == TranslateLanguage.SPANISH) return null
        ensureReady(src)
        return Tasks.await(translatorFor(src).translate(text))
    }

    /** Traduce [text] del idioma [tag]: por internet si [online], y si falla con el modelo del teléfono. */
    fun translateAny(text: String, tag: String, online: Boolean): String? {
        if (online) {
            val r = Online.translate(text, tag)
            if (r != null) return r.text
        }
        return translate(text, tag)
    }

    // ---------------------------------------------------------------- pantalla

    private fun scriptOf(s: String): String {
        var han = 0
        var kana = 0
        var hangul = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.HAN -> han++
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> kana++
                Character.UnicodeScript.HANGUL -> hangul++
                else -> {}
            }
            i += Character.charCount(cp)
        }
        return when {
            hangul > 0 -> "ko"
            kana > 0 -> "ja"
            han > 0 -> "zh"
            else -> "latin"
        }
    }

    private fun looksLikeText(s: String): Boolean {
        var letters = 0
        for (ch in s) if (Character.isLetter(ch)) letters++
        return letters >= 2 && letters * 2 >= s.count { !it.isWhitespace() }
    }

    private fun overlap(a: Rect, b: Rect): Float {
        val i = Rect()
        if (!i.setIntersect(a, b)) return 0f
        val inter = i.width().toLong() * i.height()
        val smaller = minOf(a.width().toLong() * a.height(), b.width().toLong() * b.height())
        return if (smaller <= 0L) 0f else inter.toFloat() / smaller
    }

    private class Cand(val box: Rect, val raw: String, val script: String)

    /** True si la captura es (casi) toda negra: pasa cuando la app bloquea las capturas de pantalla. */
    private fun mostlyBlack(bmp: Bitmap): Boolean {
        var dark = 0
        var n = 0
        val sx = maxOf(1, bmp.width / 24)
        val sy = maxOf(1, bmp.height / 40)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val c = bmp.getPixel(x, y)
                if (Color.red(c) < 6 && Color.green(c) < 6 && Color.blue(c) < 6) dark++
                n++
                x += sx
            }
            y += sy
        }
        return n > 0 && dark * 100 / n >= 99
    }

    private fun translateBlock(c: Cand, online: Boolean, es: AtomicInteger): String? {
        val joiner = if (c.script == "ja" || c.script == "zh") "" else " "
        val source = c.raw.lines().joinToString(joiner) { it.trim() }.trim()
        if (online) {
            val r = Online.translate(source, "auto")
            if (r != null) {
                if (r.lang == "es") {
                    es.incrementAndGet()
                    return null
                }
                return if (r.text.trim().equals(source, ignoreCase = true)) null else r.text
            }
        }
        // Sin internet (o falló): modelo del teléfono.
        val lang = if (c.script == "latin") {
            try {
                Tasks.await(langId.identifyLanguage(source))
            } catch (e: Exception) {
                "und"
            }
        } else c.script
        if (lang == "und" || lang == "es" || lang.contains("-Latn")) return null
        val t = try {
            translate(source, lang)
        } catch (e: Exception) {
            null
        } ?: return null
        return if (t.trim().equals(source, ignoreCase = true)) null else t
    }

    fun translateScreen(online: Boolean, bmp: Bitmap): List<Item> {
        if (mostlyBlack(bmp)) {
            lastReport = "La captura salió negra: esta app bloquea las capturas de pantalla."
            return emptyList()
        }
        val img = InputImage.fromBitmap(bmp, 0)
        var nRead = 0
        var nLow = 0
        var nSkip = 0
        val cands = ArrayList<Cand>()

        // Los cuatro lectores trabajan a la vez.
        val tasks = recognizers.map { (name, rec) -> name to rec.process(img) }
        for ((name, t) in tasks) {
            val res = try {
                Tasks.await(t)
            } catch (e: Exception) {
                continue
            }
            for (block in res.textBlocks) {
                val box = block.boundingBox ?: continue
                val raw = block.text.trim()
                if (raw.length < 2) continue
                nRead++
                val sc = scriptOf(raw)
                // Cada lector solo aporta su propio alfabeto.
                if (sc != name) {
                    nSkip++
                    continue
                }
                if (sc == "latin") {
                    if (!looksLikeText(raw)) {
                        nSkip++
                        continue
                    }
                    val confs = block.lines.map { it.confidence }.filter { it > 0f }
                    if (confs.isNotEmpty() && confs.average() < 0.4) {
                        nLow++
                        continue
                    }
                }
                if (cands.any { overlap(it.box, box) > 0.5f }) continue
                cands.add(Cand(box, raw, sc))
            }
        }

        val es = AtomicInteger(0)
        val jobs = ArrayList<Pair<Cand, Future<String?>>>()
        for (c in cands.take(50)) {
            jobs.add(c to pool.submit(Callable { translateBlock(c, online, es) }))
        }
        val out = ArrayList<Item>()
        for ((c, f) in jobs) {
            val t = try {
                f.get()
            } catch (e: Exception) {
                null
            } ?: continue
            out.add(Item(c.box, t))
        }
        lastReport = "(Leí $nRead bloques: $nLow con poca confianza, $nSkip descartados, " +
            "${es.get()} ya en español, ${cands.size} por traducir, ${out.size} traducidos.)"
        return out
    }
}
