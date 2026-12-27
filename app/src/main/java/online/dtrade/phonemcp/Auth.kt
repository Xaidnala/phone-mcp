package online.dtrade.phonemcp

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * App login. Users live in private SharedPreferences with salted PBKDF2 password hashes.
 * On first start an "admin" user is created with the password 1234.
 * The session is saved on the phone, so it lasts until Log out (also across app restarts).
 * An optional auto-lock (Settings) asks for the password again after some minutes away.
 */
object Auth {
    const val DEFAULT_USER = "admin"
    private const val DEFAULT_PASSWORD = "1234"
    private const val PREFS = "auth"
    private const val ITERATIONS = 20_000
    /** Auto-lock time chosen in Settings; 0 = never lock (stay signed in until Log out). */
    @Volatile var autoLockMs = 0L
        private set
    private const val MAX_FAILS = 5
    private const val LOCKOUT_MS = 60 * 1000L
    private const val HISTORY_MAX = 30

    @Volatile var user: String? = null
        private set
    /** "admin" for the local account, "server" for a user signed in with a relay key. */
    @Volatile var role: String = "admin"
        private set
    @Volatile private var lastActive = 0L

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    @Volatile private var appCtx: Context? = null

    /** Restores a saved session (call early in every screen). */
    fun init(ctx: Context) {
        if (appCtx != null) return
        appCtx = ctx.applicationContext
        val p = prefs(ctx)
        autoLockMs = p.getLong("auto_lock_ms", 0L)
        val u = p.getString("session_user", null)
        if (u != null && user == null) {
            user = u
            role = p.getString("session_role", "admin") ?: "admin"
            lastActive = p.getLong("session_active", System.currentTimeMillis())
        }
    }

    fun setAutoLock(ctx: Context, ms: Long) {
        autoLockMs = ms
        prefs(ctx).edit().putLong("auto_lock_ms", ms).apply()
    }

    private fun saveSession() {
        val c = appCtx ?: return
        prefs(c).edit().putString("session_user", user).putString("session_role", role)
            .putLong("session_active", lastActive).apply()
    }

    private fun users(ctx: Context): JSONObject =
        try { JSONObject(prefs(ctx).getString("users", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }

    /** Creates the admin user (password 1234) if there are no users yet. */
    fun ensureAdmin(ctx: Context) {
        if (users(ctx).length() > 0) return
        val u = JSONObject().put(DEFAULT_USER, newRecord(DEFAULT_PASSWORD, "admin"))
        prefs(ctx).edit().putString("users", u.toString()).apply()
    }

    private fun newRecord(password: String, role: String): JSONObject {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return JSONObject()
            .put("salt", hex(salt))
            .put("hash", hex(hash(password, salt)))
            .put("role", role)
            .put("changed", System.currentTimeMillis())
    }

    private fun hash(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, ITERATIONS, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun matches(rec: JSONObject, password: String): Boolean {
        val salt = unhex(rec.optString("salt"))
        return MessageDigest.isEqual(hash(password, salt), unhex(rec.optString("hash")))
    }

    /** Milliseconds left before another login attempt is allowed (0 when allowed). */
    fun lockoutLeft(ctx: Context): Long =
        (prefs(ctx).getLong("lock_until", 0L) - System.currentTimeMillis()).coerceAtLeast(0L)

    sealed class Result {
        object Ok : Result()
        data class Wrong(val triesLeft: Int) : Result()
        data class Locked(val ms: Long) : Result()
    }

    fun login(ctx: Context, name: String, password: String): Result {
        ensureAdmin(ctx)
        val left = lockoutLeft(ctx)
        if (left > 0) return Result.Locked(left)
        val key = name.trim().lowercase()
        val rec = users(ctx).optJSONObject(key)
        val ok = rec != null && matches(rec, password)
        addHistory(ctx, key, ok)
        val p = prefs(ctx)
        if (ok) {
            p.edit().putInt("fails", 0).putLong("lock_until", 0L).apply()
            user = key
            role = rec?.optString("role", "admin") ?: "admin"
            lastActive = System.currentTimeMillis()
            appCtx = ctx.applicationContext
            saveSession()
            return Result.Ok
        }
        val fails = p.getInt("fails", 0) + 1
        return if (fails >= MAX_FAILS) {
            p.edit().putInt("fails", 0).putLong("lock_until", System.currentTimeMillis() + LOCKOUT_MS).apply()
            Result.Locked(LOCKOUT_MS)
        } else {
            p.edit().putInt("fails", fails).apply()
            Result.Wrong(MAX_FAILS - fails)
        }
    }

    /** True when [name] is an account stored on this phone (e.g. admin). */
    fun isLocalUser(ctx: Context, name: String) = users(ctx).has(name.trim().lowercase())

    /** Counts a wrong server sign-in like a wrong password (same lockout). */
    fun serverFailed(ctx: Context, name: String): Result {
        addHistory(ctx, name.trim().lowercase(), false)
        val p = prefs(ctx)
        val fails = p.getInt("fails", 0) + 1
        return if (fails >= MAX_FAILS) {
            p.edit().putInt("fails", 0).putLong("lock_until", System.currentTimeMillis() + LOCKOUT_MS).apply()
            Result.Locked(LOCKOUT_MS)
        } else {
            p.edit().putInt("fails", fails).apply()
            Result.Wrong(MAX_FAILS - fails)
        }
    }

    /** Signs in a relay-server user whose name and key the server confirmed. */
    fun serverSignedIn(ctx: Context, name: String) {
        addHistory(ctx, name, true)
        prefs(ctx).edit().putInt("fails", 0).putLong("lock_until", 0L).apply()
        user = name
        role = "server"
        lastActive = System.currentTimeMillis()
        appCtx = ctx.applicationContext
        saveSession()
    }

    fun changePassword(ctx: Context, old: String, new: String): String? {
        if (role == "server") return "Server users sign in with their key, which can't be changed."
        val name = user ?: return "Not signed in."
        val all = users(ctx)
        val rec = all.optJSONObject(name) ?: return "Unknown user."
        if (!matches(rec, old)) return "The current password is wrong."
        if (new.length < 4) return "The new password must have at least 4 characters."
        all.put(name, newRecord(new, rec.optString("role", "admin")))
        prefs(ctx).edit().putString("users", all.toString()).apply()
        return null
    }

    fun logout() {
        user = null
        appCtx?.let { prefs(it).edit().remove("session_user").remove("session_role").apply() }
    }

    /** True while signed in (and, if auto-lock is on, not away for longer than that). */
    fun isUnlocked(): Boolean {
        if (user == null) return false
        if (autoLockMs > 0 && System.currentTimeMillis() - lastActive > autoLockMs) { logout(); return false }
        return true
    }

    private var savedAt = 0L
    fun touch() {
        if (user == null) return
        lastActive = System.currentTimeMillis()
        if (autoLockMs > 0 && lastActive - savedAt > 15_000) { savedAt = lastActive; saveSession() }
    }

    private fun addHistory(ctx: Context, name: String, ok: Boolean) {
        val arr = history(ctx)
        val out = JSONArray().put(JSONObject().put("t", System.currentTimeMillis()).put("user", name.take(40)).put("ok", ok))
        for (i in 0 until minOf(arr.length(), HISTORY_MAX - 1)) out.put(arr.get(i))
        prefs(ctx).edit().putString("history", out.toString()).apply()
    }

    /** Sign-in attempts, newest first. */
    fun history(ctx: Context): JSONArray =
        try { JSONArray(prefs(ctx).getString("history", "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
}

/** An activity that needs the owner to be signed in. It shows the login page when locked. */
abstract class SecureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        Ui.init(this)
        super.onCreate(savedInstanceState)
        Auth.ensureAdmin(this)
        Auth.init(this)
    }

    override fun onResume() {
        super.onResume()
        if (!Auth.isUnlocked()) {
            window.decorView.alpha = 0f
            startActivity(Intent(this, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP))
        } else {
            window.decorView.alpha = 1f
            Auth.touch()
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        Auth.touch()
    }

    override fun onPause() {
        Auth.touch()
        super.onPause()
    }

    /** Lets subclasses skip work that shows private data while the login page is up. */
    protected fun unlocked() = Auth.isUnlocked()
}
