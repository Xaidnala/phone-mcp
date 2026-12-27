package online.dtrade.phonemcp

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val BG = "#101418"
private const val CARD = "#1B232B"

private fun Activity.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

private fun Activity.text(s: String, size: Float = 14f, color: String = "#FFFFFF", bold: Boolean = false) =
    TextView(this).apply {
        text = s
        textSize = size
        setTextColor(Ui.color(color))
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

private fun Activity.btn(s: String, onClick: () -> Unit) = Button(this).apply {
    text = s
    isAllCaps = false
    setOnClickListener { onClick() }
}

private fun Activity.card(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(14), dp(12), dp(14), dp(12))
    background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(Ui.color(CARD)) }
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        .apply { setMargins(0, dp(6), 0, dp(6)) }
}

private val dayFmt = SimpleDateFormat("EEE MMM d, HH:mm", Locale.US)
private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

private fun duration(ms: Long): String {
    val s = ms / 1000
    return if (s >= 60) "${s / 60}m ${s % 60}s" else "${s}s"
}

/** List of runs, newest first. */
class LogsActivity : SecureActivity() {

    private lateinit var list: LinearLayout
    private lateinit var controlBtn: Button
    private val onChange: () -> Unit = { runOnUiThread { render() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RunLog.init(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(20))
        }
        col.addView(text("Claude run logs", 24f, bold = true))
        col.addView(text("Every action Claude takes on this phone, with screenshots. Tap a run to see it.", 13f, "#AAB4BE"))
        controlBtn = btn("") { Control.toggle(); render() }
        col.addView(controlBtn)
        col.addView(btn("Statistics (all runs)") { startActivity(Intent(this, StatsActivity::class.java)) })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(list)
        col.addView(btn("Delete all logs") {
            AlertDialog.Builder(this).setMessage("Delete every run and screenshot?")
                .setPositiveButton("Delete") { _, _ -> RunLog.deleteAll(); render() }
                .setNegativeButton("Cancel", null).show()
        })
        Ui.styleTree(col); Ui.lightBars(this)
        setContentView(ScrollView(this).apply { setBackgroundColor(Ui.color(BG)); addView(col) })
    }

    override fun onResume() {
        super.onResume()
        RunLog.listeners.add(onChange)
        Control.listeners.add(onChange)
        if (unlocked()) render()
    }

    override fun onPause() {
        RunLog.listeners.remove(onChange)
        Control.listeners.remove(onChange)
        super.onPause()
    }

    private fun render() {
        controlBtn.text = if (Control.stopped) "▶ Resume Claude (currently stopped)" else "■ Stop Claude now"
        list.removeAllViews()
        val runs = RunLog.runs()
        if (runs.isEmpty()) {
            list.addView(text("No runs yet. They appear here as soon as Claude uses the phone.", 14f, "#AAB4BE")
                .apply { setPadding(0, dp(16), 0, dp(16)) })
            return
        }
        for (r in runs) {
            val c = card()
            val title = (if (r.name.isNotEmpty()) r.name + " · " else "") + dayFmt.format(Date(r.started))
            c.addView(text(title, 16f, bold = true))
            val stats = "${r.actions} actions · ${r.screens} screenshots · ${duration(r.lastAt - r.started)}" +
                (if (r.errors > 0) " · ${r.errors} errors" else "") + (if (r.stopped) " · stopped by you" else "")
            c.addView(text(stats, 13f, if (r.errors > 0 || r.stopped) "#FF9F7F" else "#9FD5A8"))
            val sum = r.summary
            c.addView(text(if (sum.isNullOrBlank()) "No summary yet" else sum.take(220), 13f, "#D0D6DC")
                .apply { setPadding(0, dp(4), 0, 0) })
            val recs = RunStats.recommendations(r.id)
            if (recs.isNotEmpty()) {
                c.addView(text("💡 ${recs.size} recommendation" + (if (recs.size > 1) "s" else "") + ": " + recs.first().take(160),
                    12f, "#FDCB6E").apply { setPadding(0, dp(4), 0, 0) })
            }
            c.setOnClickListener {
                startActivity(Intent(this, RunActivity::class.java).putExtra("id", r.id))
            }
            list.addView(c)
        }
    }
}

/** One run: every step with its screenshot, filters, and export. */
class RunActivity : SecureActivity() {

    private lateinit var runId: String
    private lateinit var header: TextView
    private val all = ArrayList<JSONObject>()
    private val shown = ArrayList<JSONObject>()
    private var filter = "all"
    private val adapter = EntryAdapter()
    private val filterButtons = HashMap<String, Button>()
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val onChange: () -> Unit = { runOnUiThread { reload() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RunLog.init(this)
        runId = intent.getStringExtra("id") ?: run { finish(); return }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(16), dp(12), 0)
            setBackgroundColor(Ui.color(BG))
        }
        header = text("", 14f, "#D0D6DC")
        col.addView(header)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((key, label) in listOf("all" to "All", "errors" to "Errors", "notes" to "Notes & summary", "screens" to "Screens")) {
            val b = btn(label) { filter = key; applyFilter() }
            filterButtons[key] = b
            row.addView(b)
        }
        row.addView(btn("Stats & tips") { showStats() })
        row.addView(btn("Export zip") { export() })
        row.addView(btn("Delete") {
            AlertDialog.Builder(this).setMessage("Delete this run?")
                .setPositiveButton("Delete") { _, _ -> RunLog.delete(runId); finish() }
                .setNegativeButton("Cancel", null).show()
        })
        col.addView(HorizontalScrollView(this).apply { addView(row) })

        val lv = ListView(this).apply {
            adapter = this@RunActivity.adapter
            divider = null
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        col.addView(lv)
        Ui.styleTree(col); Ui.lightBars(this)
        setContentView(col)
        reload()
    }

    override fun onResume() {
        super.onResume()
        RunLog.listeners.add(onChange)
        reload()
    }

    override fun onPause() {
        RunLog.listeners.remove(onChange)
        super.onPause()
    }

    private fun reload() {
        all.clear()
        all.addAll(RunLog.entries(runId))
        val r = RunLog.info(runId)
        header.text = (if (r.name.isNotEmpty()) r.name + "\n" else "") +
            "${dayFmt.format(Date(r.started))} · ${duration(r.lastAt - r.started)} · ${r.actions} actions · " +
            "${r.screens} screenshots · ${r.errors} errors" + (if (r.stopped) " · stopped by you" else "")
        applyFilter()
    }

    private fun applyFilter() {
        shown.clear()
        shown.addAll(when (filter) {
            "errors" -> all.filter { it.optBoolean("error") || it.optString("kind") == "issue" }
            "notes" -> all.filter { it.optString("kind") != "action" }
            "screens" -> all.filter { it.has("img") }
            else -> all
        })
        filterButtons.forEach { (k, b) -> b.alpha = if (k == filter) 1f else 0.55f }
        adapter.notifyDataSetChanged()
    }

    private fun showStats() {
        Thread {
            val s = try {
                val saved = RunLog.dir(runId)?.let { java.io.File(it, "stats.json") }?.takeIf { it.exists() }
                val st = saved?.let { JSONObject(it.readText()) }?.takeIf { runId != RunLog.currentRunId() } ?: RunStats.compute(runId)
                RunStats.runText(st)
            } catch (e: Exception) { "Could not compute: ${e.message}" }
            runOnUiThread {
                AlertDialog.Builder(this).setTitle("Statistics and recommendations").setMessage(s).setPositiveButton("OK", null).show()
            }
        }.start()
    }

    private fun export() {
        Thread {
            val msg = try { "Saved to " + RunLog.exportToDownloads(this, runId) } catch (e: Exception) { "Export failed: ${e.message}" }
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }

    private fun thumb(rel: String): Bitmap? {
        val key = "$runId/$rel"
        cache.get(key)?.let { return it }
        val f = RunLog.file(runId, rel) ?: return null
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 4 }) ?: return null
        cache.put(key, bmp)
        return bmp
    }

    private fun showFull(e: JSONObject) {
        val f = RunLog.file(runId, e.optString("img")) ?: return
        val bmp = BitmapFactory.decodeFile(f.path) ?: return
        val d = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        col.addView(text("#${e.optInt("n")} ${e.optString("tool")} ${e.optJSONObject("args") ?: ""}", 12f, "#D0D6DC")
            .apply { setPadding(dp(8), dp(8), dp(8), dp(4)); setTextColor(Color.LTGRAY) })
        col.addView(ImageView(this).apply {
            setImageBitmap(bmp)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setOnClickListener { d.dismiss() }
        })
        d.setContentView(col)
        d.show()
    }

    private class Holder(val img: ImageView, val title: TextView, val body: TextView)

    private inner class EntryAdapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row: LinearLayout
            val h: Holder
            if (convertView == null) {
                row = LinearLayout(this@RunActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    gravity = Gravity.TOP
                }
                val img = ImageView(this@RunActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(72), dp(160)).apply { marginEnd = dp(10) }
                    scaleType = ImageView.ScaleType.FIT_START
                }
                val texts = LinearLayout(this@RunActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val title = text("", 13f, bold = true)
                val body = text("", 12f, "#AAB4BE")
                texts.addView(title)
                texts.addView(body)
                row.addView(img)
                row.addView(texts)
                h = Holder(img, title, body)
                row.tag = h
            } else {
                row = convertView as LinearLayout
                h = row.tag as Holder
            }

            val e = shown[position]
            val kind = e.optString("kind")
            val isErr = e.optBoolean("error") || kind == "issue"
            val time = timeFmt.format(Date(e.optLong("t")))
            if (kind == "action") {
                val args = e.optJSONObject("args")?.let { a ->
                    a.keys().asSequence().filter { it != "screenshot_after" && it != "delay_ms" && it != "quality" }
                        .joinToString(" ") { "$it=${a.opt(it)}" }
                } ?: ""
                h.title.text = "#${e.optInt("n")}  $time  ${e.optString("tool")}  $args"
                h.title.setTextColor(Ui.color(if (isErr) "#FF7675" else "#FFFFFF"))
            } else {
                h.title.text = "#${e.optInt("n")}  $time  ${kind.uppercase(Locale.US)}"
                h.title.setTextColor(Ui.color(when (kind) {
                    "summary" -> "#74B9FF"
                    "issue" -> "#FF7675"
                    "improvement" -> "#FDCB6E"
                    "stop" -> "#E67E22"
                    else -> "#A29BFE"
                }))
            }
            val ms = e.optLong("ms")
            h.body.text = e.optString("text").take(if (kind == "action") 240 else 3000) +
                (if (ms > 0) "  (${ms} ms)" else "")
            h.body.maxLines = if (kind == "action") 4 else 60

            val rel = e.optString("img")
            if (rel.isNotEmpty()) {
                h.img.visibility = View.VISIBLE
                h.img.setImageBitmap(thumb(rel))
                h.img.setOnClickListener { showFull(e) }
            } else {
                h.img.visibility = View.GONE
                h.img.setImageDrawable(null)
                h.img.setOnClickListener(null)
            }
            row.setBackgroundColor(Ui.color(if (position % 2 == 0) BG else "#141A20"))
            return row
        }
    }
}
