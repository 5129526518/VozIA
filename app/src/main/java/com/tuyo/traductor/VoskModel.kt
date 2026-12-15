package com.tuyo.traductor

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/** Descarga y guarda los modelos de reconocimiento de voz (uno por idioma, una sola vez). */
object VoskModel {
    private const val BASE = "https://alphacephei.com/vosk/models/"

    // Para inglés se intenta primero el modelo grande (más preciso) y, si falla, el pequeño.
    private val URLS = mapOf(
        "en" to listOf("vosk-model-en-us-0.22-lgraph.zip", "vosk-model-small-en-us-0.15.zip"),
        "ru" to listOf("vosk-model-small-ru-0.22.zip"),
        "zh" to listOf("vosk-model-small-cn-0.22.zip"),
        "ko" to listOf("vosk-model-small-ko-0.22.zip"),
        "ja" to listOf("vosk-model-small-ja-0.22.zip"),
        "it" to listOf("vosk-model-small-it-0.22.zip")
    )

    fun dir(ctx: Context, lang: String): File? {
        val d = File(ctx.filesDir, "vosk-$lang")
        return if (File(d, "am").exists() || File(d, "conf").exists()) d else null
    }

    /**
     * Devuelve true si el modelo quedó listo. Bloquea: usar en un hilo de fondo.
     * [progress] recibe un mensaje y el porcentaje (0 a 100, o -1 si no se sabe).
     */
    fun download(ctx: Context, lang: String, progress: (String, Int) -> Unit): Boolean {
        if (dir(ctx, lang) != null) return true
        val nombre = Config.LANGS.firstOrNull { it.first == lang }?.second ?: lang
        for (file in URLS[lang] ?: return false) {
            try {
                progress("Descargando voz en $nombre…", 0)
                val zip = File(ctx.cacheDir, "vosk.zip")
                fetch(BASE + file, zip, nombre, progress)
                progress("Instalando voz en $nombre…", -1)
                val tmp = File(ctx.filesDir, "vosk-$lang.tmp")
                tmp.deleteRecursively()
                unzip(zip, tmp)
                zip.delete()
                val target = File(ctx.filesDir, "vosk-$lang")
                target.deleteRecursively()
                if (tmp.renameTo(target) && dir(ctx, lang) != null) return true
            } catch (e: Exception) {
                progress("Falló una descarga (${e.message}). Pruebo con otra…", -1)
            }
        }
        return false
    }

    private fun fetch(url: String, out: File, nombre: String, progress: (String, Int) -> Unit) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20000
        c.readTimeout = 30000
        c.instanceFollowRedirects = true
        c.connect()
        if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
        val total = c.contentLengthLong
        var done = 0L
        var lastShown = -1
        c.inputStream.use { input ->
            FileOutputStream(out).use { fos ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    fos.write(buf, 0, n)
                    done += n
                    if (total > 0) {
                        val pct = (done * 100 / total).toInt()
                        if (pct != lastShown) {
                            lastShown = pct
                            progress("Descargando voz en $nombre… $pct%", pct)
                        }
                    }
                }
            }
        }
    }

    private fun unzip(zip: File, dest: File) {
        dest.mkdirs()
        val root = dest.canonicalPath + File.separator
        ZipInputStream(zip.inputStream().buffered()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                // quita la carpeta raíz del zip
                val name = e.name.substringAfter('/', "")
                if (name.isEmpty()) continue
                val f = File(dest, name)
                if (!f.canonicalPath.startsWith(root)) continue
                if (e.isDirectory) {
                    f.mkdirs()
                } else {
                    f.parentFile?.mkdirs()
                    FileOutputStream(f).use { zis.copyTo(it) }
                }
            }
        }
    }
}
