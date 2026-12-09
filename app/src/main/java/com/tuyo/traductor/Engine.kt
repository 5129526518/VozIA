package com.tuyo.traductor

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.Task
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

/** Un bloque de texto de la pantalla ya traducido al español. */
data class Item(val box: Rect, val text: String)

/**
 * Lee el texto de una imagen, detecta el idioma y lo traduce al español.
 * Todo corre dentro del teléfono. Solo se descargan los modelos de idioma, una vez.
 * Estas funciones bloquean: llamarlas siempre desde un hilo de fondo.
 */
object Engine {
    private val translators = HashMap<String, Translator>()
    private val ready = HashSet<String>()

    /** Resumen de la última traducción de pantalla, para entender por qué no apareció nada. */
    @Volatile
    var lastReport: String = ""

    private val langId by lazy {
        LanguageIdentification.getClient(
            LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.5f).build()
        )
    }

    private val recognizers: List<Pair<String, TextRecognizer>> by lazy {
        listOf(
            "latin" to TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS),
            "zh" to TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()),
            "ja" to TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()),
            "ko" to TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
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

    /** Traduce [text] del idioma [tag] (por ejemplo "en") al español. Devuelve null si no aplica. */
    fun translate(text: String, tag: String): String? {
        val src = TranslateLanguage.fromLanguageTag(tag) ?: return null
        if (src == TranslateLanguage.SPANISH) return null
        ensureReady(src)
        return Tasks.await(translatorFor(src).translate(text))
    }

    private fun valid(script: String, lang: String): Boolean = when (script) {
        "zh" -> lang == "zh"
        "ja" -> lang == "ja"
        "ko" -> lang == "ko"
        else -> lang != "zh" && lang != "ja" && lang != "ko"
    }

    private fun overlap(a: Rect, b: Rect): Float {
        val i = Rect()
        if (!i.setIntersect(a, b)) return 0f
        val inter = i.width().toLong() * i.height()
        val smaller = minOf(a.width().toLong() * a.height(), b.width().toLong() * b.height())
        return if (smaller <= 0L) 0f else inter.toFloat() / smaller
    }

    private class Cand(val box: Rect, val text: String, val lang: String)
    private class Job(val box: Rect, val source: String, val task: Task<String>)

    // Contadores de la última lectura: leídos, poca confianza, idioma no claro, ya en español.
    private var nRead = 0
    private var nLow = 0
    private var nUnd = 0
    private var nEs = 0

    /** Lee un reconocedor y agrega los bloques válidos. Devuelve cuántos bloques con idioma claro vio. */
    private fun collect(script: String, rec: TextRecognizer, img: InputImage, cands: MutableList<Cand>): Int {
        val res = try {
            Tasks.await(rec.process(img))
        } catch (e: Exception) {
            return 0
        }
        var seen = 0
        for (block in res.textBlocks) {
            val box = block.boundingBox ?: continue
            val raw = block.text.trim()
            if (raw.length < 2) continue
            nRead++
            // Descarta texto mal leído, pero ignora las confianzas en cero (el lector no las informa).
            val confs = block.lines.map { it.confidence }.filter { it > 0f }
            if (confs.isNotEmpty() && confs.average() < 0.5) {
                nLow++
                continue
            }
            val lang = try {
                Tasks.await(langId.identifyLanguage(raw))
            } catch (e: Exception) {
                continue
            }
            if (lang == "und" || lang.contains("-Latn")) {
                nUnd++
                continue
            }
            if (!valid(script, lang)) continue
            seen++
            if (lang == "es") {
                nEs++
                continue
            }
            if (cands.any { overlap(it.box, box) > 0.5f }) continue
            cands.add(Cand(box, raw, lang))
        }
        return seen
    }

    fun translateScreen(bmp: Bitmap): List<Item> {
        nRead = 0
        nLow = 0
        nUnd = 0
        nEs = 0
        val img = InputImage.fromBitmap(bmp, 0)
        val cands = ArrayList<Cand>()

        // Primero solo el lector de alfabeto latino (rápido). Los de chino, japonés y coreano
        // solo se usan si el latino no encontró ningún texto con idioma claro.
        var seen = collect(recognizers[0].first, recognizers[0].second, img, cands)
        if (seen == 0) {
            for (i in 1 until recognizers.size) {
                seen += collect(recognizers[i].first, recognizers[i].second, img, cands)
            }
        }

        // Traduce todos los bloques en paralelo.
        val jobs = ArrayList<Job>()
        for (c in cands.take(60)) {
            val src = TranslateLanguage.fromLanguageTag(c.lang) ?: continue
            if (src == TranslateLanguage.SPANISH) continue
            try {
                ensureReady(src)
            } catch (e: Exception) {
                continue
            }
            val joiner = if (c.lang == "ja" || c.lang == "zh") "" else " "
            val source = c.text.lines().joinToString(joiner) { it.trim() }
            jobs.add(Job(c.box, source, translatorFor(src).translate(source)))
        }

        val out = ArrayList<Item>()
        for (j in jobs) {
            val t = try {
                Tasks.await(j.task)
            } catch (e: Exception) {
                null
            } ?: continue
            // Si la traducción es igual al original (nombres, marcas), no hace falta taparlo.
            if (t.trim().equals(j.source.trim(), ignoreCase = true)) continue
            out.add(Item(j.box, t))
        }
        lastReport = "(Leí $nRead bloques: $nLow con poca confianza, $nUnd sin idioma claro, " +
            "$nEs ya en español, ${cands.size} por traducir, ${out.size} traducidos.)"
        return out
    }
}
