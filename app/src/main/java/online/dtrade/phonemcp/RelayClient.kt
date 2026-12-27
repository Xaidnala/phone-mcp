package online.dtrade.phonemcp

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps a WebSocket open to the owner's relay server (e.g. https://phone.d-trade.online).
 * The relay forwards Claude's MCP requests here; answers go back the same way.
 */
class RelayClient(
    private val serverUrl: String,
    private val key: String,
    private val device: String,
    takeOver: Boolean = false,
) {
    @Volatile private var takeOverNext = takeOver

    @Volatile var connected = false
        private set
    @Volatile var status = "stopped"
        private set
    var onChange: (() -> Unit)? = null

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .build()
    private val workers = Executors.newFixedThreadPool(2)
    private val reconnector = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var wanted = false
    private var backoffMs = 2000L
    private val replacedAt = mutableListOf<Long>()

    fun connectorUrl(): String = "${serverUrl.trimEnd('/')}/$key/mcp"

    private fun wsUrl(): String {
        val base = serverUrl.trimEnd('/')
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
        val take = if (takeOverNext) "&takeover=1" else ""
        takeOverNext = false
        return "$base/phone?key=" + URLEncoder.encode(key, "UTF-8") +
            "&device=" + URLEncoder.encode(device, "UTF-8") + take
    }

    private fun setStatus(s: String, isConnected: Boolean) {
        status = s
        connected = isConnected
        onChange?.invoke()
    }

    fun start() {
        if (wanted) return
        wanted = true
        connect()
    }

    fun stop() {
        wanted = false
        ws?.close(1000, "stopped")
        ws = null
        setStatus("stopped", false)
    }

    private fun scheduleReconnect() {
        if (!wanted) return
        val delay = backoffMs
        backoffMs = (backoffMs * 2).coerceAtMost(60_000)
        setStatus("reconnecting in ${delay / 1000}s…", false)
        reconnector.schedule({ if (wanted) connect() }, delay, TimeUnit.MILLISECONDS)
    }

    private fun connect() {
        setStatus("connecting to server…", false)
        val req = try {
            Request.Builder().url(wsUrl()).build()
        } catch (e: Exception) {
            setStatus("bad server URL: ${e.message}", false)
            return
        }
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                backoffMs = 2000L
                ActivityLog.add("Connected to relay server")
                setStatus("online", true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                workers.execute { handle(webSocket, text) }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (ws === webSocket) {
                    if (reason.startsWith("taken over")) {
                        wanted = false
                        ws = null
                        val by = reason.removePrefix("taken over by ").ifBlank { "another phone" }
                        ActivityLog.add("$by took over this account — stopped here")
                        setStatus("$by took over this account. Tap Start to take it back.", false)
                        return
                    }
                    if (reason.startsWith("in use")) {
                        val on = reason.removePrefix("in use by ").ifBlank { "another phone" }
                        ActivityLog.add("This account is running on $on — waiting")
                        setStatus("this account is running on $on — waiting (Start again and choose Take over to move it here)", false)
                        reconnector.schedule({ if (wanted) connect() }, 60, TimeUnit.SECONDS)
                        return
                    }
                    if (reason.contains("replaced")) {
                        // The same key connected from somewhere else (another phone, or this
                        // phone again after a quick restart). Wait, then try once more; give up
                        // only if it keeps happening, so two phones never fight every few seconds.
                        val now = System.currentTimeMillis()
                        replacedAt.add(now)
                        replacedAt.removeAll { now - it > 10 * 60_000 }
                        if (replacedAt.size >= 3) {
                            wanted = false
                            ws = null
                            ActivityLog.add("This key keeps connecting from another phone — stopped here")
                            setStatus("another phone is using this account — sign in with a different user, then Start again", false)
                            return
                        }
                        ActivityLog.add("Connection taken over by the same key — retrying in 30 s")
                        setStatus("reconnecting in 30s…", false)
                        reconnector.schedule({ if (wanted) connect() }, 30, TimeUnit.SECONDS)
                        return
                    }
                    ActivityLog.add("Relay closed ($code ${reason.take(40)})")
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                val why = when (response?.code) {
                    403 -> "server rejected the key"
                    404 -> "relay not found at this URL"
                    null -> t.message ?: t.javaClass.simpleName
                    else -> "HTTP ${response.code}"
                }
                ActivityLog.add("Relay error: $why")
                if (response?.code == 403) {
                    setStatus("wrong key — check it in the app", false)
                    // still retry slowly in case the key is fixed on the server
                }
                scheduleReconnect()
            }
        })
    }

    private fun handle(webSocket: WebSocket, text: String) {
        val msg = try { JSONObject(text) } catch (e: Exception) { return }
        val rid = msg.optString("rid")
        val body = msg.optString("body")
        ActivityLog.add("Relay ← ${McpHandler.methodOf(body)}")
        val reply = try { McpHandler.process(body) } catch (e: Exception) { null }
        val out = JSONObject().put("rid", rid)
        if (reply == null) out.put("status", 202).put("body", "")
        else out.put("status", 200).put("body", reply)
        webSocket.send(out.toString())
    }
}
