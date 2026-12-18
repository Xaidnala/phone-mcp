package online.dtrade.phonemcp

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Does the actual work on the phone: screenshots, gestures, typing, buttons.
 * All public methods are blocking and must be called from a background thread.
 *
 * Coordinates used by the AI are in "image pixels": screenshots are scaled so
 * their width is IMAGE_WIDTH, and every x/y is multiplied back up to real
 * screen pixels here.
 */
class PhoneAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PhoneAccessibilityService? = null
            private set

        const val IMAGE_WIDTH = 720
    }

    private val shotExecutor = Executors.newSingleThreadExecutor()
    private var lastShotAt = 0L

    private var floating: FloatingStop? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        RunLog.init(this)
        floating = FloatingStop(this).also { if (AppSettings.floatingButton(this)) it.show() }
    }

    /** Shows or hides the floating Stop button (setting from the app). */
    fun setFloatingButton(on: Boolean) {
        AppSettings.setFloatingButton(this, on)
        if (on) floating?.show() else floating?.remove()
    }

    private fun <T> overlayHidden(block: () -> T): T {
        val f = floating
        return if (f != null) f.hiddenWhile(block) else block()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        floating?.remove()
        instance = null
        super.onDestroy()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        floating?.remove()
        instance = null
        return super.onUnbind(intent)
    }

    // ---------- screen geometry ----------

    private fun realMetrics(): DisplayMetrics {
        val dm = getSystemService(DisplayManager::class.java)
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(m)
        return m
    }

    /** Real screen pixels per image pixel. */
    fun scale(): Float = realMetrics().widthPixels.toFloat() / IMAGE_WIDTH

    fun imageSize(): Pair<Int, Int> {
        val m = realMetrics()
        val s = m.widthPixels.toFloat() / IMAGE_WIDTH
        return Pair(IMAGE_WIDTH, (m.heightPixels / s).toInt())
    }

    private fun toReal(v: Float): Float = v * scale()

    // ---------- screenshot ----------

    /** Returns JPEG bytes of the current screen, scaled to IMAGE_WIDTH wide. */
    fun screenshotJpeg(quality: Int = 70): ByteArray {
        // Android allows roughly one accessibility screenshot per second.
        val wait = 1100 - (System.currentTimeMillis() - lastShotAt)
        if (wait > 0) Thread.sleep(wait)

        val latch = CountDownLatch(1)
        var bitmap: Bitmap? = null
        var error: String? = null

        overlayHidden {
        takeScreenshot(Display.DEFAULT_DISPLAY, shotExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                try {
                    val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    bitmap = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                } catch (e: Exception) {
                    error = e.message
                } finally {
                    result.hardwareBuffer.close()
                    latch.countDown()
                }
            }

            override fun onFailure(errorCode: Int) {
                error = "screenshot failed (code $errorCode)"
                latch.countDown()
            }
        })

        latch.await(8, TimeUnit.SECONDS)
        }
        if (latch.count > 0) throw IllegalStateException("screenshot timed out")
        lastShotAt = System.currentTimeMillis()
        val full = bitmap ?: throw IllegalStateException(error ?: "screenshot failed")

        val h = (full.height * (IMAGE_WIDTH.toFloat() / full.width)).toInt()
        val small = Bitmap.createScaledBitmap(full, IMAGE_WIDTH, h, true)
        if (small !== full) full.recycle()
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, quality, out)
        small.recycle()
        return out.toByteArray()
    }

    // ---------- gestures ----------

    private fun runGesture(g: GestureDescription, timeoutMs: Long): Boolean = overlayHidden {
        runGestureNow(g, timeoutMs)
    }

    private fun runGestureNow(g: GestureDescription, timeoutMs: Long): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok = true; latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                ok = false; latch.countDown()
            }
        }, null)
        if (!sent) return false
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return ok
    }

    fun tap(x: Float, y: Float, durationMs: Long = 60): Boolean {
        val p = Path().apply { moveTo(toReal(x), toReal(y)) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, durationMs.coerceIn(1, 10_000)))
            .build()
        return runGesture(g, durationMs + 3000)
    }

    fun doubleTap(x: Float, y: Float): Boolean {
        val rx = toReal(x); val ry = toReal(y)
        val p1 = Path().apply { moveTo(rx, ry) }
        val p2 = Path().apply { moveTo(rx, ry) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0, 40))
            .addStroke(GestureDescription.StrokeDescription(p2, 140, 40))
            .build()
        return runGesture(g, 3000)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 300): Boolean {
        val p = Path().apply {
            moveTo(toReal(x1), toReal(y1))
            lineTo(toReal(x2), toReal(y2))
        }
        val d = durationMs.coerceIn(1, 10_000)
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, d))
            .build()
        return runGesture(g, d + 3000)
    }

    // ---------- screen on / unlock ----------

    /** Turns the screen on and swipes the lock screen away when there is no PIN/pattern. */
    fun wakeScreen(): String {
        val pm = getSystemService(android.os.PowerManager::class.java)
        val km = getSystemService(android.app.KeyguardManager::class.java)
        if (!pm.isInteractive) {
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "phonemcp:wake"
            )
            wl.acquire(5000)
            Thread.sleep(800)
        }
        if (km.isKeyguardLocked) {
            if (km.isDeviceSecure) {
                return "Screen is on but the phone is locked with a PIN/pattern/fingerprint — it must be unlocked by hand."
            }
            val (w, h) = imageSize()
            swipe(w / 2f, h * 0.9f, w / 2f, h * 0.3f, 300)
            Thread.sleep(700)
            if (km.isKeyguardLocked) return "Screen is on, but the lock screen did not go away."
        }
        return "Screen is on and unlocked."
    }

    // ---------- buttons ----------

    fun pressKey(key: String): Boolean {
        val action = when (key.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "recent_apps" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock_screen" -> GLOBAL_ACTION_LOCK_SCREEN
            "enter" -> return pressEnter()
            else -> throw IllegalArgumentException("unknown key: $key")
        }
        return performGlobalAction(action)
    }

    private fun focusedInput(): AccessibilityNodeInfo? =
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun pressEnter(): Boolean {
        val node = focusedInput() ?: return false
        return node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    // ---------- typing ----------

    fun typeText(text: String, append: Boolean, enter: Boolean): String {
        val node = focusedInput()
            ?: return "No text field is focused. Tap a text field first, then type."
        val current = if (append) (node.text?.toString() ?: "") else ""
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, current + text)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) return "The focused field did not accept text."
        if (enter) pressEnter()
        return "Typed ${text.length} characters."
    }

    // ---------- apps ----------

    fun launchApp(pkg: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivity(intent)
        return true
    }

    fun listApps(): List<Pair<String, String>> {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(i, 0)
            .map { Pair(it.loadLabel(packageManager).toString(), it.activityInfo.packageName) }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    fun currentApp(): String = rootInActiveWindow?.packageName?.toString() ?: "unknown"

    // ---------- UI tree ----------

    /** Visible text and clickable elements, with centres in image pixels. */
    fun describeScreen(maxItems: Int = 250): String {
        val s = scale()
        val sb = StringBuilder()
        var count = 0
        val roots = try {
            windows.mapNotNull { it.root }
        } catch (e: Exception) {
            listOfNotNull(rootInActiveWindow)
        }.ifEmpty { listOfNotNull(rootInActiveWindow) }

        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || count >= maxItems || depth > 40) return
            if (n.isVisibleToUser) {
                val text = n.text?.toString()?.trim().orEmpty()
                val desc = n.contentDescription?.toString()?.trim().orEmpty()
                val interesting = text.isNotEmpty() || desc.isNotEmpty() ||
                        n.isClickable || n.isEditable || n.isCheckable
                if (interesting) {
                    val r = Rect(); n.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) {
                        val cx = (r.centerX() / s).toInt(); val cy = (r.centerY() / s).toInt()
                        val flags = buildList {
                            if (n.isClickable) add("clickable")
                            if (n.isEditable) add("editable")
                            if (n.isCheckable) add(if (n.isChecked) "checked" else "unchecked")
                            if (n.isScrollable) add("scrollable")
                        }.joinToString(",")
                        val label = listOf(text, desc).filter { it.isNotEmpty() }.distinct()
                            .joinToString(" / ").take(80)
                        val cls = n.className?.toString()?.substringAfterLast('.') ?: ""
                        sb.append("($cx,$cy) $cls")
                        if (label.isNotEmpty()) sb.append(" \"").append(label).append('"')
                        if (flags.isNotEmpty()) sb.append(" [").append(flags).append(']')
                        sb.append('\n')
                        count++
                    }
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        roots.forEach { walk(it, 0) }
        if (count == 0) sb.append("No readable elements (games usually draw everything themselves — use a screenshot).\n")
        return sb.toString()
    }
}
