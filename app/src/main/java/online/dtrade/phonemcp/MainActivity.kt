package online.dtrade.phonemcp

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Main screen with a bottom menu: Home, Activity, Logs, Account, Settings.
 */
class MainActivity : SecureActivity() {

    private data class Tab(val id: String, val emoji: String, val title: String)
    private val tabs = listOf(
        Tab("home", "🏠", "Home"),
        Tab("activity", "📝", "Activity"),
        Tab("logs", "📒", "Logs"),
        Tab("account", "👤", "Account"),
        Tab("settings", "⚙️", "Settings"),
    )
    private val pages = HashMap<String, View>()
    private val navItems = HashMap<String, LinearLayout>()
    private var current = "home"

    // Home
    private lateinit var heroTitle: TextView
    private lateinit var serverStatus: TextView
    private lateinit var startStop: Button
    private lateinit var urlView: TextView
    private lateinit var copyBtn: Button
    private lateinit var controlState: TextView
    private lateinit var stopBtn: Button
    private lateinit var homeStats: TextView
    private lateinit var setupHint: TextView
    // Activity
    private lateinit var activityLocal: View
    private lateinit var logView: TextView
    private lateinit var activityWeb: WebView
    private lateinit var actChipPhone: Button
    private lateinit var actChipAll: Button
    private var activityAll = true
    // Logs
    private lateinit var logsWeb: WebView
    private lateinit var logsWebNote: TextView
    private lateinit var statsView: TextView
    // Account
    private lateinit var accountView: TextView
    private lateinit var syncView: TextView
    private lateinit var deviceInput: EditText
    // Settings
    private lateinit var controlStatus: TextView
    private lateinit var batteryStatus: TextView
    private lateinit var floatBtn: Button
    private lateinit var urlInput: EditText
    private lateinit var keyInput: EditText
    private lateinit var lockedView: TextView
    private lateinit var saveRelayBtn: Button
    private lateinit var newKeyBtn: Button
    private lateinit var updateView: TextView
    private lateinit var installBtn: Button
    private lateinit var autoBtn: Button
    private val themeChips = HashMap<String, Button>()
    private val lockChips = HashMap<Long, Button>()
    private var shownKey: String? = null

    private var latest: Updater.Release? = null
    private var updating = false
    private var statsAt = 0L
    private var autoTriedAt = 0L
    private var webLoadedFor = ""
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 2000) }
    }

    private fun dp(v: Int) = Ui.dp(this, v)

    private fun text(s: String, size: Float = 15f, color: Int = Ui.TEXT, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(3), 0, dp(3))
        setLineSpacing(0f, 1.1f)
    }

    private fun note(s: String) = text(s, 12.5f, Ui.MUTED)

    private fun button(label: String, kind: String? = null, onClick: () -> Unit) = Button(this).apply {
        text = label
        tag = kind
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { addView(it) }
    }

    /** A horizontally scrolling row of chips (for choices like the theme). */
    private fun chips(vararg views: View) = android.widget.HorizontalScrollView(this).apply {
        isHorizontalScrollBarEnabled = false
        addView(row(*views))
    }

    private fun card(emoji: String, title: String, vararg content: View): LinearLayout =
        Ui.card(this).apply {
            addView(Ui.sectionTitle(this@MainActivity, emoji, title))
            content.forEach { addView(it) }
        }

    private fun scrollPage(vararg cards: View): ScrollView = ScrollView(this).apply {
        setBackgroundColor(Ui.BG)
        isFillViewport = true
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
            cards.forEach { addView(it) }
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RunLog.init(this)
        current = savedInstanceState?.getString("tab") ?: intent.getStringExtra("tab") ?: "home"

        pages["home"] = buildHome()
        pages["activity"] = buildActivity()
        pages["logs"] = buildLogs()
        pages["account"] = buildAccount()
        pages["settings"] = buildSettings()

        val content = FrameLayout(this).apply { setBackgroundColor(Ui.BG) }
        pages.values.forEach { content.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(buildNav())
        }
        Ui.styleTree(root)
        Ui.lightBars(this, Ui.CARD)
        setContentView(root)
        select(current)

        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        ActivityLog.listener = { runOnUiThread { logView.text = ActivityLog.text(120) } }
        ServerService.onChange = { runOnUiThread { refresh() } }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("tab", current)
    }

    override fun onResume() {
        super.onResume()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val web = when (current) { "activity" -> activityWeb; "logs" -> logsWeb; else -> null }
        when {
            web != null && web.visibility == View.VISIBLE && web.canGoBack() -> web.goBack()
            current != "home" -> select("home")
            else -> super.onBackPressed()
        }
    }

    // ---------- bottom menu ----------

    private fun buildNav(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setBackgroundColor(Ui.CARD)
        elevation = dp(8).toFloat()
        setPadding(dp(6), dp(6), dp(6), dp(8))
        for (t in tabs) {
            val item = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(6))
                isClickable = true
                setOnClickListener { select(t.id) }
                addView(TextView(this@MainActivity).apply { text = t.emoji; textSize = 20f; gravity = Gravity.CENTER })
                addView(TextView(this@MainActivity).apply {
                    text = t.title; textSize = 11.5f; gravity = Gravity.CENTER
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
            }
            navItems[t.id] = item
            addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            })
        }
    }

    private fun select(id: String) {
        current = id
        pages.forEach { (k, v) -> v.visibility = if (k == id) View.VISIBLE else View.GONE }
        navItems.forEach { (k, v) ->
            val on = k == id
            v.background = if (on) Ui.rounded(Ui.TEAL_SOFT, 16, this) else null
            (v.getChildAt(1) as TextView).setTextColor(if (on) Ui.TEAL_ON_SOFT else Ui.MUTED)
            v.getChildAt(0).alpha = if (on) 1f else 0.6f
        }
        if (id == "activity" || id == "logs") loadWebViews(force = false)
        refresh()
    }

    // ---------- Home ----------

    private fun buildHome(): View {
        val hero = Ui.hero(this, "📱", "Hi there 👋", "Let Claude help out on this phone")
        heroTitle = (hero.getChildAt(1) as LinearLayout).getChildAt(0) as TextView

        setupHint = text("", 13.5f, Ui.AMBER).apply { visibility = View.GONE }
        serverStatus = text("", 16f, bold = true)
        startStop = button("Start server", Ui.PRIMARY) { onStartStop() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        urlView = text("—", 13f, Ui.LINK).apply { setTextIsSelectable(true); typeface = Typeface.MONOSPACE }
        copyBtn = button("Copy connector URL") {
            val url = ServerService.connectorUrl(this) ?: return@button
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("connector", url))
            Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        }
        val server = card("🚀", "Server", serverStatus, setupHint, startStop,
            note("Connector URL for Claude (Settings → Connectors → Add custom connector). Keep it private."), urlView, copyBtn)

        controlState = text("")
        stopBtn = button("", Ui.DANGER) { Control.toggle(); refresh() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val control = card("🤖", "Claude", controlState, stopBtn)

        homeStats = text("", 13.5f, Ui.GREEN)
        val stats = card("📊", "Today", homeStats, row(
            button("Run logs") { select("logs") },
            button("Statistics") { startActivity(Intent(this, StatsActivity::class.java)) },
        ))
        return scrollPage(hero, server, control, stats)
    }

    private fun onStartStop() {
        if (ServerService.running) {
            ServerService.stop(this)
            handler.postDelayed({ refresh() }, 300)
            return
        }
        if (!AppSettings.relayMode(this)) { ServerService.start(this); handler.postDelayed({ refresh() }, 300); return }
        startStop.isEnabled = false
        Thread {
            val st = try { Sync.accountStatus(this) } catch (_: Exception) { false to "" }
            runOnUiThread {
                startStop.isEnabled = true
                val (online, dev) = st
                if (online && dev.isNotEmpty() && dev != AppSettings.deviceName(this)) {
                    AlertDialog.Builder(this)
                        .setTitle("Already running on $dev")
                        .setMessage("This account is running on \"$dev\" right now. Move it to this phone? " +
                            "Claude will then control this phone, and \"$dev\" stops.")
                        .setPositiveButton("Take over") { _, _ -> ServerService.start(this, takeOver = true) }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    ServerService.start(this)
                }
                handler.postDelayed({ refresh() }, 300)
            }
        }.start()
    }

    // ---------- Activity ----------

    private fun buildActivity(): View {
        actChipAll = button("All my phones") { activityAll = true; loadWebViews(force = false); refresh() }
        actChipPhone = button("This phone") { activityAll = false; refresh() }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(4))
            addView(Ui.sectionTitle(this@MainActivity, "📝", "Activity"))
            addView(chips(actChipAll, actChipPhone))
        }
        logView = text("", 12.5f, Ui.MUTED).apply { typeface = Typeface.MONOSPACE }
        activityLocal = scrollPage(Ui.card(this).apply { addView(logView) })
        activityWeb = makeWeb()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
            addView(head)
            addView(activityLocal, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(activityWeb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    // ---------- Logs ----------

    private fun buildLogs(): View {
        statsView = text("", 13f, Ui.GREEN)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(4))
            addView(Ui.sectionTitle(this@MainActivity, "📒", "Run logs"))
            addView(statsView)
            addView(chips(
                button("This phone's logs") { startActivity(Intent(this@MainActivity, LogsActivity::class.java)) },
                button("Statistics") { startActivity(Intent(this@MainActivity, StatsActivity::class.java)) },
            ))
        }
        logsWebNote = note("").apply { setPadding(dp(18), dp(4), dp(18), dp(4)) }
        logsWeb = makeWeb()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
            addView(head)
            addView(logsWebNote)
            addView(logsWeb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun makeWeb(): WebView = WebView(this).apply {
        setBackgroundColor(Ui.BG)
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val base = AppSettings.relayUrl(this@MainActivity)
                return !request.url.toString().startsWith(base) // stay on the relay's pages only
            }
        }
    }

    /** Loads the shared account pages from the relay (all phones on this account). */
    private fun loadWebViews(force: Boolean) {
        if (!AppSettings.relayMode(this)) return
        val base = AppSettings.relayUrl(this).trimEnd('/')
        val key = AppSettings.activeKey(this)
        val theme = if (Ui.dark) "dark" else "light"
        val sig = "$base|$key|$theme"
        if (!force && sig == webLoadedFor) return
        webLoadedFor = sig
        val k = Uri.encode(key)
        activityWeb.loadUrl("$base/view#k=$k&tab=activity&theme=$theme")
        logsWeb.loadUrl("$base/view#k=$k&tab=runs&theme=$theme")
    }

    // ---------- Account ----------

    private fun buildAccount(): View {
        accountView = text("", 15f)
        val acc = card("👤", "Account", accountView, row(
            button("Change password") { LoginActivity.showChangePassword(this) },
            button("Log out", Ui.DANGER) {
                Auth.logout()
                startActivity(Intent(this, LoginActivity::class.java))
            },
        ))
        deviceInput = EditText(this).apply {
            setText(AppSettings.deviceName(this@MainActivity))
            hint = "e.g. Zaid's Redmi"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        val device = card("📱", "This phone", note("The name other phones on your account see in Activity and Logs."), deviceInput,
            button("Save name") {
                AppSettings.setDeviceName(this, deviceInput.text.toString())
                ServerService.restartIfRunning(this)
                Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
            })
        syncView = text("", 13.5f, Ui.MUTED)
        val sync = card("🔄", "Shared with your other phones", syncView,
            note("Sign in to the same account on another phone to see this phone's activity and run logs there " +
                "(Activity and Logs tabs → All my phones). Only one phone runs the account at a time."))
        return scrollPage(acc, device, sync)
    }

    // ---------- Settings ----------

    private fun buildSettings(): View {
        for ((id, label) in listOf("system" to "📱 Phone setting", "light" to "☀️ Light", "dark" to "🌙 Dark")) {
            themeChips[id] = button(label) {
                if (Ui.themeChoice(this) != id) { Ui.setThemeChoice(this, id); recreate() }
            }
        }
        val look = card("🎨", "Appearance", chips(themeChips["system"]!!, themeChips["light"]!!, themeChips["dark"]!!))

        for ((ms, label) in listOf(0L to "Never", 5 * 60_000L to "5 min", 15 * 60_000L to "15 min", 60 * 60_000L to "1 hour")) {
            lockChips[ms] = button(label) { Auth.setAutoLock(this, ms); refresh() }
        }
        val security = card("🔒", "Auto-lock", note("You stay signed in until you log out. Optionally ask for the password again after time away."),
            chips(lockChips[0L]!!, lockChips[5 * 60_000L]!!, lockChips[15 * 60_000L]!!, lockChips[60 * 60_000L]!!))

        controlStatus = text("")
        batteryStatus = text("")
        floatBtn = button("") {
            val on = !AppSettings.floatingButton(this)
            val svc = PhoneAccessibilityService.instance
            if (svc != null) svc.setFloatingButton(on) else AppSettings.setFloatingButton(this, on)
            refresh()
        }
        val perms = card("✋", "Permissions",
            text("Control", 14f, bold = true), controlStatus,
            row(button("Accessibility settings") { startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                button("App info") {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }),
            note("If the switch is greyed out: App info → ⋮ → Allow restricted settings, then try again."),
            text("Background", 14f, bold = true), batteryStatus,
            button("Allow unrestricted battery") {
                @Suppress("BatteryLife")
                startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            },
            text("Floating Stop button", 14f, bold = true),
            note("Tap to stop or resume Claude, hold to open the logs, drag to move."), floatBtn)

        urlInput = EditText(this).apply {
            hint = "https://phone.d-trade.online"
            setText(AppSettings.relayUrl(this@MainActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
        }
        keyInput = EditText(this).apply {
            hint = "Admin key (RELAY_KEY on the server)"
            setText(AppSettings.relayKey(this@MainActivity).also { shownKey = it })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine()
        }
        lockedView = text("", 13f, Ui.AMBER)
        saveRelayBtn = button("Save server settings", Ui.PRIMARY) {
            if (AppSettings.serverUser(this).isNotEmpty()) return@button
            AppSettings.setRelay(this, urlInput.text.toString(), keyInput.text.toString())
            ServerService.restartIfRunning(this)
            loadWebViews(force = true)
            Toast.makeText(this, if (AppSettings.relayMode(this)) "Using your server" else "Using Cloudflare quick tunnel",
                Toast.LENGTH_SHORT).show()
        }
        newKeyBtn = button("Make a new Cloudflare secret key") {
            AppSettings.newSecret(this)
            ServerService.restartIfRunning(this)
            Toast.makeText(this, "New key made. Update the connector URL in Claude.", Toast.LENGTH_LONG).show()
        }
        val server = card("🏠", "Your server",
            note("Your relay, e.g. https://phone.d-trade.online. Leave the key empty to use a free Cloudflare address instead."),
            urlInput, keyInput, lockedView, saveRelayBtn, newKeyBtn)

        updateView = text("Installed version ${Updater.installedVersion(this)}", 13f, Ui.MUTED)
        installBtn = button("Update now", Ui.PRIMARY) { startUpdate() }.apply { visibility = View.GONE }
        autoBtn = button("") { Updater.setAutoCheck(this, !Updater.autoCheck(this)); refresh() }
        val updates = card("✨", "App updates", updateView,
            row(button("Check for updates") { checkForUpdate(manual = true) }, installBtn), autoBtn,
            note("Updates come from github.com/${Updater.REPO}. A running server starts again by itself after the update."))

        return scrollPage(look, security, perms, server, updates)
    }

    // ---------- refresh ----------

    private fun refresh() {
        val relay = AppSettings.relayMode(this)
        val serverUser = AppSettings.serverUser(this)
        val isServerUser = serverUser.isNotEmpty()
        val name = (Auth.user ?: "there").replaceFirstChar { it.uppercase() }
        heroTitle.text = "Hi, $name 👋"

        // Home
        val running = ServerService.running
        startStop.text = if (running) "■ Stop server" else "▶ Start server"
        startStop.tag = if (running) Ui.DANGER else Ui.PRIMARY
        Ui.styleButton(startStop)
        serverStatus.text = when {
            !running -> "⚪ Stopped"
            ServerService.isOnline() -> "🟢 Online — Claude can connect"
            else -> "⏳ ${ServerService.statusText()}"
        }
        val controlOn = PhoneAccessibilityService.instance != null
        setupHint.visibility = if (controlOn) View.GONE else View.VISIBLE
        setupHint.text = "👉 Turn on control first: Settings → Permissions."
        val url = if (ServerService.isOnline()) ServerService.connectorUrl(this) else null
        urlView.text = url ?: "—"
        copyBtn.visibility = if (url != null) View.VISIBLE else View.GONE
        controlState.text = when {
            Control.stopped -> "■ Stopped by you — Claude's phone actions are refused until you resume."
            Control.active() -> "● Claude is working right now"
            else -> "😴 Claude is idle"
        }
        stopBtn.text = if (Control.stopped) "▶ Resume Claude" else "■ Stop Claude now"
        stopBtn.tag = if (Control.stopped) Ui.PRIMARY else Ui.DANGER
        Ui.styleButton(stopBtn)

        // Activity
        fun chip(b: Button, on: Boolean) { b.tag = if (on) Ui.PRIMARY else null; Ui.styleButton(b) }
        actChipAll.visibility = if (relay) View.VISIBLE else View.GONE
        val showAll = relay && activityAll
        chip(actChipAll, showAll); chip(actChipPhone, !showAll)
        activityWeb.visibility = if (showAll) View.VISIBLE else View.GONE
        activityLocal.visibility = if (showAll) View.GONE else View.VISIBLE
        if (!showAll) logView.text = ActivityLog.text(120)

        // Logs
        logsWeb.visibility = if (relay) View.VISIBLE else View.GONE
        logsWebNote.text = if (relay) "All phones on this account:" else
            "Set up your server (Settings → Your server) to see the logs of all your phones here."
        if (relay && (current == "activity" || current == "logs")) loadWebViews(force = false)

        // Account
        accountView.text = "Signed in as ${Auth.user ?: "-"}" + (if (Auth.role == "server") " · family account" else " · admin (this phone)")
        syncView.text = when {
            !relay -> "Not shared: set up your server first (Settings → Your server)."
            !running -> "Start the server to share this phone's activity and logs."
            Sync.lastError != null -> "⚠️ Sharing problem: ${Sync.lastError}"
            Sync.lastOk > 0 -> "✅ Shared · last upload ${((System.currentTimeMillis() - Sync.lastOk) / 1000)} s ago"
            else -> "⏳ Sharing starts in a few seconds…"
        }

        // Settings
        val theme = Ui.themeChoice(this)
        themeChips.forEach { (k, b) -> chip(b, k == theme) }
        lockChips.forEach { (k, b) -> chip(b, k == Auth.autoLockMs) }
        controlStatus.text = if (controlOn) "✅ On" else "❌ Off — turn on \"Phone MCP control\" under Downloaded/Installed apps"
        val pm = getSystemService(PowerManager::class.java)
        batteryStatus.text = if (pm.isIgnoringBatteryOptimizations(packageName)) "✅ Unrestricted"
            else "⚠️ Restricted — the phone may stop the server in the background"
        floatBtn.text = if (AppSettings.floatingButton(this)) "Hide floating Stop button" else "Show floating Stop button"
        urlInput.isEnabled = !isServerUser
        keyInput.visibility = if (isServerUser) View.GONE else View.VISIBLE
        val savedKey = AppSettings.relayKey(this)
        if (!keyInput.hasFocus() && keyInput.text.toString() != savedKey && savedKey != shownKey) keyInput.setText(savedKey)
        shownKey = savedKey
        saveRelayBtn.visibility = if (isServerUser) View.GONE else View.VISIBLE
        newKeyBtn.visibility = if (isServerUser) View.GONE else View.VISIBLE
        lockedView.text = if (isServerUser) "🔒 Using $serverUser's key from the server. It can't be changed here — " +
            "sign in as admin to use the admin key." else ""
        lockedView.visibility = if (isServerUser) View.VISIBLE else View.GONE
        autoBtn.text = if (Updater.autoCheck(this)) "Automatic update check: on (every 6 h)" else "Automatic update check: off"
        if (unlocked() && !updating && latest == null && Updater.autoCheckDue(this) &&
            System.currentTimeMillis() - autoTriedAt > 10 * 60_000) {
            autoTriedAt = System.currentTimeMillis()
            checkForUpdate(manual = false)
        }

        if (System.currentTimeMillis() - statsAt > 30_000) {
            statsAt = System.currentTimeMillis()
            Thread {
                val (short, long) = try {
                    val today = RunStats.aggregate(1)
                    val all = RunStats.aggregate(0)
                    val s = "${today.optInt("runs")} runs · ${today.optInt("actions")} actions · ${today.optInt("action_errors")} errors · " +
                        RunStats.dur(today.optLong("total_ms"))
                    s to ("This phone, last 24 h: $s\nAll time: ${all.optInt("runs")} runs, ${all.optInt("completed")} completed, " +
                        "${all.optInt("actions")} actions, " + RunStats.dur(all.optLong("total_ms")))
                } catch (e: Exception) { "No runs yet" to "Statistics not available yet" }
                runOnUiThread { homeStats.text = short; statsView.text = long }
            }.start()
        }
    }

    // ---------- updates ----------

    private fun checkForUpdate(manual: Boolean) {
        if (updating) return
        updating = true
        if (manual) updateView.text = "Checking GitHub…"
        Thread {
            val cur = Updater.installedVersion(this)
            var text: String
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
