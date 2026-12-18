package online.dtrade.phonemcp

import android.content.Context
import java.io.File

/**
 * Runs the bundled cloudflared binary as a "quick tunnel" (no account needed).
 * The public https://xxxx.trycloudflare.com address changes every time it starts.
 */
class Tunnel(private val context: Context, private val localPort: Int) {

    @Volatile var publicUrl: String? = null
        private set
    @Volatile var status: String = "stopped"
        private set

    private var process: Process? = null
    private var thread: Thread? = null
    @Volatile private var wanted = false

    var onChange: (() -> Unit)? = null

    private val urlRegex = Regex("https://[a-z0-9-]+\\.trycloudflare\\.com")

    fun binary(): File = File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")

    fun start() {
        if (wanted) return
        wanted = true
        thread = Thread({ loop() }, "tunnel").apply { isDaemon = true; start() }
    }

    fun stop() {
        wanted = false
        process?.destroy()
        process = null
        publicUrl = null
        setStatus("stopped")
    }

    private fun setStatus(s: String) {
        status = s
        onChange?.invoke()
    }

    private fun loop() {
        var backoff = 3000L
        while (wanted) {
            val bin = binary()
            if (!bin.exists()) {
                setStatus("cloudflared is missing from this build")
                return
            }
            setStatus("starting tunnel…")
            try {
                val home = File(context.filesDir, "cf").apply { mkdirs() }
                val pb = ProcessBuilder(
                    bin.absolutePath, "tunnel",
                    "--no-autoupdate",
                    "--protocol", "http2",
                    "--url", "http://127.0.0.1:$localPort"
                ).redirectErrorStream(true)
                pb.environment()["HOME"] = home.absolutePath
                pb.directory(home)
                val p = pb.start()
                process = p
                val started = System.currentTimeMillis()
                p.inputStream.bufferedReader().forEachLine { line ->
                    val m = urlRegex.find(line)
                    if (m != null && publicUrl == null && m.value != "https://api.trycloudflare.com") {
                        publicUrl = m.value
                        setStatus("online")
                        ActivityLog.add("Tunnel online: ${m.value}")
                    }
                    if (line.contains("ERR", ignoreCase = false)) {
                        ActivityLog.add("cloudflared: " + line.substringAfter("ERR").trim().take(120))
                    }
                }
                p.waitFor()
                if (System.currentTimeMillis() - started > 60_000) backoff = 3000L
            } catch (e: Exception) {
                ActivityLog.add("Tunnel error: ${e.message}")
            }
            publicUrl = null
            if (!wanted) break
            setStatus("tunnel dropped, retrying…")
            Thread.sleep(backoff)
            backoff = (backoff * 2).coerceAtMost(60_000)
        }
    }
}
