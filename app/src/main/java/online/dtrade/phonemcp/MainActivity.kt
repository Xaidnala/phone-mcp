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
        setTextColor(Ui.TEXT)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        if (bold && size in 16f..20f) tag = Ui.HEADER
        setPadding(0, dp(4), 0, dp(4))
        setLineSpacing(0f, 1.1f)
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
        }


        col.addView(label("Account", 17f, true))
        accountView = label("", 13f).apply { setTextColor(Ui.MUTED) }
        col.addView(accountView)
        val accountRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        accountRow.addView(button("Change password") { LoginActivity.showChangePassword(this) })
        accountRow.addView(button("Log out") {
            Auth.logout()
            startActivity(Intent(this, LoginActivity::class.java))
        })
        col.addView(accountRow)

        col.addView(label("Statistics", 17f, true))
        statsView = label("", 13f).apply { setTextColor(Ui.GREEN) }
        col.addView(statsView)
        col.addView(button("Open statistics (per run, per day, per task, per tool)") {
            startActivity(Intent(this, StatsActivity::class.java))
        })

        col.addView(label("App updates", 17f, true))
        updateView = label("Installed version ${Updater.installedVersion(this)}", 13f).apply { setTextColor(Ui.MUTED) }
        col.addView(updateView)
        val updRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        updRow.addView(button("Check for updates") { checkForUpdate(manual = true) })
        installBtn = button("Update now") { startUpdate() }.apply { visibility = View.GONE; tag = Ui.PRIMARY }
        updRow.addView(installBtn)
        col.addView(updRow)
        autoBtn = button("") {
            Updater.setAutoCheck(this, !Updater.autoCheck(this))
            refresh()
        }
        col.addView(autoBtn)
        col.addView(label("Updates come from the releases of github.com/${Updater.REPO}. Android asks you to confirm the install; " +
            "the first time, allow \"Install unknown apps\" for Phone MCP. A running server starts again by itself after the update.", 12f)
            .apply { setTextColor(Ui.MUTED) })

        col.addView(label("Claude control & logs", 17f, true))
        controlState = label("")
        col.addView(controlState)
        stopBtn = button("") { Control.toggle(); refresh() }.apply { tag = Ui.DANGER }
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
                "It needs control permission (step 1) to be on.", 12f).apply { setTextColor(Ui.MUTED) })

        col.addView(label("1. Control permission", 17f, true))
        controlStatus = label("")
        col.addView(controlStatus)
        col.addView(button("Open accessibility settings") {
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        col.addView(label("If the switch is greyed out: App info → ⋮ → Allow restricted settings, then try again.", 12f)
            .apply { setTextColor(Ui.MUTED) })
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
        col.addView(label("Your relay, e.g. https://phone.d-trade.online. Leave the key empty to use a free Cloudflare address that changes on every restart.", 12f)
            .apply { setTextColor(Ui.MUTED) })
        urlInput = EditText(this).apply {
            hint = "https://phone.d-trade.online"
            setText(AppSettings.relayUrl(this@MainActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(Ui.TEXT); setHintTextColor(Ui.HINT)
            setSingleLine()
        }
        keyInput = EditText(this).apply {
            hint = "Admin key (RELAY_KEY on the server)"
            setText(AppSettings.relayKey(this@MainActivity).also { shownKey = it })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setTextColor(Ui.TEXT); setHintTextColor(Ui.HINT)
            setSingleLine()
        }
        col.addView(urlInput)
        col.addView(keyInput)
        lockedView = label("", 13f).apply { setTextColor(Ui.color("#F5C26B")) }
        col.addView(lockedView)
        saveRelayBtn = button("Save server settings") {
            if (AppSettings.serverUser(this).isNotEmpty()) return@button
            AppSettings.setRelay(this, urlInput.text.toString(), keyInput.text.toString())
            ServerService.restartIfRunning(this)
            Toast.makeText(this, if (AppSettings.relayMode(this)) "Using your server" else "Using Cloudflare quick tunnel",
                Toast.LENGTH_SHORT).show()
        }.apply { tag = Ui.PRIMARY }
        col.addView(saveRelayBtn)

        col.addView(label("4. Server", 17f, true))
        serverStatus = label("")
        col.addView(serverStatus)
        startStop = button("Start") {
            if (ServerService.running) ServerService.stop(this) else ServerService.start(this)
            handler.postDelayed({ refresh() }, 300)
        }
        startStop.tag = Ui.PRIMARY
        col.addView(startStop)

        col.addView(label("Connector URL (add it in Claude → Settings → Connectors → Add custom connector):", 13f)
            .apply { setTextColor(Ui.MUTED) })
        urlView = label("—", 14f).apply {
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            setTextColor(Ui.color("#7FDBFF"))
        }
        col.addView(urlView)
        copyBtn = button("Copy URL") {
            val url = ServerService.connectorUrl(this) ?: return@button
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("connector", url))
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        }
        col.addView(copyBtn)
        col.addView(label("With the Cloudflare option the address changes each time the server starts. With your own server it stays the same. " +
                "Keep the URL private: it contains your secret key.", 12f).apply { setTextColor(Ui.MUTED) })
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
            setTextColor(Ui.MUTED)
            gravity = Gravity.START
        }
        col.addView(logView)

        heroView = Ui.hero(this, "📱", "Phone MCP", "Let Claude help out on this phone · by Diaz")
        val page = Ui.intoCards(this, col, listOf(heroView))
        Ui.styleTree(page)
        Ui.lightBars(this)
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Ui.BG)
            isFillViewport = true
            addView(page)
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
    private lateinit var heroView: LinearLayout
    private var shownKey: String? = null
    private lateinit var saveRelayBtn: Button
    private lateinit var newKeyBtn: Button

    private fun refresh() {
        val serverUser = AppSettings.serverUser(this)
        val isServerUser = serverUser.isNotEmpty()
        urlInput.isEnabled = !isServerUser
        keyInput.visibility = if (isServerUser) View.GONE else View.VISIBLE
        val savedKey = AppSettings.relayKey(this)
        if (!keyInput.hasFocus() && keyInput.text.toString() != savedKey && savedKey != shownKey) {
            keyInput.setText(savedKey)
        }
        shownKey = savedKey
        saveRelayBtn.visibility = if (isServerUser) View.GONE else View.VISIBLE
        newKeyBtn.visibility = if (isServerUser) View.GONE else View.VISIBLE
        lockedView.text = if (isServerUser) "🔒 Using $serverUser's key from the server. It can't be changed here — " +
            "sign in as admin to use the admin key." else ""
        lockedView.visibility = if (isServerUser) View.VISIBLE else View.GONE
        stopBtn.tag = if (Control.stopped) Ui.PRIMARY else Ui.DANGER
        Ui.styleButton(stopBtn)
        val first = (Auth.user ?: "there").replaceFirstChar { it.uppercase() }
        ((heroView.getChildAt(1) as LinearLayout).getChildAt(0) as TextView).text = "Hi, $first 👋"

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

        accountView.text = "Signed in as ${Auth.user ?: "-"}" + (if (Auth.role == "server") " (server user)" else " (local admin)") +
            ". Locks after ${Auth.AUTO_LOCK_MS / 60000} minutes away."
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
