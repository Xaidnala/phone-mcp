package online.dtrade.phonemcp

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Checks the GitHub repository for a newer release, downloads its APK and installs it
 * with Android's package installer (the owner confirms on the system screen).
 */
object Updater {
    const val REPO = "Xaidnala/phone-mcp"
    private const val PREFS = "updater"
    private const val AUTO_EVERY_MS = 6 * 60 * 60 * 1000L

    data class Release(
        val tag: String,
        val version: String,
        val notes: String,
        val apkUrl: String,
        val apkSize: Long,
        val published: String,
        val page: String,
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun installedVersion(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
    } catch (_: Exception) { "0" }

    /** Compares dotted versions: 1.0.10 > 1.0.9. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = candidate.trimStart('v', 'V').split('.', '-').map { it.toIntOrNull() ?: 0 }
        val b = current.trimStart('v', 'V').split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Reads the latest release from GitHub. Runs network I/O: call it off the main thread. */
    fun fetchLatest(ctx: Context): Release {
        val req = Request.Builder()
            .url("https://api.github.com/repos/$REPO/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "PhoneMCP/${installedVersion(ctx)}")
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("GitHub answered ${r.code}")
            val j = JSONObject(r.body?.string() ?: "{}")
            val assets = j.optJSONArray("assets")
            var url = ""; var size = 0L
            if (assets != null) for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) { url = a.optString("browser_download_url"); size = a.optLong("size"); break }
            }
            if (url.isEmpty()) throw IllegalStateException("The latest release has no APK")
            val tag = j.optString("tag_name")
            val rel = Release(tag, tag.trimStart('v', 'V'), j.optString("body").take(2000), url, size,
                j.optString("published_at").take(10), j.optString("html_url"))
            prefs(ctx).edit()
                .putLong("checked_at", System.currentTimeMillis())
                .putString("latest_version", rel.version)
                .apply()
            return rel
        }
    }

    fun lastCheckedAt(ctx: Context) = prefs(ctx).getLong("checked_at", 0L)
    fun lastKnownLatest(ctx: Context): String? = prefs(ctx).getString("latest_version", null)
    fun autoCheck(ctx: Context) = prefs(ctx).getBoolean("auto_check", true)
    fun setAutoCheck(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("auto_check", on).apply()
    fun autoCheckDue(ctx: Context) = autoCheck(ctx) && System.currentTimeMillis() - lastCheckedAt(ctx) > AUTO_EVERY_MS

    /** A line for the run recommendations when a newer version is known. */
    fun updateNote(ctx: Context): String? {
        val latest = lastKnownLatest(ctx) ?: return null
        val cur = installedVersion(ctx)
        return if (isNewer(latest, cur)) "A newer Phone MCP is available ($latest, you have $cur). Open the app → App updates → Update now." else null
    }

    /** Downloads the APK into the app's cache, reporting progress 0..100. */
    fun download(ctx: Context, rel: Release, progress: (Int) -> Unit): File {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "PhoneMCP-${rel.version}.apk")
        val req = Request.Builder().url(rel.apkUrl).header("User-Agent", "PhoneMCP/${installedVersion(ctx)}").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("Download failed: HTTP ${r.code}")
            val body = r.body ?: throw IllegalStateException("Empty download")
            val total = body.contentLength().takeIf { it > 0 } ?: rel.apkSize
            body.byteStream().use { input ->
                out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L; var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        done += n
                        val p = if (total > 0) (done * 100 / total).toInt() else 0
                        if (p != last) { last = p; progress(p) }
                    }
                }
            }
        }
        if (out.length() < 100_000) throw IllegalStateException("The downloaded file is too small to be the app")
        return out
    }

    /** True when Android lets this app install updates; otherwise opens the setting for it. */
    fun ensureInstallAllowed(ctx: Context): Boolean {
        if (ctx.packageManager.canRequestPackageInstalls()) return true
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return false
    }

    /** Hands the APK to the package installer. Android then asks the owner to confirm. */
    fun install(ctx: Context, apk: File) {
        // Remember whether the server should come back after the update restarts the app.
        prefs(ctx).edit().putBoolean("restart_server", ServerService.running).apply()
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            apk.inputStream().use { input ->
                session.openWrite("PhoneMCP.apk", 0, apk.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val pi = PendingIntent.getBroadcast(ctx, id, Intent(ctx, UpdateReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            session.commit(pi.intentSender)
        }
        ActivityLog.add("Update handed to the installer")
    }

    fun shouldRestartServer(ctx: Context) = prefs(ctx).getBoolean("restart_server", false)
    fun clearRestart(ctx: Context) = prefs(ctx).edit().putBoolean("restart_server", false).apply()
}

/** Receives the installer's answer: asks the owner to confirm, or reports success or failure. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> ActivityLog.add("Update installed")
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"
                ActivityLog.add("Update failed: $msg")
                Updater.clearRestart(ctx)
                Toast.makeText(ctx, "Update failed: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}

/** After the app was updated, start the server again if it was running before. */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!Updater.shouldRestartServer(ctx)) return
        Updater.clearRestart(ctx)
        try { ServerService.start(ctx) } catch (e: Exception) { ActivityLog.add("Could not restart server: ${e.message}") }
    }
}
