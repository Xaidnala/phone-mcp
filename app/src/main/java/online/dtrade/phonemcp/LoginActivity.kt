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

/** The sign-in page shown over any locked screen of the app. */
class LoginActivity : Activity() {

    private lateinit var userInput: EditText
    private lateinit var passInput: EditText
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
            setText(Auth.DEFAULT_USER)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(Color.WHITE)
            setSingleLine()
        }
        card.addView(userInput)
        card.addView(label("Password"))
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
        val name = userInput.text.toString()
        val pass = passInput.text.toString()
        if (name.isBlank() || pass.isEmpty()) { message.text = "Enter the username and password."; return }
        signIn.isEnabled = false
        message.text = ""
        Thread {
            val r = Auth.login(this, name, pass)
            runOnUiThread {
                signIn.isEnabled = true
                when (r) {
                    is Auth.Result.Ok -> finish()
                    is Auth.Result.Wrong -> {
                        passInput.setText("")
                        message.text = "Wrong username or password. ${r.triesLeft} tries left."
                    }
                    is Auth.Result.Locked -> {
                        passInput.setText("")
                        message.text = "Too many wrong tries. Try again in ${(r.ms + 999) / 1000} seconds."
                    }
                }
            }
        }.start()
    }

    /** Back on the login page leaves the app instead of revealing the locked screen. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }

    companion object {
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
