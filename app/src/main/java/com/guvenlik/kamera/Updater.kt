package com.guvenlik.kamera

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * İsteğe bağlı (zorunlu olmayan) otomatik güncelleme.
 * GitHub Releases "latest" sürümünü kontrol eder; daha yeni bir sürüm varsa
 * kullanıcıya sorar. Onaylarsa APK'yı indirip sistem kurulum ekranını açar.
 */
object Updater {
    private const val OWNER = "technostyle400-creator"
    private const val REPO = "guvenlik-kamera"
    private const val API = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"
    private const val RELEASES_PAGE = "https://github.com/$OWNER/$REPO/releases/latest"
    private const val UA = "guvenlik-kamera-updater"
    private val main = Handler(Looper.getMainLooper())

    data class Info(val versionName: String, val build: Long, val apkUrl: String?, val notes: String)

    /** Arka planda kontrol; sonuç ana iş parçacığında döner. null = güncelleme yok/hata. */
    fun check(ctx: Context, onResult: (Info?) -> Unit) {
        Thread {
            val info = try { fetch(ctx) } catch (e: Exception) { Log.w("Updater", "kontrol hata", e); null }
            main.post { onResult(info) }
        }.start()
    }

    private fun fetch(ctx: Context): Info? {
        val conn = (URL(API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", UA)
            connectTimeout = 12000
            readTimeout = 12000
        }
        if (conn.responseCode != 200) { conn.disconnect(); return null }
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()

        val json = JSONObject(body)
        val tag = json.optString("tag_name")            // örn: v2 veya 2
        val latestBuild = tag.filter { it.isDigit() }.toLongOrNull() ?: return null
        val current = currentBuild(ctx)
        if (latestBuild <= current) return null

        // Cihaz mimarisine uygun APK'yı seç
        val assets = json.optJSONArray("assets") ?: JSONArray()
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        var url: String? = null
        var anyApk: String? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            val dl = a.optString("browser_download_url")
            if (!name.endsWith(".apk")) continue
            if (anyApk == null) anyApk = dl
            if (name.contains(abi)) { url = dl; break }
        }
        return Info(
            versionName = tag.ifEmpty { "yeni" },
            build = latestBuild,
            apkUrl = url ?: anyApk,
            notes = json.optString("body").take(300)
        )
    }

    fun currentBuild(ctx: Context): Long = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode
        else @Suppress("DEPRECATION") pi.versionCode.toLong()
    } catch (_: Exception) { 0L }

    fun currentName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (_: Exception) { "?" }

    /** APK'yı indir (ilerleme % olarak) ve kurulum ekranını aç. */
    fun downloadAndInstall(
        ctx: Context, info: Info,
        onProgress: (Int) -> Unit, onError: (String) -> Unit
    ) {
        val url = info.apkUrl
        if (url == null) { openReleasesPage(ctx); return }
        Thread {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", UA)
                    connectTimeout = 15000
                    readTimeout = 30000
                }
                conn.connect()
                val total = conn.contentLength.toLong()
                val outFile = File(ctx.cacheDir, "update.apk")
                conn.inputStream.use { input ->
                    outFile.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        var read: Int; var done = 0L
                        while (input.read(buf).also { read = it } != -1) {
                            out.write(buf, 0, read); done += read
                            if (total > 0) main.post { onProgress(((done * 100) / total).toInt()) }
                        }
                    }
                }
                conn.disconnect()
                main.post { launchInstaller(ctx, outFile, onError) }
            } catch (e: Exception) {
                Log.e("Updater", "indirme hata", e)
                main.post { onError(e.message ?: "indirme başarısız") }
            }
        }.start()
    }

    private fun launchInstaller(ctx: Context, apk: File, onError: (String) -> Unit) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !ctx.packageManager.canRequestPackageInstalls()
            ) {
                // Kullanıcının "bilinmeyen kaynaklara izin ver" ekranını aç
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                onError("Kurulum için 'bu kaynağa izin ver'i açıp tekrar deneyin.")
                return
            }
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        } catch (e: Exception) {
            onError(e.message ?: "kurulum açılamadı")
        }
    }

    fun openReleasesPage(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_PAGE)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {}
    }
}
