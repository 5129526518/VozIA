package com.tuyo.traductor

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Busca versiones nuevas en las "Releases" del repositorio de GitHub y las instala.
 * El repositorio debe ser público para que la app pueda consultarlo sin clave.
 */
object Updater {
    const val REPO = "5129526518/screen-translate"

    class Info(val code: Long, val tag: String, val notes: String, val url: String)
    class Result(val info: Info?, val error: String? = null)

    fun installedCode(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    /** Bloquea: llamar desde un hilo de fondo. */
    fun check(ctx: Context): Result {
        return try {
            val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
            c.connectTimeout = 15000
            c.readTimeout = 15000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "traductor-app")
            val status = c.responseCode
            if (status == 404) {
                return Result(null, "No encontré versiones publicadas. Revisa que el repositorio sea público y que ya exista una versión.")
            }
            if (status != 200) return Result(null, "GitHub respondió $status.")
            val body = c.inputStream.bufferedReader().use { it.readText() }
            val j = JSONObject(body)
            val tag = j.optString("tag_name")
            val code = tag.removePrefix("v").toLongOrNull() ?: return Result(null, "Versión con formato raro: $tag")
            var found: String? = null
            val assets = j.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk")) {
                        found = a.optString("browser_download_url")
                        break
                    }
                }
            }
            val url = found ?: return Result(null, "La versión $tag no trae el APK.")
            if (code > installedCode(ctx)) Result(Info(code, tag, j.optString("body"), url)) else Result(null, null)
        } catch (e: Exception) {
            Result(null, "No pude consultar GitHub (${e.message}).")
        }
    }

    /** Bloquea: llamar desde un hilo de fondo. */
    fun download(ctx: Context, url: String, progress: (Int) -> Unit): File {
        val out = File(ctx.cacheDir, "update.apk")
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 20000
        c.readTimeout = 30000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "traductor-app")
        if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
        val total = c.contentLengthLong
        var done = 0L
        var last = -1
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
                        if (pct != last) {
                            last = pct
                            progress(pct)
                        }
                    }
                }
            }
        }
        return out
    }

    /** Entrega el APK a Android para instalarlo encima de la versión actual. */
    fun install(ctx: Context, apk: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("app.apk", 0, apk.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val intent = Intent(ctx, InstallReceiver::class.java).setAction("com.tuyo.traductor.INSTALL_RESULT")
            val pending = PendingIntent.getBroadcast(
                ctx, id, intent, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            session.commit(pending.intentSender)
        }
    }
}
