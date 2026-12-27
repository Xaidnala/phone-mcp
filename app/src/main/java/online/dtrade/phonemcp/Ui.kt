package online.dtrade.phonemcp

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The app's look: warm, light and friendly. Cream background, white rounded cards,
 * teal for actions, coral for stop/danger, sunny yellow accents.
 */
object Ui {
    val BG = Color.parseColor("#FFF7EE")
    val BG_ALT = Color.parseColor("#FBEFE2")
    val CARD = Color.WHITE
    val TEXT = Color.parseColor("#2D2A32")
    val MUTED = Color.parseColor("#6E6878")
    val HINT = Color.parseColor("#A9A2B0")
    val TEAL = Color.parseColor("#14A38B")
    val TEAL_SOFT = Color.parseColor("#E2F6F1")
    val CORAL = Color.parseColor("#F0654A")
    val CORAL_SOFT = Color.parseColor("#FDE8E3")
    val SUN = Color.parseColor("#FFC145")
    val SUN_SOFT = Color.parseColor("#FFF1CF")
    val GREEN = Color.parseColor("#1E9E6A")
    val BLUE = Color.parseColor("#3B6FE0")
    val LINE = Color.parseColor("#F0E4D7")

    const val PRIMARY = "primary"
    const val DANGER = "danger"
    const val HEADER = "header"

    /** Maps the colors the screens used on the old dark theme to the light theme. */
    fun color(hex: String): Int = when (hex.uppercase()) {
        "#FFFFFF" -> TEXT
        "#AAB4BE", "#7F8A94" -> MUTED
        "#D0D6DC" -> Color.parseColor("#4A4552")
        "#101418" -> BG
        "#141A20" -> BG_ALT
        "#1B232B" -> CARD
        "#26313B" -> LINE
        "#9FD5A8", "#00B894" -> GREEN
        "#FF9F7F", "#E17055", "#FF7675" -> CORAL
        "#FDCB6E", "#F5C26B" -> Color.parseColor("#B7791F")
        "#74B9FF", "#0984E3" -> BLUE
        "#A29BFE" -> Color.parseColor("#7B61FF")
        "#E67E22" -> Color.parseColor("#D9731A")
        "#7FDBFF" -> Color.parseColor("#127F8C")
        else -> Color.parseColor(hex)
    }

    fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    fun rounded(fill: Int, radiusDp: Int, ctx: Context, stroke: Int? = null) = GradientDrawable().apply {
        cornerRadius = dp(ctx, radiusDp).toFloat()
        setColor(fill)
        if (stroke != null) setStroke(dp(ctx, 1), stroke)
    }

    fun card(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, 18), dp(ctx, 16), dp(ctx, 18), dp(ctx, 16))
        background = rounded(CARD, 22, ctx)
        elevation = dp(ctx, 2).toFloat()
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(0, dp(ctx, 8), 0, dp(ctx, 8)) }
    }

    fun styleButton(b: Button) {
        val ctx = b.context
        val (fill, text) = when (b.tag) {
            PRIMARY -> TEAL to Color.WHITE
            DANGER -> CORAL to Color.WHITE
            else -> TEAL_SOFT to Color.parseColor("#0E7A68")
        }
        b.isAllCaps = false
        b.setTextColor(text)
        b.textSize = 15f
        b.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        b.stateListAnimator = null
        b.minHeight = dp(ctx, 48)
        b.setPadding(dp(ctx, 18), dp(ctx, 10), dp(ctx, 18), dp(ctx, 10))
        b.background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#22000000")), rounded(fill, 24, ctx), null)
        val lp = b.layoutParams as? ViewGroup.MarginLayoutParams
        if (lp != null) { lp.setMargins(dp(ctx, 2), dp(ctx, 5), dp(ctx, 6), dp(ctx, 5)); b.layoutParams = lp }
    }

    fun styleInput(e: EditText) {
        val ctx = e.context
        e.setTextColor(TEXT)
        e.setHintTextColor(HINT)
        e.background = rounded(Color.parseColor("#FFFBF6"), 14, ctx, LINE)
        e.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
        val lp = e.layoutParams as? ViewGroup.MarginLayoutParams
        if (lp != null) { lp.setMargins(0, dp(ctx, 4), 0, dp(ctx, 6)); e.layoutParams = lp }
    }

    /** Styles every button and text field under [root]. */
    fun styleTree(root: View) {
        when (root) {
            is Button -> styleButton(root)
            is EditText -> styleInput(root)
            is ViewGroup -> for (i in 0 until root.childCount) styleTree(root.getChildAt(i))
        }
    }

    /** Light status/navigation bars with dark icons, to match the cream background. */
    fun lightBars(a: Activity) {
        a.window.statusBarColor = BG
        a.window.navigationBarColor = BG
        @Suppress("DEPRECATION")
        a.window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    }

    /** Big friendly header: round emoji badge, title and subtitle. */
    fun hero(ctx: Context, emoji: String, title: String, subtitle: String): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(ctx, 6), 0, dp(ctx, 10))
            addView(TextView(ctx).apply {
                text = emoji
                textSize = 30f
                gravity = Gravity.CENTER
                background = rounded(SUN_SOFT, 30, ctx)
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 60), dp(ctx, 60)).apply { rightMargin = dp(ctx, 14) }
            })
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(ctx).apply {
                    text = title
                    textSize = 26f
                    setTextColor(TEXT)
                    typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
                })
                addView(TextView(ctx).apply {
                    text = subtitle
                    textSize = 14f
                    setTextColor(MUTED)
                })
            })
        }

    /** Section title inside a card, with an emoji in a soft round badge. */
    fun sectionTitle(ctx: Context, emoji: String, title: String): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(ctx, 6))
            addView(TextView(ctx).apply {
                text = emoji
                textSize = 18f
                gravity = Gravity.CENTER
                background = rounded(TEAL_SOFT, 18, ctx)
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 36)).apply { rightMargin = dp(ctx, 10) }
            })
            addView(TextView(ctx).apply {
                text = title
                textSize = 18f
                setTextColor(TEXT)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            })
        }

    fun emojiFor(title: String): String {
        val t = title.lowercase()
        return when {
            "account" in t -> "👤"
            "statistic" in t -> "📊"
            "update" in t -> "✨"
            "claude" in t -> "🤖"
            "permission" in t -> "✋"
            "background" in t -> "🔋"
            "your server" in t || "fixed address" in t -> "🏠"
            "server" in t -> "🚀"
            "activity" in t -> "📝"
            else -> "⭐"
        }
    }

    /**
     * Turns a flat column (header, content, header, content…) into friendly cards:
     * every view tagged [HEADER] starts a new card with an emoji title.
     */
    fun intoCards(ctx: Context, flat: LinearLayout, top: List<View>): LinearLayout {
        val out = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 16), dp(ctx, 18), dp(ctx, 16), dp(ctx, 28))
            setBackgroundColor(BG)
        }
        top.forEach { out.addView(it) }
        val kids = (0 until flat.childCount).map { flat.getChildAt(it) }
        flat.removeAllViews()
        var card: LinearLayout? = null
        for (v in kids) {
            if (v.tag == HEADER && v is TextView) {
                val title = v.text.toString().replace(Regex("^\\d+\\.\\s*"), "")
                card = card(ctx).also { it.addView(sectionTitle(ctx, emojiFor(title), title)); out.addView(it) }
            } else if (card != null) {
                card.addView(v)
            } else {
                out.addView(v)
            }
        }
        return out
    }
}
