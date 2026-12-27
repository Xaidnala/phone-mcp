package online.dtrade.phonemcp

import android.util.Base64
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Minimal MCP server (Streamable HTTP transport, JSON responses only).
 * Listens on 127.0.0.1 only; the outside world reaches it through the tunnel,
 * and only at /<secret>/mcp.
 */
class McpServer(port: Int, private val secret: String) : NanoHTTPD("127.0.0.1", port) {


    override fun serve(session: IHTTPSession): Response {
        val path = session.uri.trimEnd('/')
        if (path != "/$secret/mcp" && path != "/$secret") {
            ActivityLog.add("${session.method} ${path.replace(secret, "<key>").take(60)} → 404")
            return text(Response.Status.NOT_FOUND, "Not found")
        }
        if (session.method != Method.POST) ActivityLog.add("${session.method} /<key>/mcp")
        return when (session.method) {
            Method.POST -> handlePost(session)
            Method.GET -> text(Response.Status.METHOD_NOT_ALLOWED, "SSE stream not supported")
            Method.DELETE -> text(Response.Status.OK, "")
            Method.OPTIONS -> text(Response.Status.OK, "")
            else -> text(Response.Status.METHOD_NOT_ALLOWED, "Method not allowed")
        }
    }

    // NanoHTTPD gzips JSON by default (chunked + gzip); send plain fixed-length answers instead.
    override fun useGzipWhenAccepted(r: Response?): Boolean = false

    private fun text(status: Response.Status, body: String): Response =
        newFixedLengthResponse(status, "text/plain; charset=utf-8", body)

    private fun json(body: String): Response =
        newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body)

    private fun readExactly(input: java.io.InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(buf, read, len - read)
            if (n < 0) break
            read += n
        }
        return if (read == len) buf else buf.copyOf(read)
    }

    private fun readLine(input: java.io.InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    /** Reads the request body; handles Content-Length and chunked encoding (cloudflared often sends chunked). */
    private fun readBody(session: IHTTPSession): String {
        val input = session.inputStream
        val te = session.headers["transfer-encoding"]?.lowercase() ?: ""
        if (te.contains("chunked")) {
            val out = java.io.ByteArrayOutputStream()
            while (true) {
                val sizeLine = readLine(input).substringBefore(';').trim()
                val size = sizeLine.toIntOrNull(16) ?: break
                if (size == 0) {
                    while (readLine(input).isNotEmpty()) { /* skip trailers */ }
                    break
                }
                out.write(readExactly(input, size))
                readLine(input) // CRLF after chunk
            }
            return out.toString("UTF-8")
        }
        val len = session.headers["content-length"]?.toIntOrNull() ?: 0
        if (len <= 0) return ""
        return String(readExactly(input, len), Charsets.UTF_8)
    }

    private fun handlePost(session: IHTTPSession): Response {
        val raw = try { readBody(session) } catch (e: Exception) {
            ActivityLog.add("Body read error: ${e.message}"); ""
        }
        val te = session.headers["transfer-encoding"] ?: "-"
        ActivityLog.add("POST ${raw.trim().length}B te=$te ${McpHandler.methodOf(raw)}")
        val reply = McpHandler.process(raw)
        return if (reply == null) newFixedLengthResponse(Response.Status.ACCEPTED, "text/plain", "")
        else json(reply)
    }
}

/** Transport-independent MCP logic, shared by the local server and the relay client. */
object McpHandler {
    private val supportedVersions = listOf("2025-06-18", "2025-03-26", "2024-11-05")

    const val INSTRUCTIONS =
        "This server controls the owner's Android phone. Take a screenshot first to see the screen. " +
        "All x/y coordinates are pixels in the screenshot image (720 px wide). " +
        "Use describe_screen for apps with normal buttons and text; games usually need screenshots. " +
        "Pass screenshot_after=true on actions to see the result in the same call. " +
        "Every call is logged on the phone with its screenshots. For a task: call start_run first, and past_runs to read " +
        "lessons from earlier runs; use log_note (kind issue or improvement) when something goes wrong or could be done " +
        "better next time; finish with log_note kind=summary (its answer has the run's detailed statistics and recommended improvements: pass those recommendations on in your report; run_stats shows totals across runs). If a tool answers STOPPED, the owner pressed the Stop " +
        "button on the phone: stop immediately, do not retry, and report."

    fun methodOf(raw: String): String =
        Regex("\"method\"\\s*:\\s*\"([^\"]+)\"").find(raw)?.groupValues?.get(1) ?: "?"

    /** Returns the JSON reply, or null when there is nothing to send back (HTTP 202). */
    fun process(raw: String): String? {
        val trimmed = raw.trim()
        return try {
            if (trimmed.startsWith("[")) {
                val arr = JSONArray(trimmed)
                val out = JSONArray()
                for (i in 0 until arr.length()) handleMessage(arr.getJSONObject(i))?.let { out.put(it) }
                if (out.length() == 0) null else out.toString()
            } else {
                handleMessage(JSONObject(trimmed))?.toString()
            }
        } catch (e: Exception) {
            errorReply(JSONObject.NULL, -32700, "Parse error: ${e.message}").toString()
        }
    }

    private fun errorReply(id: Any, code: Int, msg: String) = JSONObject()
        .put("jsonrpc", "2.0").put("id", id)
        .put("error", JSONObject().put("code", code).put("message", msg))

    private fun resultReply(id: Any, result: JSONObject) = JSONObject()
        .put("jsonrpc", "2.0").put("id", id).put("result", result)

    private fun handleMessage(msg: JSONObject): JSONObject? {
        if (!msg.has("id") || msg.isNull("id")) return null // notification
        val id = msg.get("id")
        val method = msg.optString("method")
        val params = msg.optJSONObject("params") ?: JSONObject()
        return try {
            when (method) {
                "initialize" -> {
                    val asked = params.optString("protocolVersion")
                    val version = if (asked in supportedVersions) asked else supportedVersions[1]
                    resultReply(id, JSONObject()
                        .put("protocolVersion", version)
                        .put("capabilities", JSONObject().put("tools", JSONObject()))
                        .put("serverInfo", JSONObject().put("name", "phone-mcp").put("version", BuildConfigInfo.VERSION))
                        .put("instructions", INSTRUCTIONS))
                }
                "ping" -> resultReply(id, JSONObject())
                "tools/list" -> resultReply(id, JSONObject().put("tools", Tools.definitions()))
                "tools/call" -> {
                    val name = params.optString("name")
                    val args = params.optJSONObject("arguments") ?: JSONObject()
                    ActivityLog.add("→ $name ${args.toString().take(80)}")
                    resultReply(id, Tools.callLogged(name, args))
                }
                "resources/list" -> resultReply(id, JSONObject().put("resources", JSONArray()))
                "prompts/list" -> resultReply(id, JSONObject().put("prompts", JSONArray()))
                else -> errorReply(id, -32601, "Method not found: $method")
            }
        } catch (e: Exception) {
            errorReply(id, -32603, e.message ?: "Internal error")
        }
    }
}

object BuildConfigInfo {
    const val VERSION = "1.0"
}

/** Small in-memory log shown in the app. */
object ActivityLog {
    data class Line(val t: Long, val text: String)
    private val lines = ArrayDeque<Line>()
    var listener: (() -> Unit)? = null
    private val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

    @Synchronized
    fun add(line: String) {
        lines.addFirst(Line(System.currentTimeMillis(), line))
        while (lines.size > 300) lines.removeLast()
        listener?.invoke()
    }

    @Synchronized
    fun text(max: Int = 60): String = lines.take(max).joinToString("\n") { "${fmt.format(java.util.Date(it.t))}  ${it.text}" }

    /** Lines newer than [t], oldest first (for uploading to the relay). */
    @Synchronized
    fun since(t: Long): List<Line> = lines.filter { it.t > t }.reversed()
}

object Tools {

    private fun svc(): PhoneAccessibilityService =
        PhoneAccessibilityService.instance
            ?: throw IllegalStateException("Accessibility service is off. Open Phone MCP on the phone and turn on control.")

    private fun prop(type: String, desc: String) = JSONObject().put("type", type).put("description", desc)

    private fun tool(name: String, desc: String, props: JSONObject, required: List<String> = emptyList()) =
        JSONObject().put("name", name).put("description", desc).put("inputSchema",
            JSONObject().put("type", "object").put("properties", props).put("required", JSONArray(required)))

    private fun withAfter(p: JSONObject): JSONObject = p
        .put("screenshot_after", prop("boolean", "Return a screenshot after the action (default false)."))
        .put("delay_ms", prop("integer", "Wait this long before the after-screenshot (default 600)."))

    fun definitions(): JSONArray = JSONArray()
        .put(tool("screenshot", "Take a screenshot of the phone screen. Coordinates for other tools are pixels in this image.",
            JSONObject().put("quality", prop("integer", "JPEG quality 20-95 (default 70)."))))
        .put(tool("describe_screen", "List visible text, buttons and fields with their centre (x,y) in screenshot pixels. Cheaper than a screenshot for normal apps; games usually show nothing here.",
            JSONObject()))
        .put(tool("tap", "Tap at (x, y) in screenshot pixels.",
            withAfter(JSONObject().put("x", prop("number", "X")).put("y", prop("number", "Y"))), listOf("x", "y")))
        .put(tool("double_tap", "Double-tap at (x, y).",
            withAfter(JSONObject().put("x", prop("number", "X")).put("y", prop("number", "Y"))), listOf("x", "y")))
        .put(tool("long_press", "Press and hold at (x, y).",
            withAfter(JSONObject().put("x", prop("number", "X")).put("y", prop("number", "Y"))
                .put("duration_ms", prop("integer", "Hold time (default 800)."))), listOf("x", "y")))
        .put(tool("swipe", "Swipe or drag from (x1, y1) to (x2, y2). Use for scrolling and dragging.",
            withAfter(JSONObject().put("x1", prop("number", "Start X")).put("y1", prop("number", "Start Y"))
                .put("x2", prop("number", "End X")).put("y2", prop("number", "End Y"))
                .put("duration_ms", prop("integer", "Swipe time (default 300; longer = slow drag)."))),
            listOf("x1", "y1", "x2", "y2")))
        .put(tool("type_text", "Type text into the focused text field (tap the field first).",
            withAfter(JSONObject().put("text", prop("string", "Text to type"))
                .put("append", prop("boolean", "Add to existing text instead of replacing it (default false)."))
                .put("press_enter", prop("boolean", "Press enter/search after typing (default false)."))), listOf("text")))
        .put(tool("press_key", "Press a system button: back, home, recents, notifications, quick_settings, lock_screen, enter.",
            withAfter(JSONObject().put("key", JSONObject().put("type", "string")
                .put("enum", JSONArray(listOf("back", "home", "recents", "notifications", "quick_settings", "lock_screen", "enter"))))),
            listOf("key")))
        .put(tool("open_app", "Open an installed app by package name (use list_apps to find it).",
            withAfter(JSONObject().put("package", prop("string", "Package name, e.g. com.android.chrome"))), listOf("package")))
        .put(tool("list_apps", "List installed apps with their package names.",
            JSONObject().put("filter", prop("string", "Only apps whose name or package contains this text."))))
        .put(tool("wake_screen", "Turn the phone screen on and dismiss a non-secure lock screen. Call this first in unattended runs.",
            JSONObject()))
        .put(tool("wait", "Wait before the next action (max 30000 ms).",
            JSONObject().put("ms", prop("integer", "Milliseconds to wait")), listOf("ms")))
        .put(tool("start_run", "Start a new named run in the phone's log. Call it at the beginning of a task.",
            JSONObject().put("name", prop("string", "Short name, e.g. 'Tiles Survive daily'"))))
        .put(tool("log_note", "Write a note into the current run's log on the phone. kind: note, issue (something went wrong), improvement (what to do better next time), or summary (the final report of the run).",
            JSONObject().put("text", prop("string", "The note"))
                .put("kind", JSONObject().put("type", "string").put("enum", JSONArray(listOf("note", "issue", "improvement", "summary")))),
            listOf("text")))
        .put(tool("past_runs", "List recent runs from the phone's log with their summaries, issues and improvement notes. Read this at the start of a task to learn from earlier runs.",
            JSONObject().put("count", prop("integer", "How many runs (default 5, max 20)"))))
        .put(tool("run_log", "Read the step-by-step log of one run.",
            JSONObject().put("run_id", prop("string", "Run id from past_runs"))
                .put("filter", JSONObject().put("type", "string").put("enum", JSONArray(listOf("all", "errors", "notes", "screens"))))
                .put("limit", prop("integer", "Max lines, newest last (default 150)")),
            listOf("run_id")))
        .put(tool("run_stats", "Detailed statistics. With run_id: one run (duration, actions, errors, per-tool counts and timings, outcome). Without run_id: totals across runs (runs, completion, time, errors, per task, per day, per tool).",
            JSONObject().put("run_id", prop("string", "Run id from past_runs; omit for totals"))
                .put("days", prop("integer", "Totals for the last N days (default 0 = all time)"))))
        .put(tool("past_screenshot", "Show a screenshot saved in a run's log (entry number n from run_log).",
            JSONObject().put("run_id", prop("string", "Run id")).put("n", prop("integer", "Entry number")),
            listOf("run_id", "n")))

    private fun textContent(s: String) = JSONObject().put("type", "text").put("text", s)

    /** The last screenshot taken while handling the current call, so it can be logged. */
    private val lastImage = ThreadLocal<ByteArray?>()

    /** Tools that only read or write the log; they still work while the owner has pressed Stop. */
    private val LOG_TOOLS = setOf("start_run", "log_note", "past_runs", "run_log", "past_screenshot", "run_stats")

    private fun textOf(r: JSONObject): String {
        val arr = r.optJSONArray("content") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            if (c.optString("type") == "text") sb.append(c.optString("text")).append(' ')
        }
        return sb.toString().trim()
    }

    /** Runs a tool, refusing phone actions while stopped, and records it in the run log. */
    fun callLogged(name: String, args: JSONObject): JSONObject {
        Control.lastCallAt = System.currentTimeMillis()
        if (name in LOG_TOOLS) return call(name, args)
        if (Control.stopped) {
            RunLog.record("action", name, args, Control.STOPPED_MSG, true, 0, null)
            return result(textContent(Control.STOPPED_MSG), isError = true)
        }
        lastImage.set(null)
        val t0 = System.currentTimeMillis()
        val r = call(name, args)
        RunLog.record("action", name, args, textOf(r), r.optBoolean("isError", false),
            System.currentTimeMillis() - t0, lastImage.get())
        lastImage.set(null)
        Control.lastCallAt = System.currentTimeMillis()
        return r
    }

    private fun imageContent(svc: PhoneAccessibilityService, quality: Int): JSONObject {
        val jpg = svc.screenshotJpeg(quality.coerceIn(20, 95))
        lastImage.set(jpg)
        return JSONObject().put("type", "image").put("mimeType", "image/jpeg")
            .put("data", Base64.encodeToString(jpg, Base64.NO_WRAP))
    }

    private fun result(vararg items: JSONObject, isError: Boolean = false): JSONObject {
        val arr = JSONArray(); items.forEach { arr.put(it) }
        return JSONObject().put("content", arr).put("isError", isError)
    }

    private fun after(svc: PhoneAccessibilityService, args: JSONObject, message: String): JSONObject {
        if (!args.optBoolean("screenshot_after", false)) return result(textContent(message))
        Thread.sleep(args.optLong("delay_ms", 600).coerceIn(0, 10_000))
        val (w, h) = svc.imageSize()
        return result(textContent("$message Screen is ${w}x$h."), imageContent(svc, 70))
    }

    private val NOTE_KINDS = setOf("note", "summary", "issue", "improvement")

    private fun hhmm(t: Long) = java.text.SimpleDateFormat("MMM d HH:mm:ss", java.util.Locale.US).format(java.util.Date(t))

    private fun pastRuns(count: Int): String {
        val runs = RunLog.runs().take(count)
        if (runs.isEmpty()) return "No runs logged yet."
        val sb = StringBuilder()
        for (r in runs) {
            sb.append("Run ${r.id}").append(if (r.name.isNotEmpty()) " \"${r.name}\"" else "")
                .append(" — ${hhmm(r.started)}, ${r.actions} actions, ${r.errors} errors, ${r.screens} screenshots")
                .append(if (r.stopped) ", STOPPED by owner" else "").append('\n')
            val notes = RunLog.entries(r.id).filter { it.optString("kind") in setOf("summary", "issue", "improvement") }
            for (e in notes.takeLast(15)) sb.append("  [${e.optString("kind")}] ${e.optString("text").take(600)}\n")
            sb.append('\n')
        }
        sb.append("Use run_log(run_id) for every step, and past_screenshot(run_id, n) to look at a logged screen.")
        return sb.toString()
    }

    private fun runLog(runId: String, filter: String, limit: Int): String {
        val all = RunLog.entries(runId)
        val list = when (filter) {
            "errors" -> all.filter { it.optBoolean("error") || it.optString("kind") == "issue" }
            "notes" -> all.filter { it.optString("kind") != "action" }
            "screens" -> all.filter { it.has("img") }
            else -> all
        }
        if (list.isEmpty()) return "Nothing logged for run $runId with filter $filter."
        val tf = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
        return list.takeLast(limit).joinToString("\n") { e ->
            val args = e.optJSONObject("args")?.toString()?.take(120) ?: ""
            "#${e.optInt("n")} ${tf.format(java.util.Date(e.optLong("t")))} " +
                (if (e.optString("kind") == "action") e.optString("tool") + " " + args else "[" + e.optString("kind") + "]") +
                " → " + e.optString("text").take(300).replace('\n', ' ') +
                (if (e.optBoolean("error")) "  ✗" else "") + (if (e.has("img")) "  [screenshot]" else "")
        }
    }

    fun call(name: String, a: JSONObject): JSONObject {
        return try {
            when (name) {
                "screenshot" -> {
                    val s = svc()
                    val (w, h) = s.imageSize()
                    result(textContent("Screen is ${w}x$h pixels. App in front: ${s.currentApp()}"),
                        imageContent(s, a.optInt("quality", 70)))
                }
                "describe_screen" -> {
                    val s = svc()
                    val (w, h) = s.imageSize()
                    result(textContent("App: ${s.currentApp()} — screen ${w}x$h\n" + s.describeScreen()))
                }
                "tap" -> {
                    val s = svc()
                    val ok = s.tap(a.getDouble("x").toFloat(), a.getDouble("y").toFloat())
                    after(s, a, if (ok) "Tapped." else "Tap was cancelled.")
                }
                "double_tap" -> {
                    val s = svc()
                    val ok = s.doubleTap(a.getDouble("x").toFloat(), a.getDouble("y").toFloat())
                    after(s, a, if (ok) "Double-tapped." else "Double-tap was cancelled.")
                }
                "long_press" -> {
                    val s = svc()
                    val ok = s.tap(a.getDouble("x").toFloat(), a.getDouble("y").toFloat(), a.optLong("duration_ms", 800))
                    after(s, a, if (ok) "Long-pressed." else "Long press was cancelled.")
                }
                "swipe" -> {
                    val s = svc()
                    val ok = s.swipe(a.getDouble("x1").toFloat(), a.getDouble("y1").toFloat(),
                        a.getDouble("x2").toFloat(), a.getDouble("y2").toFloat(), a.optLong("duration_ms", 300))
                    after(s, a, if (ok) "Swiped." else "Swipe was cancelled.")
                }
                "type_text" -> {
                    val s = svc()
                    val msg = s.typeText(a.getString("text"), a.optBoolean("append", false), a.optBoolean("press_enter", false))
                    after(s, a, msg)
                }
                "press_key" -> {
                    val s = svc()
                    val key = a.getString("key")
                    val ok = s.pressKey(key)
                    after(s, a, if (ok) "Pressed $key." else "Could not press $key.")
                }
                "open_app" -> {
                    val s = svc()
                    val pkg = a.getString("package")
                    if (!s.launchApp(pkg)) return result(textContent("No launchable app with package $pkg."), isError = true)
                    if (!a.has("delay_ms")) a.put("delay_ms", 2000)
                    after(s, a, "Opened $pkg.")
                }
                "list_apps" -> {
                    val f = a.optString("filter", "").lowercase()
                    val apps = svc().listApps().filter {
                        f.isEmpty() || it.first.lowercase().contains(f) || it.second.lowercase().contains(f)
                    }
                    result(textContent(apps.joinToString("\n") { "${it.first} — ${it.second}" }.ifEmpty { "No apps found." }))
                }
                "wake_screen" -> result(textContent(svc().wakeScreen()))
                "wait" -> {
                    val ms = a.optLong("ms", 1000).coerceIn(0, 30_000)
                    val end = System.currentTimeMillis() + ms
                    while (System.currentTimeMillis() < end && !Control.stopped) {
                        Thread.sleep(minOf(250L, end - System.currentTimeMillis()).coerceAtLeast(1))
                    }
                    if (Control.stopped) result(textContent(Control.STOPPED_MSG), isError = true)
                    else result(textContent("Waited $ms ms."))
                }
                "start_run" -> {
                    val id = RunLog.startRun(a.optString("name").take(80).ifEmpty { null })
                    result(textContent("Started run $id. Everything from now on is logged under it."))
                }
                "log_note" -> {
                    val kind = a.optString("kind", "note").let { if (it in NOTE_KINDS) it else "note" }
                    val text = a.optString("text").take(4000)
                    if (text.isBlank()) return result(textContent("text is empty"), isError = true)
                    RunLog.record(kind, kind, null, text, kind == "issue", 0, null)
                    val runId = RunLog.currentRunId()
                    if (kind == "summary" && runId != null) {
                        RunStats.saveRun(runId)
                        val stats = RunLog.dir(runId)?.let { java.io.File(it, "stats.json") }
                            ?.takeIf { it.exists() }?.let { JSONObject(it.readText()) } ?: RunStats.compute(runId)
                        result(textContent("Saved (summary) in run $runId. Statistics and recommended improvements saved for this run " +
                            "(the owner also gets them as a phone notification). Include the recommendations in your report:\n" + RunStats.runText(stats)))
                    } else {
                        result(textContent("Saved ($kind) in run $runId."))
                    }
                }
                "past_runs" -> result(textContent(pastRuns(a.optInt("count", 5).coerceIn(1, 20))))
                "run_stats" -> {
                    val runId = a.optString("run_id")
                    if (runId.isNotEmpty()) {
                        if (RunLog.dir(runId) == null) {
                            val h = RunStats.allRuns().firstOrNull { it.optString("id") == runId }
                                ?: return result(textContent("Unknown run_id. Use past_runs to list runs."), isError = true)
                            result(textContent(RunStats.runText(h) + "\n(Logs and screenshots of this run were pruned; statistics kept.)"))
                        } else {
                            val saved = RunLog.dir(runId)?.let { java.io.File(it, "stats.json") }?.takeIf { it.exists() }
                            val st = saved?.let { JSONObject(it.readText()) }
                                ?.takeIf { runId != RunLog.currentRunId() } ?: RunStats.compute(runId)
                            result(textContent(RunStats.runText(st)))
                        }
                    } else {
                        result(textContent(RunStats.aggregateText(RunStats.aggregate(a.optInt("days", 0).coerceAtLeast(0)))))
                    }
                }
                "run_log" -> {
                    val runId = a.optString("run_id")
                    if (!RunLog.isValidId(runId)) return result(textContent("Unknown run_id. Use past_runs to list runs."), isError = true)
                    result(textContent(runLog(runId, a.optString("filter", "all"), a.optInt("limit", 150).coerceIn(1, 500))))
                }
                "past_screenshot" -> {
                    val runId = a.optString("run_id")
                    val n = a.optInt("n", -1)
                    val e = RunLog.entries(runId).firstOrNull { it.optInt("n") == n && it.has("img") }
                        ?: return result(textContent("No screenshot for entry #$n in run $runId."), isError = true)
                    val f = RunLog.file(runId, e.optString("img"))
                        ?: return result(textContent("Screenshot file is missing."), isError = true)
                    result(textContent("Run $runId entry #$n: ${e.optString("tool")} ${e.optJSONObject("args")}"),
                        JSONObject().put("type", "image").put("mimeType", "image/jpeg")
                            .put("data", Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)))
                }
                else -> result(textContent("Unknown tool: $name"), isError = true)
            }
        } catch (e: Exception) {
            ActivityLog.add("✗ $name: ${e.message}")
            result(textContent("Error: ${e.message}"), isError = true)
        }
    }
}
