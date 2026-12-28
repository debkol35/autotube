package com.autotube.car

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Tells the phone app when a newer AutoTube is on GitHub (asks at most about once a day; sends
 * nothing but the request itself). Installing stays the user's choice: the app only offers the
 * download link.
 */
object Updates {
    const val PAGE = "https://github.com/debkol35/autotube/releases/latest"
    const val APK = "https://github.com/debkol35/autotube/releases/latest/download/AutoTube.apk"
    private const val API = "https://api.github.com/repos/debkol35/autotube/releases/latest"
    private const val EVERY_MS = 20L * 3600 * 1000
    private const val TAG = "Updates"

    fun current(ctx: Context): String =
        try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0" } catch (e: Exception) { "0" }

    /** The newer version on GitHub, if the last check found one (and it is still newer than this app). */
    fun available(ctx: Context): String? =
        Prefs(ctx).latestVersion?.takeIf { isNewer(it, current(ctx)) }

    /**
     * Checks GitHub in the background (unless checked recently), then calls [done] on the main
     * thread: true if GitHub answered, false if it couldn't be asked (no internet).
     */
    fun check(ctx: Context, force: Boolean = false, done: (Boolean) -> Unit = {}) {
        val prefs = Prefs(ctx)
        if (!force && System.currentTimeMillis() - prefs.updateChecked < EVERY_MS) return
        val app = ctx.applicationContext
        Thread {
            var ok = false
            try {
                val c = URL(API).openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.setRequestProperty("User-Agent", "AutoTube-Android")
                val body = c.inputStream.bufferedReader().use { it.readText() }
                c.disconnect()
                val tag = JSONObject(body).optString("tag_name").removePrefix("v").trim()
                prefs.updateChecked = System.currentTimeMillis()
                prefs.latestVersion = tag.takeIf { it.isNotEmpty() && isNewer(it, current(app)) }
                ok = tag.isNotEmpty()
            } catch (e: Exception) {
                Log.d(TAG, "check: $e")
            }
            Handler(Looper.getMainLooper()).post { done(ok) }
        }.start()
    }

    /** "2.10" > "2.9"; non-numeric parts count as 0. */
    fun isNewer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }
}
