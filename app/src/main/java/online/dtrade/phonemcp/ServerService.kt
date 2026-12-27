package online.dtrade.phonemcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import java.security.SecureRandom

object AppSettings {
    private const val PREFS = "phone_mcp"
    private const val CHARS = "abcdefghijkmnpqrstuvwxyz23456789"

    fun secret(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.getString("secret", null)?.let { return it }
        return newSecret(ctx)
    }

    fun newSecret(ctx: Context): String {
        val r = SecureRandom()
        val s = (1..28).map { CHARS[r.nextInt(CHARS.length)] }.joinToString("")
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("secret", s).apply()
        return s
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun relayUrl(ctx: Context): String = prefs(ctx).getString("relay_url", "") ?: ""
    fun relayKey(ctx: Context): String { migrate(ctx); return prefs(ctx).getString("relay_key", "") ?: "" }
    fun setRelay(ctx: Context, url: String, key: String) {
        prefs(ctx).edit().putString("relay_url", url.trim()).putString("relay_key", key.trim()).apply()
    }
    fun setRelayUrl(ctx: Context, url: String) { prefs(ctx).edit().putString("relay_url", url.trim().trimEnd('/')).apply() }

    // Each account has its own key. relay_key is the local admin's key (typed in Settings);
    // a server user's key comes from the relay at sign-in and is kept separately, so
    // switching users never overwrites the admin key.
    /** Server user currently signed in on this phone ("" = the local admin). */
    fun serverUser(ctx: Context): String { migrate(ctx); return prefs(ctx).getString("server_user", "") ?: "" }
    fun serverKey(ctx: Context): String = prefs(ctx).getString("server_key", "") ?: ""
    fun setServerSession(ctx: Context, name: String, key: String) {
        prefs(ctx).edit().putString("server_user", name).putString("server_key", key).apply()
    }
    fun clearServerSession(ctx: Context) {
        prefs(ctx).edit().remove("server_user").remove("server_key").apply()
    }
    /** The key the phone connects with: the signed-in server user's, else the admin's. */
    fun activeKey(ctx: Context): String = if (serverUser(ctx).isNotEmpty()) serverKey(ctx) else relayKey(ctx)
    fun relayMode(ctx: Context) = relayUrl(ctx).isNotEmpty() && activeKey(ctx).isNotEmpty()

    /** 1.0.11 stored a server user's key over the admin key ("locked_user"); move it to its own slot. */
    private fun migrate(ctx: Context) {
        val p = prefs(ctx)
        val old = p.getString("locked_user", "") ?: ""
        if (old.isEmpty()) return
        p.edit().putString("server_user", old).putString("server_key", p.getString("relay_key", "") ?: "")
            .putString("relay_key", "").remove("locked_user").apply()
    }

    /** This phone's name as shown to other phones on the same account. */
    fun deviceName(ctx: Context): String = prefs(ctx).getString("device_name", null)?.takeIf { it.isNotBlank() }
        ?: (android.os.Build.MODEL ?: "Phone").trim()
    fun setDeviceName(ctx: Context, name: String) { prefs(ctx).edit().putString("device_name", name.trim().take(40)).apply() }

    fun floatingButton(ctx: Context) = prefs(ctx).getBoolean("floating_button", true)
    fun setFloatingButton(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("floating_button", on).apply()
    }
    fun floatX(ctx: Context) = prefs(ctx).getInt("float_x", 0)
    fun floatY(ctx: Context, default: Int) = prefs(ctx).getInt("float_y", default)
    fun setFloatPos(ctx: Context, x: Int, y: Int) {
        prefs(ctx).edit().putInt("float_x", x).putInt("float_y", y).apply()
    }
}

class ServerService : Service() {

    companion object {
        const val PORT = 8765
        const val EXTRA_TAKEOVER = "takeover"
        private const val CHANNEL = "server"

        @Volatile var running = false
            private set
        @Volatile var tunnel: Tunnel? = null
            private set
        @Volatile var relay: RelayClient? = null
            private set
        var onChange: (() -> Unit)? = null

        fun connectorUrl(ctx: Context): String? {
            relay?.let { return it.connectorUrl() }
            val base = tunnel?.publicUrl ?: return null
            return "$base/${AppSettings.secret(ctx)}/mcp"
        }

        fun isOnline(): Boolean = relay?.connected == true || tunnel?.publicUrl != null
        fun statusText(): String = relay?.status ?: tunnel?.status ?: "starting"

        fun start(ctx: Context, takeOver: Boolean = false) {
            ctx.startForegroundService(Intent(ctx, ServerService::class.java).putExtra(EXTRA_TAKEOVER, takeOver))
        }

        /** Restarts a running server so it picks up a new account/key. */
        fun restartIfRunning(ctx: Context) {
            if (!running) return
            val app = ctx.applicationContext
            stop(app)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ start(app) }, 900)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ServerService::class.java))
        }
    }

    private var server: McpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        RunLog.init(this)
        startForeground(1, notification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (!running) {
            running = true
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonemcp:server").apply { acquire() }
            if (AppSettings.relayMode(this)) {
                ActivityLog.add("Mode: my server (${AppSettings.relayUrl(this)})")
                val takeOver = intent?.getBooleanExtra(EXTRA_TAKEOVER, false) == true
                relay = RelayClient(AppSettings.relayUrl(this), AppSettings.activeKey(this), AppSettings.deviceName(this), takeOver).also { r ->
                    r.onChange = {
                        updateNotification(if (r.connected) "Online — Claude can connect" else r.status)
                        onChange?.invoke()
                    }
                    r.start()
                }
                Sync.start(this)
                onChange?.invoke()
                return START_STICKY
            }
            ActivityLog.add("Mode: Cloudflare quick tunnel")
            try {
                server = McpServer(PORT, AppSettings.secret(this)).also {
                    it.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, true)
                }
                ActivityLog.add("Server listening on 127.0.0.1:$PORT")
            } catch (e: Exception) {
                ActivityLog.add("Server failed: ${e.message}")
            }
            tunnel = Tunnel(this, PORT).also { t ->
                t.onChange = {
                    updateNotification(if (t.publicUrl != null) "Online — Claude can connect" else t.status)
                    onChange?.invoke()
                }
                t.start()
            }
            onChange?.invoke()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        tunnel?.stop()
        tunnel = null
        relay?.stop()
        Sync.stop()
        relay = null
        server?.stop()
        server = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        ActivityLog.add("Server stopped")
        onChange?.invoke()
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Phone MCP server", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Phone MCP")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(1, notification(text))
    }
}
