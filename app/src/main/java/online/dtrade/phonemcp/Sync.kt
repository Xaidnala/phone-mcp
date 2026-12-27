package online.dtrade.phonemcp

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Copies this phone's activity and run logs to the relay, under the signed-in account,
 * so every phone signed in to the same account can see them (Activity and Logs tabs).
 * Runs every 20 seconds while the server is on in "my server" mode.
 */
object Sync {
    private const val EVERY_S = 20L
    private const val RECENT_RUNS = 8
    private const val RECENT_MS = 3 * 24 * 3600_000L

    private val exec = Executors.newSingleThreadScheduledExecutor()
    private var task: ScheduledFuture<*>? = null
    private val http = OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build()
    private val JSON = "application/json".toMediaType()
    private val JPEG = "image/jpeg".toMediaType()

    @Volatile var lastOk = 0L
        private set
    @Volatile var lastError: String? = null
        private set

    @Synchronized
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        task?.cancel(false)
        task = exec.scheduleWithFixedDelay({ try { once(app) } catch (e: Exception) { lastError = e.message } },
            3, EVERY_S, TimeUnit.SECONDS)
    }

    @Synchronized
    fun stop() {
        task?.cancel(false)
        task = null
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("sync", Context.MODE_PRIVATE)

    /** Remembered upload progress is per account (key), so switching users starts fresh. */
    private fun scope(ctx: Context) = AppSettings.activeKey(ctx).hashCode().toString()

    private fun once(ctx: Context) {
        if (!AppSettings.relayMode(ctx)) return
        val base = AppSettings.relayUrl(ctx).trimEnd('/')
        val key = AppSettings.activeKey(ctx)
        val device = AppSettings.deviceName(ctx)
        val p = prefs(ctx)
        val sc = scope(ctx)

        // 1) activity lines
        val lastT = p.getLong("act_$sc", 0L)
        val lines = ActivityLog.since(lastT)
        if (lines.isNotEmpty()) {
            val arr = JSONArray()
            lines.forEach { arr.put(JSONObject().put("t", it.t).put("text", it.text)) }
            post(base, key, "/api/sync/activity", JSONObject().put("device", device).put("lines", arr))
            p.edit().putLong("act_$sc", lines.last().t).apply()
        }

        // 2) recent runs that changed since the last upload
        RunLog.init(ctx)
        val done = try { JSONObject(p.getString("runs_$sc", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        val now = System.currentTimeMillis()
        for (info in RunLog.runs().take(RECENT_RUNS)) {
            if (now - info.lastAt > RECENT_MS) continue
            val entries = RunLog.entries(info.id)
            if (done.optInt(info.id, -1) == entries.size) continue
            val meta = JSONObject()
                .put("name", info.name).put("started", info.started).put("lastAt", info.lastAt)
                .put("actions", info.actions).put("errors", info.errors).put("screens", info.screens)
                .put("summary", info.summary ?: "").put("stopped", info.stopped)
            val arr = JSONArray(); entries.forEach { arr.put(it) }
            val resp = post(base, key, "/api/sync/run",
                JSONObject().put("device", device).put("id", info.id).put("meta", meta).put("entries", arr))
            val have = HashSet<String>()
            resp.optJSONArray("have_imgs")?.let { for (i in 0 until it.length()) have.add(it.getString(i)) }
            val dev = safeName(device)
            for (e in entries) {
                val rel = e.optString("img").takeIf { it.isNotEmpty() } ?: continue
                val name = rel.substringAfterLast('/')
                if (name in have) continue
                val f = RunLog.file(info.id, rel) ?: continue
                if (f.length() > 1_400_000) continue
                put(base, key, "/api/sync/img/$dev/${info.id}/$name", f.readBytes())
            }
            done.put(info.id, entries.size)
        }
        p.edit().putString("runs_$sc", done.toString()).apply()
        lastOk = System.currentTimeMillis()
        lastError = null
    }

    private fun safeName(s: String) = s.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifEmpty { "x" }

    private fun post(base: String, key: String, path: String, body: JSONObject): JSONObject {
        val req = Request.Builder().url(base + path).header("X-Key", key)
            .post(body.toString().toRequestBody(JSON)).build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("$path: HTTP ${r.code}")
            return try { JSONObject(r.body?.string() ?: "{}") } catch (_: Exception) { JSONObject() }
        }
    }

    private fun put(base: String, key: String, path: String, bytes: ByteArray) {
        val req = Request.Builder().url(base + path).header("X-Key", key).put(bytes.toRequestBody(JPEG)).build()
        http.newCall(req).execute().use { r -> if (!r.isSuccessful) throw IllegalStateException("$path: HTTP ${r.code}") }
    }

    /** Who is running this account on the relay right now: (online, device). */
    fun accountStatus(ctx: Context): Pair<Boolean, String> {
        val base = AppSettings.relayUrl(ctx).trimEnd('/')
        val req = Request.Builder().url("$base/api/sync/status").header("X-Key", AppSettings.activeKey(ctx)).build()
        OkHttpClient.Builder().callTimeout(8, TimeUnit.SECONDS).build().newCall(req).execute().use { r ->
            if (!r.isSuccessful) return false to ""
            val j = JSONObject(r.body?.string() ?: "{}")
            return j.optBoolean("online") to j.optString("device")
        }
    }
}
