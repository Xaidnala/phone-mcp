package online.dtrade.phonemcp

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.text.InputType
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : SecureActivity() {

    private lateinit var controlStatus: TextView
    private lateinit var batteryStatus: TextView
    private lateinit var serverStatus: TextView
    private lateinit var urlView: TextView
    private lateinit var startStop: Button
    private lateinit var copyBtn: Button
    private lateinit var logView: TextView
    private lateinit var controlState: TextView
    private lateinit var stopBtn: Button
    private lateinit var floatBtn: Button
    private lateinit var accountView: TextView
    private lateinit var statsView: TextView
    private lateinit var updateView: TextView
    private lateinit var installBtn: Button
    private lateinit var autoBtn: Button
    private var latest: Updater.Release? = null
    private var updating = false
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 2000) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(Color.WHITE)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(24), dp(18), dp(24))
            setBackgroundColor(Color.parseColor("#101418"))
        }

        col.addView(label("Phone MCP", 26f, true))
        col.addView(label("Lets Claude see and control this phone. by Diaz", 13f).apply { setTextColor(Color.LTGRAY) })

        col.addView(label("Account", 17f, true))
        accountView = label("", 13f).apply { setTextColor(Color.LTGRAY) }
        col.addView(accountView)
        val accountRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        accountRow.addView(button("Change password") { LoginActivity.showChangePassword(this) })
        accountRow.addView(button("Log out") {
            Auth.logout()
            startActivity(Intent(this, LoginActivity::class.java))
        })
        col.addView(accountRow)

        col.addView(label("Statistics", 17f, true))
        statsView = label("", 13f).apply { setTextColor(Color.parseColor("#9FD5A8")) }
        col.addView(statsView)
        col.addView(button("Open statistics (per run, per day, per task, per tool)") {
            startActivity(Intent(this, StatsActivity::class.java))
        })

        col.addView(label("App updates", 17f, true))
        updateView = label("Installed version ${Updater.installedVersion(this)}", 13f).apply { setTextColor(Color.LTGRAY) }
        col.addView(updateView)
        val updRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        updRow.addView(button("Check for updates") { checkForUpdate(manual = true) })
        installBtn = button("Update now") { startUpdate() }.apply { visibility = View.GONE }
        updRow.addView(installBtn)
        col.addView(updRow)
        autoBtn = button("") {
            Updater.setAutoCheck(this, !Updater.autoCheck(this))
            refresh()
        }
        col.addView(autoBtn)
        col.addView(label("Updates come from the releases of github.com/${Updater.REPO}. Android asks you to confirm the install; " +
            "the first time, allow \"Install unknown apps\" for Phone MCP. A running server starts again by itself after the update.", 12f)
            .apply { setTextColor(Color.LTGRAY) })

        col.addView(label("Claude control & logs", 17f, true))
        controlState = label("")
        col.addView(controlState)
        stopBtn = button("") { Control.toggle(); refresh() }
        col.addView(stopBtn)
        col.addView(button("Open run logs (actions, screenshots, summaries)") {
            startActivity(Intent(this, LogsActivity::class.java))
        })
        floatBtn = button("") {
            val on = !AppSettings.floatingButton(this)
            val svc = PhoneAccessibilityService.instance
            if (svc != null) svc.setFloatingButton(on) else AppSettings.setFloatingButton(this, on)
            refresh()
        }
        col.addView(floatBtn)
        col.addView(label("Floating button: tap to stop or resume Claude, hold to open the logs, drag to move it. " +
                "It needs control permission (step 1) to be on.", 12f).apply { setTextColor(Color.LTGRAY) })

        col.addView(label("1. Control permission", 17f, true))
        controlStatus = label("")
        col.addView(controlStatus)
        col.addView(button("Open accessibility settings") {
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        col.addView(label("If the switch is greyed out: App info → ⋮ → Allow restricted settings, then try again.", 12f)
            .apply { setTextColor(Color.LTGRAY) })
        col.addView(button("Open app info") {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")))
        })

        col.addView(label("2. Keep running in background", 17f, true))
        batteryStatus = label("")
        col.addView(batteryStatus)
        col.addView(button("Allow unrestricted battery") {
            @Suppress("BatteryLife")
            startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")))
        })

        col.addView(label("3. Your server (fixed address)", 17f, true))
        col.addView(label("Fill both to use your own relay, e.g. https://phone.d-trade.online. Leave empty to use a free Cloudflare address that changes on every restart.", 12f)
            .apply { setTextColor(Color.LTGRAY) })
        urlInput = EditText(this).apply {
            hint = "https://phone.d-trade.online"
            setText(AppSettings.relayUrl(this@MainActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
        }
        keyInput = EditText(this).apply {
            hint = "Relay key (from the server setup)"
            setText(AppSettings.relayKey(this@MainActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
        }
        col.addView(urlInput)
        col.addView(keyInput)
        lockedView = label("", 12f).apply { setTextColor(Color.parseColor("#F5C26B")) }
        col.addView(lockedView)
        unlinkBtn = button("Remove server user from this phone (local admin only)") {
            AppSettings.setLockedUser(this, "")
            AppSettings.setRelay(this, AppSettings.relayUrl(this), "")
            if (ServerService.running) ServerService.stop(this)
            Toast.makeText(this, "Server user removed. The key is cleared.", Toast.LENGTH_LONG).show()
            refresh()
        }
        col.addView(unlinkBtn)
        saveRelayBtn = button("Save server settings") {
            if (AppSettings.lockedUser(this).isNotEmpty()) return@button
            AppSettings.setRelay(this, urlInput.text.toString(), keyInput.text.toString())
            if (ServerService.running) {
                ServerService.stop(this)
                handler.postDelayed({ ServerService.start(this) }, 800)
            }
            Toast.makeText(this, if (AppSettings.relayMode(this)) "Using your server" else "Using Cloudflare quick tunnel",
                Toast.LENGTH_SHORT).show()
        }
        col.addView(saveRelayBtn)

        col.addView(label("4. Server", 17f, true))
        serverStatus = label("")
        col.addView(serverStatus)
        startStop = button("Start") {
            if (ServerService.running) ServerService.stop(this) else ServerService.start(this)
            handler.postDelayed({ refresh() }, 300)
        }
        col.addView(startStop)

        col.addView(label("Connector URL (add it in Claude → Settings → Connectors → Add custom connector):", 13f)
            .apply { setTextColor(Color.LTGRAY) })
        urlView = label("—", 14f).apply {
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#7FDBFF"))
        }
        col.addView(urlView)
        copyBtn = button("Copy URL") {
            val url = ServerService.connectorUrl(this) ?: return@button
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("connector", url))
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        }
        col.addView(copyBtn)
        col.addView(label("With the Cloudflare option the address changes each time the server starts. With your own server it stays the same. " +
                "Keep the URL private: it contains your secret key.", 12f).apply { setTextColor(Color.LTGRAY) })
        newKeyBtn = button("Make a new secret key") {
            AppSettings.newSecret(this)
            if (ServerService.running) {
                ServerService.stop(this)
                handler.postDelayed({ ServerService.start(this) }, 800)
            }
            Toast.makeText(this, "New key made. Update the connector URL in Claude.", Toast.LENGTH_LONG).show()
        }
        col.addView(newKeyBtn)

        col.addView(label("Activity", 17f, true))
        logView = label("", 12f).apply {
            typeface = Typeface.MONOSPACE
            setTextColor(Color.LTGRAY)
            gravity = Gravity.START
        }
        col.addView(logView)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#101418"))
            addView(col)
        })

        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        RunLog.init(this)
        ActivityLog.listener = { runOnUiThread { logView.text = ActivityLog.text() } }
        ServerService.onChange = { runOnUiThread { refresh() } }
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private lateinit var urlInput: EditText
    private lateinit var keyInput: EditText
    private lateinit var lockedView: TextView
    private lateinit var unlinkBtn: Button
    private lateinit var saveRelayBtn: Button
    private lateinit var newKeyBtn: Button

    private fun refresh() {
        val lockedUser = AppSettings.lockedUser(this)
        val locked = lockedUser.isNotEmpty()
        urlInput.isEnabled = !locked
        keyInput.isEnabled = !locked
        saveRelayBtn.visibility = if (locked) View.GONE else View.VISIBLE
        if (locked && keyInput.text.toString() != AppSettings.relayKey(this)) {
            keyInput.setText(AppSettings.relayKey(this)); urlInput.setText(AppSettings.relayUrl(this))
        }
        lockedView.text = if (locked) "🔒 Assigned to server user \"$lockedUser\". The key can't be changed here." else ""
        lockedView.visibility = if (locked) View.VISIBLE else View.GONE
        newKeyBtn.visibility = if (locked) View.GONE else View.VISIBLE
        unlinkBtn.visibility = if (locked && Auth.role == "admin" && Auth.user != null) View.VISIBLE else View.GONE
        val controlOn = PhoneAccessibilityService.instance != null
        controlStatus.text = if (controlOn) "✅ On" else "❌ Off — turn on \"Phone MCP control\" under Downloaded/Installed apps"

        val pm = getSystemService(PowerManager::class.java)
        batteryStatus.text = if (pm.isIgnoringBatteryOptimizations(packageName)) "✅ Unrestricted"
        else "⚠️ Restricted — the phone may stop the server in the background"

        val running = ServerService.running
        startStop.text = if (running) "Stop server" else "Start server"
        serverStatus.text = when {
            !running -> "Stopped"
            ServerService.isOnline() -> "✅ Online"
            else -> "⏳ ${ServerService.statusText()}"
        }
        val url = if (ServerService.isOnline()) ServerService.connectorUrl(this) else null
        urlView.text = url ?: "—"
        copyBtn.visibility = if (url != null) View.VISIBLE else View.GONE
        logView.text = ActivityLog.text()

        controlState.text = when {
            Control.stopped -> "■ Stopped by you — Claude's phone actions are refused until you resume."
            Control.active() -> "● Claude is working right now"
            else -> "Claude is idle"
        }
        stopBtn.text = if (Control.stopped) "▶ Resume Claude" else "■ Stop Claude now"
        floatBtn.text = if (AppSettings.floatingButton(this)) "Hide floating Stop button" else "Show floating Stop button"

        autoBtn.text = if (Updater.autoCheck(this)) "Automatic update check: on (every 6 h)" else "Automatic update check: off"
        if (unlocked() && !updating && latest == null && Updater.autoCheckDue(this) &&
            System.currentTimeMillis() - autoTriedAt > 10 * 60_000) {
            autoTriedAt = System.currentTimeMillis()
            checkForUpdate(manual = false)
        }

        accountView.text = "Signed in as ${Auth.user ?: "-"}. Locks after ${Auth.AUTO_LOCK_MS / 60000} minutes away."
        if (System.currentTimeMillis() - statsAt > 30_000) {
            statsAt = System.currentTimeMillis()
            Thread {
                val t = try {
                    val today = RunStats.aggregate(1)
                    val all = RunStats.aggregate(0)
                    "Last 24 h: ${today.optInt("runs")} runs, ${today.optInt("actions")} actions, ${today.optInt("action_errors")} errors, " +
                        RunStats.dur(today.optLong("total_ms")) + "\nAll time: ${all.optInt("runs")} runs, ${all.optInt("completed")} completed, " +
                        "${all.optInt("actions")} actions, " + RunStats.dur(all.optLong("total_ms"))
                } catch (e: Exception) { "Statistics not available yet" }
                runOnUiThread { statsView.text = t }
            }.start()
        }
    }

    private var statsAt = 0L
    private var autoTriedAt = 0L

    private fun checkForUpdate(manual: Boolean) {
        if (updating) return
        updating = true
        if (manual) updateView.text = "Checking GitHub…"
        Thread {
            val cur = Updater.installedVersion(this)
            var text = ""
            var rel: Updater.Release? = null
            try {
                val r = Updater.fetchLatest(this)
                if (Updater.isNewer(r.version, cur)) {
                    rel = r
                    text = "⬆ Update available: ${r.version} (released ${r.published}). You have $cur." +
                        (if (r.notes.isNotBlank()) "\n" + r.notes.take(400) else "")
                } else {
                    text = "✅ Up to date: $cur (latest on GitHub: ${r.version})."
                }
            } catch (e: Exception) {
                text = "Installed $cur. Could not check GitHub: ${e.message}"
            }
            runOnUiThread {
                updating = false
                latest = rel
                updateView.text = text
                installBtn.visibility = if (rel != null) View.VISIBLE else View.GONE
                if (manual && rel == null) Toast.makeText(this, "No newer version", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun startUpdate() {
        val rel = latest ?: return
        if (updating) return
        if (!Updater.ensureInstallAllowed(this)) {
            Toast.makeText(this, "Allow \"Install unknown apps\" for Phone MCP, then tap Update now again.", Toast.LENGTH_LONG).show()
            return
        }
        updating = true
        installBtn.isEnabled = false
        Thread {
            try {
                val apk = Updater.download(this, rel) { p -> runOnUiThread { updateView.text = "Downloading ${rel.version}… $p%" } }
                runOnUiThread { updateView.text = "Installing ${rel.version}… confirm on the next screen." }
                Updater.install(this, apk)
            } catch (e: Exception) {
                runOnUiThread { updateView.text = "Update failed: ${e.message}" }
            }
            runOnUiThread { updating = false; installBtn.isEnabled = true }
        }.start()
    }
}
