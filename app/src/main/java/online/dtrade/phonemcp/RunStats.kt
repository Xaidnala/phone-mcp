package online.dtrade.phonemcp

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Detailed statistics for every run.
 *
 * When a run ends (Claude logs its summary, the owner presses Stop, or the next run starts)
 * its numbers are written to runs/<id>/stats.json and to a long-lived history
 * (files/stats/history.json). The history is kept even after old runs and screenshots
 * are pruned, so the all-time statistics stay complete.
 */
object RunStats {
    private const val HISTORY_MAX = 2000
    @Volatile private var dir: File? = null
    @Volatile private var appCtx: Context? = null
    private const val CHANNEL = "runs"

    fun init(ctx: Context) {
        if (appCtx == null) appCtx = ctx.applicationContext
        if (dir == null) dir = File(ctx.applicationContext.filesDir, "stats").apply { mkdirs() }
    }

    private fun historyFile(): File? = dir?.let { File(it, "history.json") }

    // ---------- one run ----------

    /** Computes the statistics of one run from its log. */
    fun compute(id: String): JSONObject {
        val info = RunLog.info(id)
        val es = RunLog.entries(id)
        val actions = es.filter { it.optString("kind") == "action" }
        val duration = (info.lastAt - info.started).coerceAtLeast(0L)

        val perTool = JSONObject()
        for ((tool, list) in actions.groupBy { it.optString("tool") }) {
            val ms = list.map { it.optLong("ms") }
            perTool.put(tool, JSONObject()
                .put("count", list.size)
                .put("errors", list.count { it.optBoolean("error") })
                .put("total_ms", ms.sum())
                .put("avg_ms", if (ms.isEmpty()) 0 else ms.sum() / ms.size)
                .put("max_ms", ms.maxOrNull() ?: 0L))
        }

        val waitMs = actions.filter { it.optString("tool") == "wait" }
            .sumOf { it.optJSONObject("args")?.optLong("ms", 0L) ?: 0L }
        val busyMs = actions.sumOf { it.optLong("ms") }
        var longestGap = 0L
        for (i in 1 until es.size) longestGap = maxOf(longestGap, es[i].optLong("t") - es[i - 1].optLong("t"))

        val actionErrors = actions.count { it.optBoolean("error") }
        val stoppedRefusals = actions.count { it.optBoolean("error") && it.optString("text").startsWith("STOPPED") }
        val kinds = es.groupingBy { it.optString("kind") }.eachCount()
        val ended = when {
            info.stopped -> "stopped by owner"
            info.summary != null -> "completed"
            id == RunLog.currentRunId() && System.currentTimeMillis() - info.lastAt < 10 * 60 * 1000L -> "running"
            else -> "ended without summary"
        }
        val minutes = duration / 60000.0

        return JSONObject()
            .put("id", id)
            .put("name", info.name)
            .put("started", info.started)
            .put("ended_at", info.lastAt)
            .put("duration_ms", duration)
            .put("outcome", ended)
            .put("actions", actions.size)
            .put("action_errors", actionErrors)
            .put("error_rate", if (actions.isEmpty()) 0.0 else actionErrors.toDouble() / actions.size)
            .put("stop_refusals", stoppedRefusals)
            .put("screenshots", info.screens)
            .put("issues", kinds["issue"] ?: 0)
            .put("improvements", kinds["improvement"] ?: 0)
            .put("notes", kinds["note"] ?: 0)
            .put("has_summary", info.summary != null)
            .put("actions_per_min", if (minutes < 0.05) 0.0 else actions.size / minutes)
            .put("busy_ms", busyMs)
            .put("wait_ms", waitMs)
            .put("longest_gap_ms", longestGap)
            .put("taps", actions.count { it.optString("tool") in setOf("tap", "double_tap", "long_press") })
            .put("swipes", actions.count { it.optString("tool") == "swipe" })
            .put("per_tool", perTool)
            .put("last_errors", JSONArray(actions.filter { it.optBoolean("error") }.takeLast(5)
                .map { "#${it.optInt("n")} ${it.optString("tool")}: ${it.optString("text").take(160)}" }))
            .put("summary", info.summary?.take(1000) ?: JSONObject.NULL)
            .put("computed_at", System.currentTimeMillis())
    }

    /** Saves the run's statistics into its folder and into the history. Safe to call more than once. */
    @Synchronized
    fun saveRun(id: String) {
        if (!RunLog.isValidId(id)) return
        try {
            val entries = RunLog.entries(id)
            if (entries.isEmpty()) return
            val s = compute(id)
            val h = history()
            val before = h.optJSONObject(id)
            val previous = h.keys().asSequence().filter { it < id }.sortedDescending()
                .mapNotNull { h.optJSONObject(it) }.filter { it.optString("name") == s.optString("name") }.take(20).toList()
            val recs = Advisor.recommend(s, entries, previous, appCtx?.let { Updater.updateNote(it) })
            s.put("recommendations", JSONArray(recs))
            val finished = s.optString("outcome") != "running"
            val notify = finished && before?.optBoolean("notified") != true
            s.put("notified", before?.optBoolean("notified") == true || notify)
            RunLog.dir(id)?.let { File(it, "stats.json").writeText(s.toString(2)) }
            h.put(id, JSONObject(s.toString()).apply {
                remove("last_errors"); remove("summary")
                put("recommendations", JSONArray(recs.take(5).map { it.take(200) }))
            })
            if (h.length() > HISTORY_MAX) {
                val keys = h.keys().asSequence().toList().sorted()
                keys.take(h.length() - HISTORY_MAX).forEach { h.remove(it) }
            }
            historyFile()?.writeText(h.toString())
            if (notify) notifyRun(s, recs)
        } catch (e: Exception) {
            ActivityLog.add("Stats error: ${e.message}")
        }
    }

    /** Phone notification with the run's result and recommended improvements. */
    private fun notifyRun(s: JSONObject, recs: List<String>) {
        val ctx = appCtx ?: return
        try {
            val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, "Run reports",
                    android.app.NotificationManager.IMPORTANCE_DEFAULT))
            }
            val id = s.optString("id")
            val open = android.app.PendingIntent.getActivity(ctx, id.hashCode(),
                android.content.Intent(ctx, RunActivity::class.java).putExtra("id", id)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
            val title = (s.optString("name").ifEmpty { "Claude run" }) + " — " + s.optString("outcome")
            val head = "${dur(s.optLong("duration_ms"))} · ${s.optInt("actions")} actions · ${s.optInt("action_errors")} errors"
            val body = head + "\n\nRecommended:\n" + recs.take(6).joinToString("\n") { "• $it" }
            nm.notify(id.hashCode(), android.app.Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(recs.firstOrNull() ?: head)
                .setStyle(android.app.Notification.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build())
        } catch (e: Exception) {
            ActivityLog.add("Report notification failed: ${e.message}")
        }
    }

    /** Saved recommendations of a run (from its stats.json or the history). */
    fun recommendations(id: String): List<String> {
        val f = RunLog.dir(id)?.let { File(it, "stats.json") }
        val j = try { f?.takeIf { it.exists() }?.let { JSONObject(it.readText()) } } catch (_: Exception) { null }
            ?: history().optJSONObject(id) ?: return emptyList()
        val a = j.optJSONArray("recommendations") ?: return emptyList()
        return (0 until a.length()).map { a.optString(it) }
    }

    private fun history(): JSONObject = try {
        historyFile()?.takeIf { it.exists() }?.let { JSONObject(it.readText()) } ?: JSONObject()
    } catch (_: Exception) { JSONObject() }

    /** Every run with statistics, newest first: the saved history plus any run not saved yet. */
    fun allRuns(): List<JSONObject> {
        val h = history()
        val map = LinkedHashMap<String, JSONObject>()
        h.keys().forEach { k -> h.optJSONObject(k)?.let { map[k] = it } }
        val current = RunLog.currentRunId()
        for (r in RunLog.runs()) {
            if (r.id == current || !map.containsKey(r.id)) map[r.id] = compute(r.id)
        }
        return map.values.sortedByDescending { it.optString("id") }
    }

    // ---------- all runs ----------

    /** Totals over all runs started in the last [days] days (0 = all time). */
    fun aggregate(days: Int = 0): JSONObject {
        val since = if (days <= 0) 0L else System.currentTimeMillis() - days * 86_400_000L
        return aggregateRuns(allRuns().filter { it.optLong("started") >= since }, days)
    }

    /** Totals over the given runs. */
    fun aggregateRuns(runs: List<JSONObject>, days: Int): JSONObject {
        val n = runs.size
        val actions = runs.sumOf { it.optInt("actions") }
        val errors = runs.sumOf { it.optInt("action_errors") }
        val dur = runs.sumOf { it.optLong("duration_ms") }

        val tools = JSONObject()
        for (r in runs) {
            val pt = r.optJSONObject("per_tool") ?: continue
            for (k in pt.keys()) {
                val src = pt.getJSONObject(k)
                val dst = tools.optJSONObject(k) ?: JSONObject().put("count", 0).put("errors", 0).put("total_ms", 0L)
                dst.put("count", dst.optInt("count") + src.optInt("count"))
                dst.put("errors", dst.optInt("errors") + src.optInt("errors"))
                dst.put("total_ms", dst.optLong("total_ms") + src.optLong("total_ms"))
                tools.put(k, dst)
            }
        }

        val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val perDay = JSONArray()
        runs.groupBy { dayFmt.format(Date(it.optLong("started"))) }.toSortedMap().forEach { (d, list) ->
            perDay.put(JSONObject().put("day", d).put("runs", list.size)
                .put("actions", list.sumOf { it.optInt("actions") })
                .put("errors", list.sumOf { it.optInt("action_errors") })
                .put("minutes", list.sumOf { it.optLong("duration_ms") } / 60000.0))
        }

        val perTask = JSONArray()
        runs.groupBy { it.optString("name").ifEmpty { "(unnamed)" } }.forEach { (name, list) ->
            perTask.put(JSONObject().put("name", name).put("runs", list.size)
                .put("completed", list.count { it.optString("outcome") == "completed" })
                .put("avg_minutes", list.sumOf { it.optLong("duration_ms") } / 60000.0 / list.size)
                .put("avg_actions", list.sumOf { it.optInt("actions") }.toDouble() / list.size)
                .put("errors", list.sumOf { it.optInt("action_errors") })
                .put("last", list.maxOf { it.optLong("started") }))
        }

        return JSONObject()
            .put("days", days)
            .put("runs", n)
            .put("completed", runs.count { it.optString("outcome") == "completed" })
            .put("stopped", runs.count { it.optString("outcome") == "stopped by owner" })
            .put("no_summary", runs.count { it.optString("outcome") == "ended without summary" })
            .put("actions", actions)
            .put("action_errors", errors)
            .put("error_rate", if (actions == 0) 0.0 else errors.toDouble() / actions)
            .put("screenshots", runs.sumOf { it.optInt("screenshots") })
            .put("issues", runs.sumOf { it.optInt("issues") })
            .put("improvements", runs.sumOf { it.optInt("improvements") })
            .put("total_ms", dur)
            .put("avg_ms", if (n == 0) 0L else dur / n)
            .put("avg_actions", if (n == 0) 0.0 else actions.toDouble() / n)
            .put("longest_ms", runs.maxOfOrNull { it.optLong("duration_ms") } ?: 0L)
            .put("first", runs.minOfOrNull { it.optLong("started") } ?: 0L)
            .put("last", runs.maxOfOrNull { it.optLong("started") } ?: 0L)
            .put("per_tool", tools)
            .put("per_day", perDay)
            .put("per_task", perTask)
    }

    // ---------- text ----------

    fun dur(ms: Long): String {
        val s = ms / 1000
        return when {
            s >= 3600 -> "${s / 3600}h ${s % 3600 / 60}m"
            s >= 60 -> "${s / 60}m ${s % 60}s"
            else -> "${s}s"
        }
    }

    private fun pct(d: Double) = String.format(Locale.US, "%.1f%%", d * 100)
    private fun f1(d: Double) = String.format(Locale.US, "%.1f", d)

    /** Readable statistics of one run. */
    fun runText(s: JSONObject): String {
        val sb = StringBuilder()
        sb.append("Run ${s.optString("id")}").append(s.optString("name").let { if (it.isNotEmpty()) " \"$it\"" else "" })
            .append(" — ${s.optString("outcome")}\n")
        sb.append("Duration ${dur(s.optLong("duration_ms"))}, ${s.optInt("actions")} actions " +
            "(${f1(s.optDouble("actions_per_min"))}/min), ${s.optInt("screenshots")} screenshots\n")
        sb.append("Errors ${s.optInt("action_errors")} (${pct(s.optDouble("error_rate"))})" +
            (if (s.optInt("stop_refusals") > 0) ", ${s.optInt("stop_refusals")} refused by Stop" else "") +
            ", issues ${s.optInt("issues")}, improvements ${s.optInt("improvements")}, notes ${s.optInt("notes")}\n")
        sb.append("Taps ${s.optInt("taps")}, swipes ${s.optInt("swipes")}, time in tools ${dur(s.optLong("busy_ms"))} " +
            "(waits ${dur(s.optLong("wait_ms"))}), longest pause ${dur(s.optLong("longest_gap_ms"))}\n")
        val pt = s.optJSONObject("per_tool")
        if (pt != null && pt.length() > 0) {
            sb.append("Per tool: ")
            sb.append(pt.keys().asSequence().sortedByDescending { pt.getJSONObject(it).optInt("count") }.joinToString(", ") {
                val t = pt.getJSONObject(it)
                "$it ${t.optInt("count")}" + (if (t.optInt("errors") > 0) " (${t.optInt("errors")} err)" else "") +
                    " avg ${t.optLong("avg_ms")}ms"
            })
            sb.append('\n')
        }
        val rec = s.optJSONArray("recommendations")
        if (rec != null && rec.length() > 0) {
            sb.append("Recommended improvements:\n")
            for (i in 0 until rec.length()) sb.append("  • ").append(rec.optString(i)).append('\n')
        }
        val le = s.optJSONArray("last_errors")
        if (le != null && le.length() > 0) {
            sb.append("Last errors:\n")
            for (i in 0 until le.length()) sb.append("  ").append(le.optString(i)).append('\n')
        }
        return sb.toString().trimEnd()
    }

    /** Readable totals. */
    fun aggregateText(a: JSONObject): String {
        val sb = StringBuilder()
        val span = if (a.optInt("days") > 0) "last ${a.optInt("days")} days" else "all time"
        sb.append("Statistics ($span): ${a.optInt("runs")} runs — ${a.optInt("completed")} completed, " +
            "${a.optInt("stopped")} stopped by owner, ${a.optInt("no_summary")} without summary\n")
        sb.append("Time ${dur(a.optLong("total_ms"))} total, ${dur(a.optLong("avg_ms"))} per run, longest ${dur(a.optLong("longest_ms"))}\n")
        sb.append("Actions ${a.optInt("actions")} (${f1(a.optDouble("avg_actions"))} per run), errors ${a.optInt("action_errors")} " +
            "(${pct(a.optDouble("error_rate"))}), screenshots ${a.optInt("screenshots")}, issues ${a.optInt("issues")}, " +
            "improvements ${a.optInt("improvements")}\n")
        val tasks = a.optJSONArray("per_task")
        if (tasks != null && tasks.length() > 0) {
            sb.append("Per task:\n")
            for (i in 0 until tasks.length()) {
                val t = tasks.getJSONObject(i)
                sb.append("  ${t.optString("name")}: ${t.optInt("runs")} runs, ${t.optInt("completed")} completed, " +
                    "avg ${f1(t.optDouble("avg_minutes"))} min, avg ${f1(t.optDouble("avg_actions"))} actions, ${t.optInt("errors")} errors\n")
            }
        }
        val days = a.optJSONArray("per_day")
        if (days != null && days.length() > 0) {
            sb.append("Per day:\n")
            for (i in maxOf(0, days.length() - 14) until days.length()) {
                val d = days.getJSONObject(i)
                sb.append("  ${d.optString("day")}: ${d.optInt("runs")} runs, ${d.optInt("actions")} actions, " +
                    "${d.optInt("errors")} errors, ${f1(d.optDouble("minutes"))} min\n")
            }
        }
        val pt = a.optJSONObject("per_tool")
        if (pt != null && pt.length() > 0) {
            sb.append("Per tool: ")
            sb.append(pt.keys().asSequence().sortedByDescending { pt.getJSONObject(it).optInt("count") }.joinToString(", ") {
                val t = pt.getJSONObject(it)
                "$it ${t.optInt("count")}" + if (t.optInt("errors") > 0) " (${t.optInt("errors")} err)" else ""
            })
        }
        return sb.toString().trimEnd()
    }

    // ---------- export ----------

    private fun csv(v: Any?): String {
        val s = v?.toString() ?: ""
        return if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
    }

    /** Writes one CSV row per run into Downloads and returns where it went. */
    fun exportCsv(ctx: Context): String {
        val tf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val cols = listOf("id", "name", "started", "duration_s", "outcome", "actions", "action_errors", "error_rate",
            "screenshots", "issues", "improvements", "notes", "taps", "swipes", "wait_s", "actions_per_min")
        val sb = StringBuilder(cols.joinToString(",")).append('\n')
        for (r in allRuns()) {
            sb.append(listOf(
                r.optString("id"), r.optString("name"), tf.format(Date(r.optLong("started"))),
                r.optLong("duration_ms") / 1000, r.optString("outcome"), r.optInt("actions"), r.optInt("action_errors"),
                String.format(Locale.US, "%.4f", r.optDouble("error_rate")), r.optInt("screenshots"), r.optInt("issues"),
                r.optInt("improvements"), r.optInt("notes"), r.optInt("taps"), r.optInt("swipes"),
                r.optLong("wait_ms") / 1000, String.format(Locale.US, "%.2f", r.optDouble("actions_per_min")),
            ).joinToString(",") { csv(it) }).append('\n')
        }
        val name = "phone-mcp-stats-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".csv"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/csv")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create the file in Downloads")
        (ctx.contentResolver.openOutputStream(uri) ?: throw IllegalStateException("Could not write to Downloads"))
            .use { it.write(sb.toString().toByteArray()) }
        return "Downloads/$name"
    }
}
