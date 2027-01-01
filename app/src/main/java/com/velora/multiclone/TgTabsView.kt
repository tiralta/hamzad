package com.velora.multiclone

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.velora.multiclone.core.PersianDigits
import com.velora.multiclone.core.TgHomeRules

/**
 * 0.2.50 folder tabs of the messenger-style home («همه», then the user's folders), after Telegram
 * Android's folder strip (behaviour and proportions only, own code): 48 dp high, medium 15 sp
 * titles, the selected one in the accent colour with a 3 dp rounded indicator under its title that
 * slides to the tapped tab; an unread pill after a title when there is a count (none today: the app
 * has no per-copy notification count, so nothing is shown). Scrolls sideways when the tabs are wider
 * than the screen; right to left.
 */
class TgTabsView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : HorizontalScrollView(context, attrs) {
    private val strip = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        setPadding(dp(6f).toInt(), 0, dp(6f).toInt(), 0)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ContextCompat.getColor(context, R.color.tg_accent) }
    private val path = Path()
    private val rect = RectF()
    private var tabs: List<TgHomeRules.Tab> = emptyList()
    private var indLeft = 0f
    private var indRight = 0f
    private var anim: ValueAnimator? = null

    /** The tab shown now (index into the last [setTabs] list). */
    var selected = 0
        private set

    /** Called with the index of a tab the user tapped. */
    var onSelect: ((Int) -> Unit)? = null

    init {
        isHorizontalScrollBarEnabled = false
        isFillViewport = true
        overScrollMode = View.OVER_SCROLL_NEVER
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        setWillNotDraw(false)
        addView(strip, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    fun setTabs(list: List<TgHomeRules.Tab>, select: Int) {
        val sel = select.coerceIn(0, (list.size - 1).coerceAtLeast(0))
        val same = list.map { it.folderId to it.title } == tabs.map { it.folderId to it.title }
        tabs = list
        if (!same) {
            strip.removeAllViews()
            list.forEachIndexed { i, t -> strip.addView(makeTab(i, t)) }
        } else {
            list.forEachIndexed { i, t -> bindCount(strip.getChildAt(i), t) }
        }
        val moved = sel != selected || !same
        selected = sel
        paintTabs()
        if (moved) post { moveIndicator(animate = same); reveal(selected) }
    }

    fun select(i: Int) {
        if (i !in tabs.indices || i == selected) return
        selected = i
        paintTabs()
        moveIndicator(animate = true)
        reveal(i)
    }

    private fun makeTab(i: Int, t: TgHomeRules.Tab): View {
        val box = LinearLayout(context).apply {
            id = R.id.tg_tab
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumWidth = dp(48f).toInt()
            setPadding(dp(12.5f).toInt(), 0, dp(12.5f).toInt(), 0)
            isClickable = true
            isFocusable = true
            background = ContextCompat.getDrawable(context, R.drawable.hz_tg_icon_btn)
            setOnClickListener { if (i != selected) { select(i); onSelect?.invoke(i) } }
        }
        box.addView(TextView(context).apply {
            id = R.id.tg_tab_title
            text = t.title
            textSize = 15f
            maxLines = 1
            includeFontPadding = false
            typeface = ResourcesCompat.getFont(context, R.font.vazirmatn_medium)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        box.addView(TextView(context).apply {
            id = R.id.tg_tab_count
            textSize = 12f
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = dp(17.3f).toInt()
            setPadding(dp(5f).toInt(), 0, dp(5f).toInt(), 0)
            typeface = ResourcesCompat.getFont(context, R.font.vazirmatn_bold)
            visibility = View.GONE
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(17.3f).toInt()).apply { marginStart = dp(6f).toInt() })
        bindCount(box, t)
        return box
    }

    private fun bindCount(v: View?, t: TgHomeRules.Tab) {
        val c = v?.findViewById<TextView>(R.id.tg_tab_count) ?: return
        val title = v.findViewById<TextView>(R.id.tg_tab_title)
        if (t.unread <= 0) {
            c.visibility = View.GONE
            v.contentDescription = t.title
        } else {
            c.visibility = View.VISIBLE
            c.text = PersianDigits.toPersian(if (t.unread > 99) "99+" else t.unread.toString())
            c.background = ContextCompat.getDrawable(context, R.drawable.hz_tg_badge)
            c.setTextColor(ContextCompat.getColor(context, R.color.tg_on_accent))
            v.contentDescription = t.title + "، " + c.text
        }
        title?.text = t.title
    }

    private fun paintTabs() {
        val on = ContextCompat.getColor(context, R.color.tg_accent)
        val off = ContextCompat.getColor(context, R.color.tg_tab_off)
        for (i in 0 until strip.childCount) {
            val box = strip.getChildAt(i)
            box.isSelected = i == selected
            box.findViewById<TextView>(R.id.tg_tab_title)?.setTextColor(if (i == selected) on else off)
        }
    }

    /** Title bounds of tab [i] in this view's content coordinates. */
    private fun titleBounds(i: Int): Pair<Float, Float>? {
        val box = strip.getChildAt(i) ?: return null
        val title = box.findViewById<TextView>(R.id.tg_tab_title) ?: return null
        val l = strip.left + box.left + title.left.toFloat()
        return l to l + title.width
    }

    private fun moveIndicator(animate: Boolean) {
        val (l, r) = titleBounds(selected) ?: return
        anim?.cancel()
        if (!animate || indRight <= indLeft || !GlassFx.animationsOn()) {
            indLeft = l; indRight = r; invalidate(); return
        }
        val l0 = indLeft; val r0 = indRight
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                val f = va.animatedValue as Float
                indLeft = l0 + (l - l0) * f; indRight = r0 + (r - r0) * f
                invalidate()
            }
            start()
        }
    }

    private fun reveal(i: Int) {
        val box = strip.getChildAt(i) ?: return
        val target = (strip.left + box.left + box.width / 2 - width / 2).coerceAtLeast(0)
        smoothScrollTo(target, 0)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (anim?.isRunning != true) titleBounds(selected)?.let { (a, z) -> if (a != indLeft || z != indRight) { indLeft = a; indRight = z; postInvalidateOnAnimation() } }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (tabs.isEmpty() || indRight <= indLeft) return
        val h = height.toFloat()
        val ih = dp(3f)
        val pad = dp(2f)
        rect.set(indLeft - pad, h - ih, indRight + pad, h + ih)
        path.reset()
        path.addRoundRect(rect, ih, ih, Path.Direction.CW)
        canvas.save()
        canvas.clipRect(scrollX.toFloat(), 0f, scrollX + width.toFloat(), h)
        canvas.drawPath(path, paint)
        canvas.restore()
    }
}
