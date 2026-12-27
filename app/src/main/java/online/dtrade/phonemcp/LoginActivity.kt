package online.dtrade.phonemcp

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The sign-in page shown over any locked screen of the app.
 *
 * Two kinds of account:
 *  - the local admin (stored on this phone), which uses the admin key from Settings;
 *  - server users (created on the relay's /admin page): name + password (new users start
 *    with 1234). The relay answers with that user's permanent key, which the phone then
 *    connects with. Each account keeps its own key, so switching users never mixes them up.
 */
class LoginActivity : Activity() {

    private lateinit var userInput: EditText
    private lateinit var passInput: EditText
    private lateinit var serverInput: EditText
    private lateinit var message: TextView
    private lateinit var signIn: Button

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        Ui.init(this)
        super.onCreate(savedInstanceState)
        // Keep the login page and what is behind it out of screenshots and the recents preview.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        Auth.ensureAdmin(this)
        Auth.init(this)
        Ui.lightBars(this)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(48), dp(22), dp(28))
            setBackgroundColor(Ui.BG)
        }
        col.addView(TextView(this).apply {
            text = "📱"
            textSize = 46f
            gravity = Gravity.CENTER
            background = Ui.rounded(Ui.SUN_SOFT, 48, this@LoginActivity)
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96)).apply { gravity = Gravity.CENTER_HORIZONTAL }
        })
        col.addView(TextView(this).apply {
            text = "Welcome back!"
            textSize = 28f
            gravity = Gravity.CENTER
            setTextColor(Ui.TEXT)
            typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
            setPadding(0, dp(16), 0, dp(4))
        })
        col.addView(TextView(this).apply {
            text = "Sign in to Phone MCP"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Ui.MUTED)
            setPadding(0, 0, 0, dp(20))
        })

        val card = Ui.card(this)
        card.addView(label("Your name"))
        userInput = EditText(this).apply {
            setText(AppSettings.serverUser(this@LoginActivity).ifEmpty { Auth.DEFAULT_USER })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
        }
        card.addView(userInput)
        card.addView(label("Password"))
        passInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "New users start with 1234"
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, action, ev ->
                if (action == EditorInfo.IME_ACTION_DONE || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { submit(); true } else false
            }
        }
        card.addView(passInput)
        card.addView(label("Server (for family members' accounts)"))
        serverInput = EditText(this).apply {
            setText(AppSettings.relayUrl(this@LoginActivity).ifEmpty { DEFAULT_SERVER })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            textSize = 14f
            setSingleLine()
        }
        card.addView(serverInput)
        signIn = Button(this).apply {
            text = "Sign in"
            tag = Ui.PRIMARY
            setOnClickListener { submit() }
        }
        card.addView(signIn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        message = TextView(this).apply {
            textSize = 14f
            setTextColor(Ui.CORAL)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(message)
        col.addView(card)

        col.addView(TextView(this).apply {
            text = "🔒 You stay signed in until you log out. " +
                "The floating Stop button works even when you're signed out."
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Ui.MUTED)
            setPadding(dp(8), dp(16), dp(8), 0)
        })
        Ui.styleTree(col)
        setContentView(ScrollView(this).apply { setBackgroundColor(Ui.BG); isFillViewport = true; addView(col) })
        passInput.requestFocus()
    }

    private fun label(s: String) = TextView(this).apply {
        text = s
        textSize = 14f
        setTextColor(Ui.MUTED)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(2), dp(8), 0, 0)
    }

    private fun submit() {
        val name = userInput.text.toString().trim()
        val pass = passInput.text.toString()
        if (name.isBlank() || pass.isEmpty()) { message.text = "Enter your name and password."; return }
        val left = Auth.lockoutLeft(this)
        if (left > 0) { message.text = "Too many wrong tries. Try again in ${(left + 999) / 1000} seconds."; return }
        signIn.isEnabled = false
        message.text = ""
        val server = serverInput.text.toString().trim().trimEnd('/')
        Thread {
            val r: Auth.Result = if (Auth.isLocalUser(this, name)) localLogin(name, pass) else serverLogin(server, name, pass)
            runOnUiThread {
                signIn.isEnabled = true
                when (r) {
                    is Auth.Result.Ok -> finish()
                    is Auth.Result.Wrong -> {
                        passInput.setText("")
                        if (message.text.isNullOrEmpty())
                            message.text = "Wrong name or password. ${r.triesLeft} tries left."
                    }
                    is Auth.Result.Locked -> {
                        passInput.setText("")
                        message.text = "Too many wrong tries. Try again in ${(r.ms + 999) / 1000} seconds."
                    }
                }
            }
        }.start()
    }

    /** The local admin: the phone goes back to the admin's own key. */
    private fun localLogin(name: String, pass: String): Auth.Result {
        val r = Auth.login(this, name, pass)
        if (r is Auth.Result.Ok && AppSettings.serverUser(this).isNotEmpty()) {
            AppSettings.clearServerSession(this)
            runOnUiThread { ServerService.restartIfRunning(this) }
        }
        return r
    }

    /** A server user: the relay checks name + password and returns that user's key. */
    private fun serverLogin(server: String, name: String, pass: String): Auth.Result {
        if (!server.startsWith("https://") && !server.startsWith("http://")) {
            runOnUiThread { message.text = "Enter the server address, e.g. $DEFAULT_SERVER" }
            return Auth.Result.Wrong(0)
        }
        return try {
            val body = JSONObject().put("name", name).put("password", pass).toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url("$server/api/login").post(body).build()
            OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build().newCall(req).execute().use { resp ->
                when (resp.code) {
                    200 -> {
                        val j = JSONObject(resp.body?.string() ?: "{}")
                        val canonical = j.optString("name", name)
                        val key = j.optString("key")
                        if (key.isEmpty()) {
                            runOnUiThread { message.text = "The server didn't send a key. Update the relay." }
                            return Auth.Result.Wrong(0)
                        }
                        val changed = AppSettings.serverUser(this) != canonical || AppSettings.serverKey(this) != key ||
                            AppSettings.relayUrl(this) != server
                        AppSettings.setRelayUrl(this, server)
                        AppSettings.setServerSession(this, canonical, key)
                        Auth.serverSignedIn(this, canonical)
                        if (changed) runOnUiThread { ServerService.restartIfRunning(this) }
                        if (j.optBoolean("pw_default")) runOnUiThread {
                            Toast.makeText(this, "Tip: you're still using the default password 1234. Change it on the main screen.",
                                Toast.LENGTH_LONG).show()
                        }
                        Auth.Result.Ok
                    }
                    401, 403 -> Auth.serverFailed(this, name)
                    else -> {
                        runOnUiThread { message.text = "The server answered HTTP ${resp.code}. Is the relay up to date?" }
                        Auth.Result.Wrong(0)
                    }
                }
            }
        } catch (e: Exception) {
            runOnUiThread { message.text = "Can't reach the server: ${e.message}" }
            Auth.Result.Wrong(0)
        }
    }

    /** Back on the login page leaves the app instead of revealing the locked screen. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }

    companion object {
        const val DEFAULT_SERVER = "https://phone.d-trade.online"

        /** Dialog to change the signed-in user's password (on the phone, or on the server for server users). */
        fun showChangePassword(ctx: Context) {
            val dp = { v: Int -> Ui.dp(ctx, v) }
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(8), dp(20), 0)
            }
            fun field(hint: String) = EditText(ctx).apply {
                this.hint = hint
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setSingleLine()
            }
            val old = field("Current password")
            val new1 = field("New password")
            val new2 = field("New password again")
            col.addView(old); col.addView(new1); col.addView(new2)
            Ui.styleTree(col)
            AlertDialog.Builder(ctx)
                .setTitle("Change password for ${Auth.user ?: "-"}")
                .setView(col)
                .setPositiveButton("Change") { _, _ ->
                    val o = old.text.toString(); val n = new1.text.toString()
                    if (n != new2.text.toString()) {
                        Toast.makeText(ctx, "The new passwords do not match.", Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    if (Auth.role != "server") {
                        Toast.makeText(ctx, Auth.changePassword(ctx, o, n) ?: "Password changed", Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    val name = Auth.user ?: return@setPositiveButton
                    val server = AppSettings.relayUrl(ctx)
                    Thread {
                        val msg = try {
                            val body = JSONObject().put("name", name).put("old", o).put("new", n).toString()
                                .toRequestBody("application/json".toMediaType())
                            val req = Request.Builder().url("$server/api/password").post(body).build()
                            OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build().newCall(req).execute().use { r ->
                                if (r.code == 200) "Password changed"
                                else JSONObject(r.body?.string() ?: "{}").optString("error", "HTTP ${r.code}")
                            }
                        } catch (e: Exception) { "Can't reach the server: ${e.message}" }
                        (ctx as? Activity)?.runOnUiThread { Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show() }
                    }.start()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }
}
