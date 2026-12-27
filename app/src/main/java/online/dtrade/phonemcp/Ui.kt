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
    var BG = 0; private set
    var BG_ALT = 0; private set
    var CARD = 0; private set
    var TEXT = 0; private set
    var MUTED = 0; private set
    var HINT = 0; private set
    var TEAL = 0; private set
    var TEAL_SOFT = 0; private set
    var TEAL_ON_SOFT = 0; private set
    var CORAL = 0; private set
    var CORAL_SOFT = 0; private set
    var SUN = 0; private set
    var SUN_SOFT = 0; private set
    var GREEN = 0; private set
    var BLUE = 0; private set
    var LINE = 0; private set
    var INPUT = 0; private set
    var AMBER = 0; private set
    var LINK = 0; private set
    var dark = false; private set

    private fun c(s: String) = Color.parseColor(s)

    init { apply(false) }

    private fun apply(d: Boolean) {
        dark = d
        if (!d) {
            BG = c("#FFF7EE"); BG_ALT = c("#FBEFE2"); CARD = Color.WHITE; TEXT = c("#2D2A32"); MUTED = c("#6E6878")
            HINT = c("#A9A2B0"); TEAL = c("#14A38B"); TEAL_SOFT = c("#E2F6F1"); TEAL_ON_SOFT = c("#0E7A68")
            CORAL = c("#F0654A"); CORAL_SOFT = c("#FDE8E3"); SUN = c("#FFC145"); SUN_SOFT = c("#FFF1CF")
            GREEN = c("#1E9E6A"); BLUE = c("#3B6FE0"); LINE = c("#F0E4D7"); INPUT = c("#FFFBF6")
            AMBER = c("#B7791F"); LINK = c("#127F8C")
        } else {
            BG = c("#15171C"); BG_ALT = c("#1C1F26"); CARD = c("#22262E"); TEXT = c("#ECEAF0"); MUTED = c("#A7A2B0")
            HINT = c("#6F6A78"); TEAL = c("#22B89C"); TEAL_SOFT = c("#183A35"); TEAL_ON_SOFT = c("#8BE8D5")
            CORAL = c("#FF7A5E"); CORAL_SOFT = c("#3A221E"); SUN = c("#FFC145"); SUN_SOFT = c("#3A3220")
            GREEN = c("#4CD39A"); BLUE = c("#86A8FF"); LINE = c("#2E333C"); INPUT = c("#1A1D23")
            AMBER = c("#F2B84B"); LINK = c("#6FD3E0")
        }
    }

    /** "system", "light" or "dark" (Settings). */
    fun themeChoice(ctx: Context): String =
        ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getString("theme", "system") ?: "system"

    fun setThemeChoice(ctx: Context, v: String) {
        ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putString("theme", v).apply()
    }

    /** Picks light or dark colors; on an Activity also sets the matching system theme (dialogs, menus). Call before super.onCreate. */
    fun init(ctx: Context) {
        val night = (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val d = when (themeChoice(ctx)) { "dark" -> true; "light" -> false; else -> night }
        apply(d)
        if (ctx is Activity) ctx.setTheme(
            if (d) android.R.style.Theme_DeviceDefault_NoActionBar else android.R.style.Theme_DeviceDefault_Light_NoActionBar
        )
    }

    const val PRIMARY = "primary"
    const val DANGER = "danger"
    const val HEADER = "header"

    /** Maps the colors the screens used on the old dark theme to the light theme. */
    fun color(hex: String): Int = when (hex.uppercase()) {
        "#FFFFFF" -> TEXT
        "#AAB4BE", "#7F8A94" -> MUTED
        "#D0D6DC" -> if (dark) c("#C9C5D1") else c("#4A4552")
        "#101418" -> BG
        "#141A20" -> BG_ALT
        "#1B232B" -> CARD
        "#26313B" -> LINE
        "#9FD5A8", "#00B894" -> GREEN
        "#FF9F7F", "#E17055", "#FF7675" -> CORAL
        "#FDCB6E", "#F5C26B" -> AMBER
        "#74B9FF", "#0984E3" -> BLUE
        "#A29BFE" -> if (dark) c("#A99BFF") else c("#7B61FF")
        "#E67E22" -> if (dark) c("#F39C4A") else c("#D9731A")
        "#7FDBFF" -> LINK
        else -> c(hex)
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
            else -> TEAL_SOFT to TEAL_ON_SOFT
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
        e.background = rounded(INPUT, 14, ctx, LINE)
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

    /** Status/navigation bars that match the background (dark icons on light, light icons on dark). */
    fun lightBars(a: Activity, navColor: Int = BG) {
        a.window.statusBarColor = BG
        a.window.navigationBarColor = navColor
        @Suppress("DEPRECATION")
        a.window.decorView.systemUiVisibility = if (dark) 0 else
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
