package com.tuyo.traductor

import android.graphics.Bitmap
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

/** Un bloque de texto de la pantalla ya traducido al español. */
data class Item(val box: Rect, val text: String)

/**
 * Lee el texto de una imagen, detecta el idioma y lo traduce al español.
 * Todo corre dentro del teléfono. Solo se descargan los modelos de idioma, una vez.
 * Estas funciones bloquean: llamarlas siempre desde un hilo de fondo.
 */
object Engine {
    private val translators = HashMap<String, Translator>()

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

    fun ensureModel(tag: String) {
        val src = TranslateLanguage.fromLanguageTag(tag) ?: return
        Tasks.await(translatorFor(src).downloadModelIfNeeded(DownloadConditions.Builder().build()))
    }

    /** Traduce [text] del idioma [tag] (por ejemplo "en") al español. Devuelve null si no aplica. */
    fun translate(text: String, tag: String): String? {
        val src = TranslateLanguage.fromLanguageTag(tag) ?: return null
        if (src == TranslateLanguage.SPANISH) return null
        val tr = translatorFor(src)
        Tasks.await(tr.downloadModelIfNeeded(DownloadConditions.Builder().build()))
        return Tasks.await(tr.translate(text))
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

    fun translateScreen(bmp: Bitmap): List<Item> {
        val img = InputImage.fromBitmap(bmp, 0)
        val cands = ArrayList<Cand>()

        for ((script, rec) in recognizers) {
            val res = try {
                Tasks.await(rec.process(img))
            } catch (e: Exception) {
                null
            } ?: continue

            for (block in res.textBlocks) {
                val box = block.boundingBox ?: continue
                val raw = block.text.trim()
                if (raw.length < 2) continue
                val lang = try {
                    Tasks.await(langId.identifyLanguage(raw))
                } catch (e: Exception) {
                    null
                } ?: continue
                if (lang == "und" || lang.contains("-Latn") || lang == "es") continue
                if (!valid(script, lang)) continue
                if (cands.any { overlap(it.box, box) > 0.5f }) continue
                cands.add(Cand(box, raw, lang))
            }
        }

        val out = ArrayList<Item>()
        for (c in cands.take(60)) {
            val joiner = if (c.lang == "ja" || c.lang == "zh") "" else " "
            val src = c.text.lines().joinToString(joiner) { it.trim() }
            val t = try {
                translate(src, c.lang)
            } catch (e: Exception) {
                null
            } ?: continue
            out.add(Item(c.box, t))
        }
        return out
    }
}
