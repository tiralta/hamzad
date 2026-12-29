package com.velora.multiclone

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat

/**
 * Base of the 0.2.8 screens opened from the home screen (کلون‌های من، آمار و گزارش‌ها،
 * پاکسازی، تنظیمات پیشرفته، امنیت، اعلان‌ها): black with the gold art at the top, a header
 * (title + back arrow on the right, RTL), and a scrolling column of gold-edged panels — the
 * same look as the home screen. Subclasses fill [content] in [build] (called on every resume).
 */
abstract class HzScreen : AppCompatActivity() {
    lateinit var content: LinearLayout
    lateinit var root: FrameLayout
    private var asking = false
    abstract val titleRes: Int

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        forceRtl()
        window.setBackgroundDrawable(HomeBackdropDrawable(resources))
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.BLACK
        window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        GlassFx.install(this)
        root = FrameLayout(this).apply { fitsSystemWindows = true; layoutDirection = View.LAYOUT_DIRECTION_RTL }
        // 0.2.32: the gold art shows through the glass panels; only a light dim for long lists
        root.addView(View(this).apply { setBackgroundColor(Color.argb(30, 0, 0, 0)) }, FrameLayout.LayoutParams(-1, -1))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(header(), LinearLayout.LayoutParams(-1, dp(64)))
        val scroll = scrollContainer()
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), dp(14), dp(28)) }
        scroll.addView(content, ViewGroup.LayoutParams(-1, -2))
        col.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(col, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        if (AppLock.needed(this)) {
            root.visibility = View.INVISIBLE
            if (!asking) { asking = AppLock.ask(this); if (!asking) AppLock.markUnlocked() }
            if (asking) return
        }
        root.visibility = View.VISIBLE
        content.removeAllViews()
        build()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == AppLock.REQUEST) { asking = false; if (resultCode == RESULT_OK) AppLock.markUnlocked() else finishAffinity() }
    }

    abstract fun build()

    /**
     * The container that scrolls [content]. A framework ScrollView measures its child with
     * UNSPECIFIED *and the viewport height as a size hint* (API 23+); a wrap_content
     * RecyclerView under it takes the hint as its height and lays out only one screen of items.
     * Screens that hold such a list override this with a NestedScrollView (hint 0, every item
     * laid out), as the home grid does (0.2.16, [CopiesActivity]).
     */
    protected open fun scrollContainer(): FrameLayout =
        ScrollView(this).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER }

    private fun header(): View {
        val h = FrameLayout(this).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR }
        val back = ImageButton(this).apply {
            setImageResource(R.drawable.hz_ic_arrow_right)
            // 0.2.32: a small round glass button with a gold rim (liquid press via GlassFx)
            background = GoldEdgeDrawable(radiusDp = 24f, strokeDp = 1f, shadowDp = 0f)
            contentDescription = getString(R.string.back)
            setPadding(dp(13), dp(13), dp(13), dp(13))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener { finish() }
        }
        h.addView(back, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.RIGHT or Gravity.CENTER_VERTICAL).apply { rightMargin = dp(14) })
        val t = text(getString(titleRes), 22f, bold = true).apply {
            includeFontPadding = true; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(HzGold.dp(10f), 0f, 0f, Color.argb(110, 240, 190, 80))
        }
        HzGold.goldText(t)
        // RTL: the title sits right of centre, next to the back button (the header frame is LTR)
        t.maxWidth = resources.displayMetrics.widthPixels - dp(100)
        h.addView(t, FrameLayout.LayoutParams(-2, -2, Gravity.RIGHT or Gravity.CENTER_VERTICAL).apply { rightMargin = dp(72) })
        return h
    }

    // ---- small builders, all in the home screen's style ----

    fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    fun text(s: CharSequence, sp: Float, bold: Boolean = false, color: Int = Color.WHITE): TextView = TextView(this).apply {
        text = s
        textSize = sp
        setTextColor(color)
        typeface = ResourcesCompat.getFont(this@HzScreen, if (bold) R.font.vazirmatn_bold else R.font.vazirmatn_regular)
        includeFontPadding = false
        gravity = Gravity.START
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        textDirection = View.TEXT_DIRECTION_ANY_RTL
        setLineSpacing(0f, 1.25f)
    }

    val dim get() = getColor(R.color.hz_text_dim)

    /** A gold-edged glass panel added to [content]; returns its inner column. */
    fun panel(topMarginDp: Int = 10): LinearLayout {
        val p = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GoldEdgeDrawable(radiusDp = 24f)
            setPadding(dp(18), dp(12), dp(18), dp(15))
        }
        content.addView(p, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(topMarginDp) })
        return p
    }

    /** Section title with the gold accent bar of the home screen («برنامه‌های من»). */
    fun section(title: CharSequence) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(View(this).apply {
            background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(HzGold.LIGHT, HzGold.MID, HzGold.DEEP)).apply { cornerRadius = HzGold.dp(2f) }
        }, LinearLayout.LayoutParams(dp(4), dp(20)).apply { marginEnd = dp(10) })
        row.addView(text(title, 16f, bold = true, color = getColor(R.color.hz_text)).apply { includeFontPadding = true },
            LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20); leftMargin = dp(6); rightMargin = dp(6) })
    }

    fun note(s: CharSequence, into: LinearLayout = content) {
        into.addView(text(s, 13f, color = dim), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10); leftMargin = dp(6); rightMargin = dp(6) })
    }

    /**
     * One row: icon (right), title + optional subtitle, optional trailing view (left). Clickable
     * when [onClick] is given (≥ 56 dp high).
     */
    fun row(into: LinearLayout, icon: Drawable?, title: CharSequence, subtitle: CharSequence? = null,
            trailing: View? = null, onClick: (() -> Unit)? = null): View {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(0, dp(6), 0, dp(6))
        }
        if (icon != null) r.addView(ImageView(this).apply { setImageDrawable(icon); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
            LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(title, 16f, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        if (subtitle != null) col.addView(text(subtitle, 13f, color = dim), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        r.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        if (trailing != null) r.addView(trailing, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        if (onClick != null) {
            r.isClickable = true; r.isFocusable = true
            val tv = TypedValue(); theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
            r.setBackgroundResource(tv.resourceId)
            r.setOnClickListener { onClick() }
        }
        into.addView(r, LinearLayout.LayoutParams(-1, -2))
        return r
    }

    /** Small outlined gold pill button. */
    fun pill(label: CharSequence, onClick: () -> Unit): TextView = text(label, 14f).apply {
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        minHeight = dp(44); minWidth = dp(96)
        setPadding(dp(16), dp(9), dp(16), dp(9))
        includeFontPadding = true
        background = GoldEdgeDrawable(radiusDp = 22f, strokeDp = 1f, edgeAlpha = 220, shadowDp = 0f)
        isClickable = true; isFocusable = true
        setOnClickListener { onClick() }
    }

    /** Big filled gold pill button added to [into]. */
    fun goldButton(into: LinearLayout, label: CharSequence, onClick: () -> Unit): TextView {
        val b = text(label, 16f, bold = true, color = getColor(R.color.hz_on_gold)).apply {
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            background = GoldPillDrawable()
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }
        b.includeFontPadding = true
        into.addView(b, LinearLayout.LayoutParams(-1, dp(64)).apply { topMargin = dp(14) })
        LiquidPress.attach(b, depth = 0.8f)
        return b
    }

    fun appIcon(pkg: String): Drawable? =
        runCatching { packageManager.getApplicationIcon(pkg) }.getOrElse { getDrawable(R.mipmap.ic_launcher) }

    fun gold(icon: Int): Drawable? = getDrawable(icon)

    /** 0.2.32: the gold glass switch ([HzSwitch], springy knob), driven by its row. */
    fun goldSwitch(on: Boolean, enabled: Boolean = true): HzSwitch =
        HzSwitch(this).apply {
            isChecked = on; isEnabled = enabled; isClickable = false; isFocusable = false
            jumpDrawablesToCurrentState()
        }
}
