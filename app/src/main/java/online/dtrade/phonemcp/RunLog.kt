package online.dtrade.phonemcp

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class RunInfo(
    val id: String,
    val name: String,
    val started: Long,
    val lastAt: Long,
    val actions: Int,
    val errors: Int,
    val screens: Int,
    val summary: String?,
    val stopped: Boolean,
)

/**
 * Persistent log of everything Claude does, grouped into runs.
 * A run starts with the start_run tool, or automatically when a tool is
 * called after 10 minutes of quiet. Each run is a folder:
 *   files/runs/<yyyyMMdd-HHmmss>/meta.json, log.jsonl, img/0001.jpg …
 */
object RunLog {
    private const val GAP_MS = 10 * 60 * 1000L
    private const val KEEP_RUNS = 40
    private val ID_RE = Regex("^\\d{8}-\\d{6}(-\\d+)?$")

    @Volatile private var root: File? = null
    private var current: File? = null
    private var lastAt = 0L
    private var seq = 0
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun init(ctx: Context) {
        if (root == null) root = File(ctx.applicationContext.filesDir, "runs").apply { mkdirs() }
        RunStats.init(ctx)
    }

    /** The folder of a run, or null if it does not exist. */
    fun dir(id: String): File? {
        if (!isValidId(id)) return null
        return File(rootDir(), id).takeIf { it.isDirectory }
    }

    /** Saves a run's statistics in the background (never while holding the log lock). */
    fun saveStatsLater(id: String?) {
        if (id == null) return
        Thread { RunStats.saveRun(id) }.start()
    }

    fun isValidId(id: String) = ID_RE.matches(id)

    private fun rootDir(): File = root ?: throw IllegalStateException("Run log is not ready")

    private fun notifyListeners() = listeners.forEach { try { it() } catch (_: Exception) {} }

    @Synchronized
    fun startRun(name: String?): String {
        saveStatsLater(current?.name) // the previous run has ended
        val base = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        var id = base
        var n = 1
        while (File(rootDir(), id).exists()) id = "$base-${n++}"
        val d = File(rootDir(), id)
        File(d, "img").mkdirs()
        File(d, "meta.json").writeText(
            JSONObject().put("name", name ?: "").put("started", System.currentTimeMillis()).toString()
        )
        current = d
        seq = 0
        lastAt = System.currentTimeMillis()
        prune()
        notifyListeners()
        return id
    }

    @Synchronized
    fun currentRunId(): String? = current?.name

    @Synchronized
    private fun runDir(): File {
        val now = System.currentTimeMillis()
        val c = current
        if (c == null || !c.exists() || now - lastAt > GAP_MS) startRun(null)
        return current!!
    }

    /** True when a run had activity in the last 10 minutes. */
    @Synchronized
    fun hasOpenRun(): Boolean = current != null && System.currentTimeMillis() - lastAt <= GAP_MS

    @Synchronized
    fun record(
        kind: String, tool: String, args: JSONObject?, text: String,
        isError: Boolean, durationMs: Long, jpeg: ByteArray?,
    ) {
        if (root == null) return
        try {
            val d = runDir()
            seq++
            val e = JSONObject()
                .put("n", seq)
                .put("t", System.currentTimeMillis())
                .put("kind", kind)
                .put("tool", tool)
                .put("args", args ?: JSONObject())
                .put("text", text.take(4000))
                .put("error", isError)
                .put("ms", durationMs)
            if (jpeg != null) {
                val rel = String.format(Locale.US, "img/%04d.jpg", seq)
                File(d, rel).writeBytes(jpeg)
                e.put("img", rel)
            }
            File(d, "log.jsonl").appendText(e.toString() + "\n")
            lastAt = System.currentTimeMillis()
        } catch (_: Exception) {
        }
        notifyListeners()
    }

    fun runs(): List<RunInfo> {
        val r = root ?: return emptyList()
        return (r.listFiles() ?: emptyArray())
            .filter { it.isDirectory && isValidId(it.name) }
            .sortedByDescending { it.name }
            .map { info(it.name) }
    }

    fun info(id: String): RunInfo {
        val d = File(rootDir(), id)
        val es = entries(id)
        val meta = try { JSONObject(File(d, "meta.json").readText()) } catch (_: Exception) { JSONObject() }
        val started = meta.optLong("started", d.lastModified())
        return RunInfo(
            id = id,
            name = meta.optString("name"),
            started = started,
            lastAt = es.lastOrNull()?.optLong("t") ?: started,
            actions = es.count { it.optString("kind") == "action" },
            errors = es.count { it.optBoolean("error") || it.optString("kind") == "issue" },
            screens = es.count { it.has("img") },
            summary = es.lastOrNull { it.optString("kind") == "summary" }?.optString("text"),
            stopped = es.any { it.optString("kind") == "stop" && it.optString("tool") == "stopped" },
        )
    }

    fun entries(id: String): List<JSONObject> {
        if (!isValidId(id)) return emptyList()
        val f = File(rootDir(), "$id/log.jsonl")
        if (!f.exists()) return emptyList()
        return f.readLines().mapNotNull { l -> try { JSONObject(l) } catch (_: Exception) { null } }
    }

    fun file(id: String, rel: String): File? {
        if (!isValidId(id) || rel.contains("..")) return null
        val f = File(rootDir(), "$id/$rel")
        return if (f.exists()) f else null
    }

    @Synchronized
    fun delete(id: String) {
        if (!isValidId(id)) return
        File(rootDir(), id).deleteRecursively()
        if (current?.name == id) current = null
        notifyListeners()
    }

    @Synchronized
    fun deleteAll() {
        (rootDir().listFiles() ?: emptyArray()).forEach { it.deleteRecursively() }
        current = null
        notifyListeners()
    }

    private fun prune() {
        (rootDir().listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .sortedByDescending { it.name }
            .drop(KEEP_RUNS)
            .forEach {
                // Keep its numbers in the statistics history before the logs and screenshots go.
                if (!File(it, "stats.json").exists()) RunStats.saveRun(it.name)
                it.deleteRecursively()
            }
    }

    /** Writes the run (log + screenshots) as a zip into the phone's Downloads folder. */
    fun exportToDownloads(ctx: Context, id: String): String {
        if (!isValidId(id)) throw IllegalArgumentException("bad run id")
        val dir = File(rootDir(), id)
        val name = "phone-mcp-run-$id.zip"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create the file in Downloads")
        val os = ctx.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("Could not write to Downloads")
        os.use { out ->
            ZipOutputStream(out).use { zip ->
                dir.walkTopDown().filter { it.isFile }.forEach { f ->
                    zip.putNextEntry(ZipEntry(f.relativeTo(dir).path))
                    f.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
        return "Downloads/$name"
    }
}

/** The owner's Stop switch. While stopped, every phone action is refused. */
object Control {
    @Volatile var stopped = false
        private set
    @Volatile var lastCallAt = 0L
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    const val STOPPED_MSG =
        "STOPPED: the phone owner pressed Stop on the phone. Do not continue the task and do not retry. " +
        "Call log_note with kind=summary describing what was done so far, then end the run and report that it was stopped by the owner."

    /** Claude made a call in the last 90 seconds. */
    fun active(): Boolean = System.currentTimeMillis() - lastCallAt < 90_000

    fun setStopped(v: Boolean) {
        if (stopped == v) return
        stopped = v
        ActivityLog.add(if (v) "■ Stopped by owner" else "▶ Resumed by owner")
        if (RunLog.hasOpenRun()) {
            RunLog.record("stop", if (v) "stopped" else "resumed", null,
                if (v) "Owner pressed Stop" else "Owner pressed Resume", false, 0, null)
            if (v) RunLog.saveStatsLater(RunLog.currentRunId())
        }
        listeners.forEach { try { it() } catch (_: Exception) {} }
    }

    fun toggle() = setStopped(!stopped)
}
