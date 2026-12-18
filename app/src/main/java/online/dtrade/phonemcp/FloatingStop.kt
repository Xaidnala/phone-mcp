package online.dtrade.phonemcp

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * A small draggable button drawn over every app (an accessibility overlay, so no
 * extra permission is needed). Tap: stop / resume Claude. Long-press: open the logs.
 * It hides itself while Claude taps, swipes or takes a screenshot, so it never
 * gets in the way and never shows up in the logged screenshots.
 */
class FloatingStop(private val svc: AccessibilityService) {

    private val main = Handler(Looper.getMainLooper())
    private val wm = svc.getSystemService(WindowManager::class.java)
    private var view: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private val ticker = object : Runnable {
        override fun run() { render(); main.postDelayed(this, 1500) }
    }
    private val onControl: () -> Unit = { main.post { render() } }

    private fun dp(v: Int) = (v * svc.resources.displayMetrics.density).toInt()

    fun show() {
        main.post {
            if (view != null) return@post
            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = AppSettings.floatX(svc)
                y = AppSettings.floatY(svc, dp(260))
            }
            val v = TextView(svc).apply {
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                elevation = dp(6).toFloat()
            }
            v.setOnTouchListener(DragOrClick())
            try {
                wm.addView(v, p)
                view = v
                params = p
                Control.listeners.add(onControl)
                render()
                main.postDelayed(ticker, 1500)
            } catch (e: Exception) {
                ActivityLog.add("Floating button failed: ${e.message}")
            }
        }
    }

    fun remove() {
        main.post {
            main.removeCallbacks(ticker)
            Control.listeners.remove(onControl)
            view?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            view = null
        }
    }

    private fun render() {
        val v = view ?: return
        val (label, color, alpha) = when {
            Control.stopped -> Triple("▶  Resume Claude", "#E67E22", 1f)
            Control.active() -> Triple("■  Stop Claude", "#D63031", 1f)
            else -> Triple("●  Claude idle", "#2D3436", 0.75f)
        }
        v.text = label
        v.alpha = alpha
        v.background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(Color.parseColor(color))
            setStroke(dp(1), Color.parseColor("#55FFFFFF"))
        }
    }

    /** Hide the button (and let touches pass through) while [block] runs. Call from a background thread. */
    fun <T> hiddenWhile(block: () -> T): T {
        if (view == null) return block()
        setShown(false)
        try {
            Thread.sleep(70)
            return block()
        } finally {
            setShown(true)
        }
    }

    private fun setShown(shown: Boolean) {
        if (Looper.myLooper() == Looper.getMainLooper()) return
        val latch = CountDownLatch(1)
        main.post {
            try {
                val v = view
                val p = params
                if (v != null && p != null) {
                    v.visibility = if (shown) View.VISIBLE else View.GONE
                    p.flags = if (shown) p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    else p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    wm.updateViewLayout(v, p)
                }
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }
        latch.await(500, TimeUnit.MILLISECONDS)
    }

    private inner class DragOrClick : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var downAt = 0L
        private var dragging = false

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val p = params ?: return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = p.x; startY = p.y
                    downAt = System.currentTimeMillis()
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && (abs(dx) > dp(10) || abs(dy) > dp(10))) dragging = true
                    if (dragging) {
                        p.x = (startX + dx).toInt().coerceAtLeast(0)
                        p.y = (startY + dy).toInt().coerceAtLeast(0)
                        try { wm.updateViewLayout(v, p) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        AppSettings.setFloatPos(svc, p.x, p.y)
                    } else if (System.currentTimeMillis() - downAt > 600) {
                        openLogs()
                    } else {
                        Control.toggle()
                    }
                }
            }
            return true
        }
    }

    private fun openLogs() {
        try {
            svc.startActivity(Intent(svc, LogsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            ActivityLog.add("Could not open logs: ${e.message}")
        }
    }
}
