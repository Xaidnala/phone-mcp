package online.dtrade.phonemcp

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Statistics dashboard: totals, per day, per task, per tool, every run, and sign-in history. */
class StatsActivity : SecureActivity() {

    private lateinit var body: LinearLayout
    private val rangeButtons = HashMap<Int, Button>()
    private var days = 30
    private val onChange: () -> Unit = { runOnUiThread { load() } }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun txt(s: String, size: Float = 14f, color: String = "#FFFFFF", bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(Ui.color(color))
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun card(title: String? = null): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(Ui.color("#1B232B")) }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(0, dp(6), 0, dp(6)) }
        if (title != null) addView(txt(title, 16f, bold = true).apply { setPadding(0, 0, 0, dp(6)) })
    }

    private fun button(s: String, onClick: () -> Unit) = Button(this).apply {
        text = s
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RunLog.init(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(20))
        }
        col.addView(txt("Statistics", 24f, bold = true))
        col.addView(txt("Saved after every run: when Claude writes its summary, when you press Stop, or when the next run starts. " +
            "Numbers stay here even after old logs and screenshots are deleted.", 13f, "#AAB4BE"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((d, label) in listOf(1 to "Today", 7 to "7 days", 30 to "30 days", 0 to "All time")) {
            val b = button(label) { days = d; load() }
            rangeButtons[d] = b
            row.addView(b)
        }
        row.addView(button("Export CSV") { export() })
        col.addView(HorizontalScrollView(this).apply { addView(row) })
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(body)
        Ui.styleTree(col); Ui.lightBars(this)
        setContentView(ScrollView(this).apply { setBackgroundColor(Ui.color("#101418")); addView(col) })
    }

    override fun onResume() {
        super.onResume()
        RunLog.listeners.add(onChange)
        if (unlocked()) load()
    }

    override fun onPause() {
        RunLog.listeners.remove(onChange)
        super.onPause()
    }

    private fun load() {
        rangeButtons.forEach { (d, b) -> b.alpha = if (d == days) 1f else 0.55f }
        val since = if (days <= 0) 0L else startOfRange(days)
        Thread {
            val runs = try { RunStats.allRuns().filter { it.optLong("started") >= since } } catch (_: Exception) { emptyList() }
            val agg = try { RunStats.aggregateRuns(runs, days) } catch (_: Exception) { JSONObject() }
            runOnUiThread { render(agg, runs) }
        }.start()
    }

    /** "Today" means since midnight; other ranges count back whole days. */
    private fun startOfRange(d: Int): Long {
        val c = java.util.Calendar.getInstance()
        c.set(java.util.Calendar.HOUR_OF_DAY, 0); c.set(java.util.Calendar.MINUTE, 0)
        c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0)
        c.add(java.util.Calendar.DAY_OF_YEAR, -(d - 1))
        return c.timeInMillis
    }

    private fun stat(parent: LinearLayout, value: String, label: String, color: String = "#FFFFFF") {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), dp(18), dp(4))
        }
        box.addView(txt(value, 22f, color, true))
        box.addView(txt(label, 12f, "#AAB4BE"))
        parent.addView(box)
    }

    private fun bar(parent: LinearLayout, label: String, value: Double, max: Double, right: String, color: String) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        row.addView(txt(label, 12f, "#D0D6DC").apply { layoutParams = LinearLayout.LayoutParams(dp(86), ViewGroup.LayoutParams.WRAP_CONTENT) })
        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, dp(14), 1f)
            background = GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setColor(Ui.color("#26313B")) }
        }
        val frac = if (max <= 0) 0f else (value / max).toFloat().coerceIn(0f, 1f)
        track.addView(View(this).apply {
            background = GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setColor(Ui.color(color)) }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, frac)
        })
        track.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f - frac) })
        row.addView(track)
        row.addView(txt(right, 12f, "#D0D6DC").apply {
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        parent.addView(row)
    }

    private fun pct(d: Double) = String.format(Locale.US, "%.1f%%", d * 100)
    private fun f1(d: Double) = String.format(Locale.US, "%.1f", d)

    private fun render(a: JSONObject, runs: List<JSONObject>) {
        body.removeAllViews()
        if (runs.isEmpty()) {
            body.addView(txt("No runs in this period yet.", 14f, "#AAB4BE").apply { setPadding(0, dp(16), 0, dp(16)) })
            renderSecurity()
            return
        }

        // Overview
        val ov = card("Overview")
        val grid1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        stat(grid1, "${a.optInt("runs")}", "runs")
        stat(grid1, "${a.optInt("completed")}", "completed", "#9FD5A8")
        stat(grid1, "${a.optInt("stopped")}", "stopped", if (a.optInt("stopped") > 0) "#FF9F7F" else "#FFFFFF")
        stat(grid1, "${a.optInt("no_summary")}", "no summary", if (a.optInt("no_summary") > 0) "#FDCB6E" else "#FFFFFF")
        ov.addView(HorizontalScrollView(this).apply { addView(grid1) })
        val grid2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        stat(grid2, RunStats.dur(a.optLong("total_ms")), "total time")
        stat(grid2, RunStats.dur(a.optLong("avg_ms")), "per run")
        stat(grid2, RunStats.dur(a.optLong("longest_ms")), "longest")
        ov.addView(HorizontalScrollView(this).apply { addView(grid2) })
        val grid3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        stat(grid3, "${a.optInt("actions")}", "actions")
        stat(grid3, f1(a.optDouble("avg_actions")), "per run")
        stat(grid3, "${a.optInt("action_errors")}", "errors (${pct(a.optDouble("error_rate"))})",
            if (a.optDouble("error_rate") > 0.05) "#FF7675" else "#FFFFFF")
        stat(grid3, "${a.optInt("screenshots")}", "screenshots")
        ov.addView(HorizontalScrollView(this).apply { addView(grid3) })
        ov.addView(txt("Issues noted: ${a.optInt("issues")} · Improvements noted: ${a.optInt("improvements")}", 13f, "#D0D6DC"))
        body.addView(ov)

        // Recommendations from the latest finished run
        val latest = runs.firstOrNull { it.optString("outcome") != "running" }
        if (latest != null) {
            val recs = RunStats.recommendations(latest.optString("id"))
            if (recs.isNotEmpty()) {
                val c = card("Recommended improvements — last run")
                c.addView(txt((latest.optString("name").ifEmpty { "(unnamed)" }) + " · " +
                    SimpleDateFormat("EEE MMM d, HH:mm", Locale.US).format(Date(latest.optLong("started"))), 12f, "#AAB4BE"))
                for (r in recs) c.addView(txt("• $r", 13f, "#FDCB6E").apply { setPadding(0, dp(4), 0, 0) })
                body.addView(c)
            }
        }

        // Per day
        val perDay = a.optJSONArray("per_day")
        if (perDay != null && perDay.length() > 0) {
            val c = card("Per day")
            val from = maxOf(0, perDay.length() - 14)
            var maxMin = 0.0
            for (i in from until perDay.length()) maxMin = maxOf(maxMin, perDay.getJSONObject(i).optDouble("minutes"))
            for (i in perDay.length() - 1 downTo from) {
                val d = perDay.getJSONObject(i)
                bar(c, d.optString("day").drop(5), d.optDouble("minutes"), maxMin,
                    "${d.optInt("runs")} runs · ${f1(d.optDouble("minutes"))}m", if (d.optInt("errors") > 0) "#E17055" else "#00B894")
            }
            body.addView(c)
        }

        // Per task
        val tasks = a.optJSONArray("per_task")
        if (tasks != null && tasks.length() > 0) {
            val c = card("Per task")
            val tf = SimpleDateFormat("MMM d HH:mm", Locale.US)
            for (i in 0 until tasks.length()) {
                val t = tasks.getJSONObject(i)
                c.addView(txt(t.optString("name"), 14f, bold = true).apply { setPadding(0, dp(4), 0, 0) })
                c.addView(txt("${t.optInt("runs")} runs · ${t.optInt("completed")} completed · avg ${f1(t.optDouble("avg_minutes"))} min · " +
                    "avg ${f1(t.optDouble("avg_actions"))} actions · ${t.optInt("errors")} errors · last ${tf.format(Date(t.optLong("last")))}",
                    12f, "#AAB4BE"))
            }
            body.addView(c)
        }

        // Per tool
        val pt = a.optJSONObject("per_tool")
        if (pt != null && pt.length() > 0) {
            val c = card("Per tool")
            val keys = pt.keys().asSequence().toList().sortedByDescending { pt.getJSONObject(it).optInt("count") }
            val max = keys.maxOfOrNull { pt.getJSONObject(it).optInt("count") }?.toDouble() ?: 0.0
            for (k in keys) {
                val t = pt.getJSONObject(k)
                val cnt = t.optInt("count")
                val avg = if (cnt == 0) 0 else t.optLong("total_ms") / cnt
                bar(c, k, cnt.toDouble(), max, "$cnt · ${avg}ms" + if (t.optInt("errors") > 0) " · ${t.optInt("errors")}✗" else "",
                    if (t.optInt("errors") > 0) "#E17055" else "#0984E3")
            }
            body.addView(c)
        }

        // Every run
        val rc = card("Runs")
        val tf = SimpleDateFormat("EEE MMM d, HH:mm", Locale.US)
        for (r in runs.take(60)) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val outcome = r.optString("outcome")
            box.addView(txt((r.optString("name").ifEmpty { "(unnamed)" }) + " · " + tf.format(Date(r.optLong("started"))), 14f, bold = true))
            box.addView(txt("$outcome · ${RunStats.dur(r.optLong("duration_ms"))} · ${r.optInt("actions")} actions · " +
                "${r.optInt("action_errors")} errors · ${r.optInt("screenshots")} screenshots · " +
                "${r.optInt("issues")} issues · ${r.optInt("improvements")} improvements", 12f,
                when (outcome) { "completed" -> "#9FD5A8"; "running" -> "#74B9FF"; else -> "#FF9F7F" }))
            val id = r.optString("id")
            val recArr = r.optJSONArray("recommendations")
            if (recArr != null && recArr.length() > 0) {
                box.addView(txt("💡 " + recArr.optString(0).take(160), 12f, "#FDCB6E"))
            }
            if (RunLog.dir(id) != null) {
                box.setOnClickListener { startActivity(Intent(this, RunActivity::class.java).putExtra("id", id)) }
            }
            rc.addView(box)
        }
        body.addView(rc)
        renderSecurity()
    }

    private fun renderSecurity() {
        val c = card("Sign-in history")
        val h = Auth.history(this)
        val tf = SimpleDateFormat("MMM d HH:mm:ss", Locale.US)
        if (h.length() == 0) c.addView(txt("No sign-ins yet.", 12f, "#AAB4BE"))
        for (i in 0 until minOf(h.length(), 10)) {
            val e = h.getJSONObject(i)
            val ok = e.optBoolean("ok")
            c.addView(txt("${tf.format(Date(e.optLong("t")))}  ${e.optString("user")}  ${if (ok) "signed in" else "wrong password"}",
                12f, if (ok) "#9FD5A8" else "#FF7675"))
        }
        body.addView(c)
    }

    private fun export() {
        Thread {
            val msg = try { "Saved to " + RunStats.exportCsv(this) } catch (e: Exception) { "Export failed: ${e.message}" }
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }
}
