package online.dtrade.phonemcp

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
import android.widget.TextView
import android.widget.Toast
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** The sign-in page shown over any locked screen of the app. */
class LoginActivity : Activity() {

    private lateinit var userInput: EditText
    private lateinit var passInput: EditText
    private lateinit var serverInput: EditText
    private lateinit var message: TextView
    private lateinit var signIn: Button

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep the login page and what is behind it out of screenshots and the recents preview.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        Auth.ensureAdmin(this)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(80), dp(28), dp(28))
            setBackgroundColor(Color.parseColor("#101418"))
        }
        col.addView(TextView(this).apply {
            text = "Phone MCP"
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        col.addView(TextView(this).apply {
            text = "Sign in to manage the server, logs and statistics"
            textSize = 14f
            setTextColor(Color.parseColor("#AAB4BE"))
            setPadding(0, dp(6), 0, dp(28))
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.parseColor("#1B232B")) }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        card.addView(label("Username"))
        userInput = EditText(this).apply {
            setText(AppSettings.lockedUser(this@LoginActivity).ifEmpty { Auth.DEFAULT_USER })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(Color.WHITE)
            setSingleLine()
        }
        card.addView(userInput)
        card.addView(label("Password (or your key, for a server user)"))
        passInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.WHITE)
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, action, ev ->
                if (action == EditorInfo.IME_ACTION_DONE || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { submit(); true } else false
            }
        }
        card.addView(passInput)
        card.addView(label("Server (for server users)"))
        serverInput = EditText(this).apply {
            setText(AppSettings.relayUrl(this@LoginActivity).ifEmpty { DEFAULT_SERVER })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(Color.WHITE)
            textSize = 13f
            setSingleLine()
            val locked = AppSettings.lockedUser(this@LoginActivity).isNotEmpty()
            isEnabled = !locked
        }
        card.addView(serverInput)
        signIn = Button(this).apply {
            text = "Sign in"
            isAllCaps = false
            setOnClickListener { submit() }
        }
        card.addView(signIn)
        message = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#FF7675"))
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(message)
        col.addView(card)

        col.addView(TextView(this).apply {
            text = "Locks itself after ${Auth.AUTO_LOCK_MS / 60000} minutes away. " +
                "The floating Stop button keeps working while the app is locked."
            textSize = 12f
            setTextColor(Color.parseColor("#7F8A94"))
            setPadding(0, dp(18), 0, 0)
        })
        setContentView(col)
        passInput.requestFocus()
    }

    private fun label(s: String) = TextView(this).apply {
        text = s
        textSize = 13f
        setTextColor(Color.parseColor("#AAB4BE"))
        setPadding(0, dp(8), 0, 0)
    }

    private fun submit() {
        val name = userInput.text.toString().trim()
        val pass = passInput.text.toString()
        if (name.isBlank() || pass.isEmpty()) { message.text = "Enter the username and password or key."; return }
        val left = Auth.lockoutLeft(this)
        if (left > 0) { message.text = "Too many wrong tries. Try again in ${(left + 999) / 1000} seconds."; return }
        signIn.isEnabled = false
        message.text = ""
        val server = serverInput.text.toString().trim().trimEnd('/')
        Thread {
            val r: Auth.Result = if (Auth.isLocalUser(this, name)) {
                Auth.login(this, name, pass)
            } else {
                serverLogin(server, name, pass.trim())
            }
            runOnUiThread {
                signIn.isEnabled = true
                when (r) {
                    is Auth.Result.Ok -> finish()
                    is Auth.Result.Wrong -> {
                        passInput.setText("")
                        if (message.text.isNullOrEmpty())
                            message.text = "Wrong username, password or key. ${r.triesLeft} tries left."
                    }
                    is Auth.Result.Locked -> {
                        passInput.setText("")
                        message.text = "Too many wrong tries. Try again in ${(r.ms + 999) / 1000} seconds."
                    }
                }
            }
        }.start()
    }

    /** Checks a server user's name and key with the relay; on success the key is locked on this phone. */
    private fun serverLogin(server: String, name: String, key: String): Auth.Result {
        val locked = AppSettings.lockedUser(this)
        if (locked.isNotEmpty() && !locked.equals(name, ignoreCase = true)) {
            runOnUiThread { message.text = "This phone is assigned to $locked. Only that user (or the local admin) can sign in." }
            return Auth.Result.Wrong(0)
        }
        if (!server.startsWith("https://") && !server.startsWith("http://")) {
            runOnUiThread { message.text = "Enter the server address, e.g. $DEFAULT_SERVER" }
            return Auth.Result.Wrong(0)
        }
        return try {
            val body = JSONObject().put("name", name).put("key", key).toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url("$server/api/login").post(body).build()
            OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build().newCall(req).execute().use { resp ->
                if (resp.code == 200) {
                    val canonical = JSONObject(resp.body?.string() ?: "{}").optString("name", name)
                    val keyChanged = AppSettings.relayKey(this) != key || AppSettings.relayUrl(this) != server
                    AppSettings.setRelay(this, server, key)
                    AppSettings.setLockedUser(this, canonical)
                    Auth.serverSignedIn(this, canonical)
                    if (keyChanged && ServerService.running) {
                        ServerService.stop(this)
                        Thread.sleep(800)
                        ServerService.start(this)
                    }
                    Auth.Result.Ok
                } else if (resp.code == 401 || resp.code == 403) {
                    Auth.serverFailed(this, name)
                } else {
                    runOnUiThread { message.text = "The server answered HTTP ${resp.code}. Is the relay up to date?" }
                    Auth.Result.Wrong(0)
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

        /** Dialog to change the signed-in user's password. */
        fun showChangePassword(ctx: Context) {
            val dp = { v: Int -> (v * ctx.resources.displayMetrics.density).toInt() }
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
            AlertDialog.Builder(ctx)
                .setTitle("Change password for ${Auth.user ?: "-"}")
                .setView(col)
                .setPositiveButton("Change") { _, _ ->
                    val err = when {
                        new1.text.toString() != new2.text.toString() -> "The new passwords do not match."
                        else -> Auth.changePassword(ctx, old.text.toString(), new1.text.toString())
                    }
                    Toast.makeText(ctx, err ?: "Password changed", Toast.LENGTH_LONG).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }
}
