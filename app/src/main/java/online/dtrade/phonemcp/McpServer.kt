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
        "Pass screenshot_after=true on actions to see the result in the same call."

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
                    resultReply(id, Tools.call(name, args))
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
    private val lines = ArrayDeque<String>()
    var listener: (() -> Unit)? = null

    @Synchronized
    fun add(line: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        lines.addFirst("$t  $line")
        while (lines.size > 60) lines.removeLast()
        listener?.invoke()
    }

    @Synchronized
    fun text(): String = lines.joinToString("\n")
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

    private fun textContent(s: String) = JSONObject().put("type", "text").put("text", s)

    private fun imageContent(svc: PhoneAccessibilityService, quality: Int): JSONObject {
        val jpg = svc.screenshotJpeg(quality.coerceIn(20, 95))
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
                    Thread.sleep(ms)
                    result(textContent("Waited $ms ms."))
                }
                else -> result(textContent("Unknown tool: $name"), isError = true)
            }
        } catch (e: Exception) {
            ActivityLog.add("✗ $name: ${e.message}")
            result(textContent("Error: ${e.message}"), isError = true)
        }
    }
}
