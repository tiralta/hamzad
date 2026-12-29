package com.velora.multiclone

import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.widget.TextView
import kotlin.math.min

/**
 * The 0.2.5 black-and-gold look (design/mockups/hamzad-home-v2.png), drawn in code so it is the
 * same on every Android version: gold-edged dark glass panels, the gold pill, the raised bottom
 * bar, the gold title. Colours were sampled from the mockup.
 */
object HzGold {
    val LIGHT = Color.parseColor("#FFF6DC8E")
    val MID = Color.parseColor("#FFE2B65A")
    val DEEP = Color.parseColor("#FFB98428")
    val DARK = Color.parseColor("#FF7A5216")
    val GREEN = Color.parseColor("#FF3FD96B")

    fun dp(v: Float) = v * Resources.getSystem().displayMetrics.density

    /** Gold gradient on a text (the big «همزاد», section titles). Call after the text is set. */
    fun goldText(tv: TextView, vertical: Boolean = true) {
        tv.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
            val h = (b - t).toFloat(); val w = (r - l).toFloat()
            (v as TextView).paint.shader = if (vertical)
                LinearGradient(0f, 0f, 0f, h, intArrayOf(LIGHT, MID, DEEP), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            else LinearGradient(0f, 0f, w, 0f, intArrayOf(DEEP, LIGHT, MID), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            v.invalidate()
        }
        tv.requestLayout()
    }
}

/**
 * 0.2.32 glass panel (owner mockup): frosted glass — the gold backdrop behind the panel blurred
 * (live RenderEffect on API 31+, a pre-blurred copy below), a translucent dark fill, fine grain,
 * a soft top sheen, a diagonal gloss that slides with the liquid press ([squish]), a bright
 * specular line along the top edge, a white→gold rim, a faint gold glow and a soft drop shadow.
 * Same constructor as the 0.2.5 gold-edged panel, so every screen that used it turned to glass.
 * [fill] = top/bottom of the tint gradient (made translucent so the backdrop shows through).
 */
open class GoldEdgeDrawable(
    val radiusDp: Float,
    private val strokeDp: Float = 1.2f,
    private val fillTop: Int = Color.argb(235, 22, 19, 14),
    private val fillBottom: Int = Color.argb(235, 8, 8, 8),
    private val edgeAlpha: Int = 255,
    private val shadowDp: Float = if (radiusDp >= 16f) 3f else 0f,
) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val noise = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = GlassFx.noiseShader(); alpha = 120 }
    internal val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF(); private val path = Path(); private val tmp = RectF()
    private val matrix = Matrix(); private val loc = IntArray(2)
    private var tint: Shader? = null; private var sheen: Shader? = null; private var rim: Shader? = null
    private var rimGlow: Shader? = null; private var bevel: Shader? = null; private var bottomLight: Shader? = null; private var reflect: Shader? = null
    private val inner = RectF()
    private var gloss: Shader? = null; private var glossAt = Float.NaN
    internal var blurNode: Any? = null
    internal var blurKey = Long.MIN_VALUE
    var pressed = false
    /** −1…1 while a liquid press squishes the view: the gloss and the top light slide with it. */
    var squish = 0f
        set(v) { if (field != v) { field = v; invalidateSelf() } }

    private fun a(c: Int, f: Float) = Color.argb((Color.alpha(c) * f).toInt().coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))

    override fun onBoundsChange(b: android.graphics.Rect) {
        super.onBoundsChange(b)
        if (b.isEmpty) return
        val s = HzGold.dp(strokeDp); val sh = HzGold.dp(shadowDp)
        val g = s * 2.6f // room for the rim's gold glow
        rect.set(b.left + g + sh * 0.5f, b.top + g, b.right - g - sh * 0.5f, b.bottom - g - sh)
        val r = min(HzGold.dp(radiusDp), min(rect.width(), rect.height()) / 2f)
        path.reset(); path.addRoundRect(rect, r, r, Path.Direction.CW)
        tint = LinearGradient(0f, rect.top, 0f, rect.bottom, a(fillTop, 0.64f), a(fillBottom, 0.78f), Shader.TileMode.CLAMP)
        sheen = LinearGradient(0f, rect.top, 0f, rect.top + rect.height() * 0.5f, Color.argb(34, 255, 250, 235), Color.argb(0, 255, 250, 235), Shader.TileMode.CLAMP)
        val e = edgeAlpha / 255f
        // rim (mockup): cool white light on the top-left edge, warm gold light along the bottom-right
        rim = LinearGradient(rect.left, rect.top, rect.right, rect.bottom,
            intArrayOf(Color.argb((190 * e).toInt(), 255, 252, 244), Color.argb((70 * e).toInt(), 235, 228, 214),
                Color.argb((45 * e).toInt(), 200, 160, 90), Color.argb((215 * e).toInt(), 246, 210, 120), Color.argb((255 * e).toInt(), 255, 214, 120)),
            floatArrayOf(0f, 0.3f, 0.55f, 0.82f, 1f), Shader.TileMode.CLAMP)
        // the gold light bleeding out of the bottom-right edge
        rimGlow = LinearGradient(rect.left, rect.top, rect.right, rect.bottom,
            intArrayOf(Color.argb(0, 255, 200, 100), Color.argb(0, 255, 200, 100), Color.argb((175 * e).toInt(), 255, 196, 90)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        // bevel: a thin inner light on the top-left, the glass's thickness
        bevel = LinearGradient(rect.left, rect.top, rect.left + rect.width() * 0.5f, rect.top + rect.height() * 0.9f,
            Color.argb((120 * e).toInt(), 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        // warm inner light along the bottom (thickness / caustic)
        bottomLight = LinearGradient(0f, rect.bottom, 0f, rect.bottom - rect.height() * 0.35f,
            Color.argb((64 * e).toInt(), 255, 200, 110), Color.argb(0, 255, 200, 110), Shader.TileMode.CLAMP)
        reflect = LinearGradient(0f, rect.top, 0f, rect.top + rect.height() * 0.55f,
            Color.argb(58, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        glossAt = Float.NaN
    }

    override fun draw(canvas: Canvas) {
        val b = bounds; if (b.isEmpty || rect.isEmpty) return
        val s = HzGold.dp(strokeDp)
        val r = min(HzGold.dp(radiusDp), min(rect.width(), rect.height()) / 2f)
        // soft drop shadow, outside the glass only
        if (shadowDp > 0f) {
            val sh = HzGold.dp(shadowDp)
            canvas.save()
            canvas.clipOutPath(path)
            fill.shader = null
            for (i in 1..3) {
                val g = sh * i / 3f
                fill.color = Color.argb(70 - i * 18, 0, 0, 0)
                tmp.set(rect.left - g * 0.5f, rect.top + g * 0.2f, rect.right + g * 0.5f, rect.bottom + g)
                canvas.drawRoundRect(tmp, r + g, r + g, fill)
            }
            canvas.restore()
        }
        canvas.save()
        canvas.clipPath(path)
        drawBackdrop(canvas)
        fill.color = Color.BLACK // opaque: a shader is modulated by the paint's alpha
        fill.shader = tint; canvas.drawRect(rect, fill)
        canvas.drawRect(rect, noise)
        fill.shader = sheen; canvas.drawRect(rect, fill)
        fill.shader = bottomLight; canvas.drawRect(rect, fill)
        // glossy reflection: a soft elliptical highlight on the upper part
        fill.shader = reflect
        tmp.set(rect.left - rect.width() * 0.1f + squish * rect.width() * 0.05f, rect.top - rect.height() * 0.45f,
            rect.right * 0.75f + rect.left * 0.25f, rect.top + rect.height() * 0.5f)
        canvas.drawOval(tmp, fill)
        // diagonal gloss band, slides with the squish
        val at = 0.34f + squish * 0.12f
        if (at != glossAt || gloss == null) {
            glossAt = at
            gloss = LinearGradient(rect.left, rect.top, rect.left + rect.width() * 0.75f, rect.top + rect.height() * 1.2f,
                intArrayOf(Color.argb(0, 255, 255, 255), Color.argb(if (pressed) 50 else 34, 255, 255, 255), Color.argb(0, 255, 255, 255)),
                floatArrayOf((at - 0.2f).coerceAtLeast(0f), at, (at + 0.14f).coerceAtMost(1f)), Shader.TileMode.CLAMP)
        }
        fill.shader = gloss; canvas.drawRect(rect, fill)
        if (pressed) { fill.shader = null; fill.color = Color.argb(34, 226, 182, 90); canvas.drawRect(rect, fill) }
        canvas.restore()
        // gold light bleeding out of the bottom-right edge (behind the rim)
        glow.strokeWidth = s * 6f
        glow.shader = rimGlow
        canvas.drawRoundRect(rect, r, r, glow)
        glow.strokeWidth = s * 2.6f
        canvas.drawRoundRect(rect, r, r, glow)
        glow.shader = null
        // rim
        edge.strokeWidth = s * 1.15f
        edge.shader = rim
        canvas.drawRoundRect(rect, r, r, edge)
        // inner bevel light (top-left)
        val bi = s * 1.9f
        inner.set(rect.left + bi, rect.top + bi, rect.right - bi, rect.bottom - bi)
        edge.strokeWidth = s * 0.9f
        edge.shader = bevel
        canvas.drawRoundRect(inner, (r - bi).coerceAtLeast(0f), (r - bi).coerceAtLeast(0f), edge)
        // specular line along the top edge (brightest a little left of centre, moves with the squish)
        val c = 0.42f - squish * 0.1f
        val x0 = rect.left + r * 0.7f; val x1 = rect.right - r * 0.7f
        if (x1 > x0) {
            edge.strokeWidth = s * 1.1f
            edge.shader = LinearGradient(x0, 0f, x1, 0f,
                intArrayOf(Color.argb(0, 255, 255, 255), Color.argb((200 * edgeAlpha / 255f).toInt(), 255, 253, 245), Color.argb(0, 255, 255, 255)),
                floatArrayOf(0f, c.coerceIn(0.1f, 0.9f), 1f), Shader.TileMode.CLAMP)
            canvas.drawLine(x0, rect.top + s * 0.2f, x1, rect.top + s * 0.2f, edge)
        }
        if (pressed) {
            glow.strokeWidth = s * 3f
            glow.color = Color.argb(80, 226, 182, 90)
            canvas.drawRoundRect(rect, r, r, glow)
        }
    }

    /** The backdrop behind this panel, blurred; only on screens painted with [HomeBackdropDrawable]. */
    private fun drawBackdrop(canvas: Canvas) {
        val host = callback as? android.view.View ?: return
        val root = host.rootView ?: return
        if (root.background !is HomeBackdropDrawable) return
        val w = root.width; val h = root.height
        if (w == 0 || h == 0) return
        host.getLocationInWindow(loc)
        val res = host.resources
        val sharp = HzBackdrop.sharp(res)
        if (sharp != null && android.os.Build.VERSION.SDK_INT >= 31) {
            HzBackdrop.cover(sharp.width, sharp.height, w, h, matrix)
            matrix.postTranslate(-loc[0].toFloat(), -loc[1].toFloat())
            val key = (loc[0].toLong() shl 40) xor (loc[1].toLong() shl 20) xor (bounds.width().toLong() shl 8) xor bounds.height().toLong() xor (w.toLong() shl 50)
            if (GlassBlur31.draw(this, canvas, sharp, matrix, bounds.right, bounds.bottom, key, HzGold.dp(18f))) return
        }
        val soft = HzBackdrop.soft(res) ?: return
        HzBackdrop.cover(soft.width, soft.height, w, h, matrix)
        matrix.postTranslate(-loc[0].toFloat(), -loc[1].toFloat())
        canvas.drawBitmap(soft, matrix, bitmapPaint)
    }

    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean {
        val p = state.contains(android.R.attr.state_pressed)
        if (p != pressed) { pressed = p; glossAt = Float.NaN; invalidateSelf(); return true }
        return false
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** The big gold pill of «ساخت کلون جدید»: metallic gold gradient + top highlight + glow. */
class GoldPillDrawable : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var pressed = false
    /** −1…1 while the liquid press squishes it: the glossy highlight slides (0.2.32). */
    var squish = 0f
        set(v) { if (field != v) { field = v; invalidateSelf() } }

    override fun draw(canvas: Canvas) {
        val b = bounds; if (b.isEmpty) return
        val inset = HzGold.dp(6f)
        val rect = RectF(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
        val r = rect.height() / 2
        // outer glow
        paint.shader = null
        for (i in 3 downTo 1) {
            paint.color = Color.argb(22 * i, 240, 190, 80)
            val g = HzGold.dp(2f * (4 - i))
            canvas.drawRoundRect(RectF(rect.left - g, rect.top - g, rect.right + g, rect.bottom + g), r + g, r + g, paint)
        }
        paint.color = Color.BLACK // opaque: a shader is modulated by the paint's alpha (the glow left it at 22)
        paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom,
            intArrayOf(Color.parseColor("#FFFBE7A8"), Color.parseColor("#FFEBC266"), Color.parseColor("#FFD29A3A"), Color.parseColor("#FFB57A22")),
            floatArrayOf(0f, 0.38f, 0.75f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(rect, r, r, paint)
        // glossy top highlight
        paint.shader = LinearGradient(0f, rect.top, 0f, rect.centerY(), Color.argb(110, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        val dx = squish * rect.width() * 0.06f
        val hi = RectF(rect.left + r * 0.4f + dx, rect.top + HzGold.dp(2f), rect.right - r * 0.4f + dx, rect.centerY())
        canvas.drawRoundRect(hi, hi.height() / 2, hi.height() / 2, paint)
        // 0.2.32: thin white rim on top, darker gold rim below (metal edge)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = HzGold.dp(1f)
        paint.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, Color.argb(200, 255, 250, 230), Color.argb(200, 140, 92, 24), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(rect, r, r, paint)
        paint.style = Paint.Style.FILL
        paint.shader = null
        if (pressed) { paint.color = Color.argb(50, 0, 0, 0); canvas.drawRoundRect(rect, r, r, paint) }
    }

    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean {
        val p = state.contains(android.R.attr.state_pressed)
        if (p != pressed) { pressed = p; invalidateSelf(); return true }
        return false
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * The round «+» (0.2.32, mockup): a soft gold halo, a thick polished gold ring, and dark glass
 * inside with a glossy highlight on its upper part.
 */
class GoldRingDrawable(private val ringDp: Float = 3f, private val fillColor: Int = Color.parseColor("#FF0C0A07")) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun draw(canvas: Canvas) {
        val b = bounds; if (b.isEmpty) return
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        val r = minOf(b.width(), b.height()) / 2f
        val ring = HzGold.dp(ringDp)
        paint.style = Paint.Style.FILL
        // halo
        paint.shader = RadialGradient(cx, cy, r, intArrayOf(Color.argb(230, 255, 210, 110), Color.argb(110, 255, 190, 80), Color.argb(0, 255, 190, 80)), floatArrayOf(0.74f, 0.86f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, paint)
        // ring: metallic gold, bright top-left and bottom-right
        val rr = r * 0.84f
        paint.shader = android.graphics.SweepGradient(cx, cy,
            intArrayOf(HzGold.MID, Color.parseColor("#FFFFF0C0"), HzGold.DEEP, HzGold.DARK, HzGold.MID, Color.parseColor("#FFFFE29A"), HzGold.DEEP, HzGold.MID),
            floatArrayOf(0f, 0.12f, 0.3f, 0.45f, 0.58f, 0.66f, 0.85f, 1f))
        canvas.drawCircle(cx, cy, rr, paint)
        // inner glass
        val ir = rr - ring
        paint.shader = RadialGradient(cx, cy - ir * 0.35f, ir * 1.2f, intArrayOf(Color.parseColor("#FF3A3122"), Color.parseColor("#FF15120D"), fillColor), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, ir, paint)
        // warm inner light at the bottom and gloss on top
        paint.shader = LinearGradient(0f, cy + ir, 0f, cy + ir * 0.2f, Color.argb(90, 255, 200, 100), Color.argb(0, 255, 200, 100), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, ir, paint)
        paint.shader = LinearGradient(0f, cy - ir, 0f, cy, Color.argb(110, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        canvas.drawOval(cx - ir * 0.75f, cy - ir * 0.95f, cx + ir * 0.75f, cy - ir * 0.05f, paint)
        // thin dark line inside the ring (depth)
        paint.style = Paint.Style.STROKE; paint.shader = null
        paint.strokeWidth = HzGold.dp(1f); paint.color = Color.argb(160, 40, 26, 6)
        canvas.drawCircle(cx, cy, ir, paint)
        paint.style = Paint.Style.FILL
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Bottom bar with the raised centre (خانه): dark glass, gold top edge that rises around the
 * centre item. [bumpDp] = how far the centre rises above the bar.
 */
class NavBarDrawable(private val bumpDp: Float = 18f, private val bumpWidthDp: Float = 140f) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val b = bounds; if (b.isEmpty) return
        val bump = HzGold.dp(bumpDp); val bw = HzGold.dp(bumpWidthDp)
        val top = b.top + bump; val cx = b.exactCenterX(); val r = HzGold.dp(26f)
        path.reset()
        path.moveTo(b.left.toFloat(), b.bottom.toFloat())
        path.lineTo(b.left.toFloat(), top + r)
        path.quadTo(b.left.toFloat(), top, b.left + r, top)
        path.lineTo(cx - bw / 2 - HzGold.dp(18f), top)
        path.cubicTo(cx - bw / 2, top, cx - bw / 2 + HzGold.dp(8f), b.top.toFloat(), cx - bw / 4, b.top.toFloat())
        path.lineTo(cx + bw / 4, b.top.toFloat())
        path.cubicTo(cx + bw / 2 - HzGold.dp(8f), b.top.toFloat(), cx + bw / 2, top, cx + bw / 2 + HzGold.dp(18f), top)
        path.lineTo(b.right - r, top)
        path.quadTo(b.right.toFloat(), top, b.right.toFloat(), top + r)
        path.lineTo(b.right.toFloat(), b.bottom.toFloat())
        path.close()
        fill.shader = LinearGradient(0f, b.top.toFloat(), 0f, b.bottom.toFloat(), Color.argb(250, 24, 20, 14), Color.argb(255, 6, 6, 6), Shader.TileMode.CLAMP)
        canvas.drawPath(path, fill)
        edge.strokeWidth = HzGold.dp(1.4f)
        edge.shader = LinearGradient(b.left.toFloat(), 0f, b.right.toFloat(), 0f,
            intArrayOf(HzGold.DARK, HzGold.MID, HzGold.LIGHT, HzGold.MID, HzGold.DARK), null, Shader.TileMode.CLAMP)
        canvas.drawPath(path, edge)
        // the glow under the raised centre
        fill.shader = RadialGradient(cx, b.top + bump, bw * 0.6f, Color.argb(70, 240, 190, 80), Color.argb(0, 240, 190, 80), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, b.top + bump, bw * 0.6f, fill)
        fill.shader = null
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * The small gold corner ribbon with a star on each copy card (top-left in the mockup). 0.2.33
 * (owner: «دقیق توی مستطیل بشینه، نزنه بیرون»): drawn over the whole card and clipped to the
 * card's own rounded rectangle just inside its rim (same geometry as the card's [GoldEdgeDrawable]
 * radiusDp / strokeDp / shadowDp), so nothing pokes outside the corner; the star sits at the
 * centre of the visible gold area.
 */
class CornerRibbonDrawable(
    private val radiusDp: Float = 18f,
    private val strokeDp: Float = 1.2f,
    private val shadowDp: Float = if (radiusDp >= 16f) 3f else 0f,
    private val legDp: Float = 28f,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val clip = Path()
    private val inner = RectF()
    private var starX = 0f; private var starY = 0f
    private var shader: Shader? = null

    override fun onBoundsChange(b: android.graphics.Rect) {
        super.onBoundsChange(b)
        if (b.isEmpty) return
        val st = HzGold.dp(strokeDp); val sh = HzGold.dp(shadowDp)
        val g = st * 2.6f // as GoldEdgeDrawable: room for the rim's gold glow
        inner.set(b.left + g + sh * 0.5f, b.top + g, b.right - g - sh * 0.5f, b.bottom - g - sh)
        val r0 = min(HzGold.dp(radiusDp), min(inner.width(), inner.height()) / 2f)
        // just inside the rim
        inner.inset(st, st)
        val r = (r0 - st).coerceAtLeast(0f)
        clip.reset(); clip.addRoundRect(inner, r, r, Path.Direction.CW)
        val leg = min(HzGold.dp(legDp), min(inner.width(), inner.height()))
        path.reset(); path.moveTo(inner.left, inner.top); path.lineTo(inner.left + leg, inner.top); path.lineTo(inner.left, inner.top + leg); path.close()
        shader = LinearGradient(inner.left, inner.top, inner.left + leg / 2, inner.top + leg / 2, HzGold.LIGHT, HzGold.DEEP, Shader.TileMode.CLAMP)
        // centre of the visible part (triangle minus the rounded-off corner), sampled
        var sx = 0.0; var sy = 0.0; var n = 0
        val steps = 48
        for (i in 0 until steps) for (j in 0 until steps) {
            val x = (i + 0.5f) / steps * leg; val y = (j + 0.5f) / steps * leg
            if (x + y > leg) continue
            if (x < r && y < r && (x - r) * (x - r) + (y - r) * (y - r) > r * r) continue
            sx += x; sy += y; n++
        }
        val c = if (n > 0) (sx / n).toFloat() else leg * 0.3f
        starX = inner.left + c; starY = inner.top + (if (n > 0) (sy / n).toFloat() else leg * 0.3f)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds; if (b.isEmpty || inner.isEmpty) return
        val save = canvas.save()
        canvas.clipPath(clip)
        paint.shader = shader
        canvas.drawPath(path, paint)
        // five-point star, centred in the visible gold
        val R = HzGold.dp(4.0f); val r = R * 0.45f
        val star = Path()
        for (i in 0 until 10) {
            val ang = Math.toRadians((-90 + i * 36).toDouble())
            val rad = if (i % 2 == 0) R else r
            val x = starX + (rad * Math.cos(ang)).toFloat(); val y = starY + R * 0.1f + (rad * Math.sin(ang)).toFloat()
            if (i == 0) star.moveTo(x, y) else star.lineTo(x, y)
        }
        star.close()
        paint.shader = null; paint.color = Color.parseColor("#FF1A1206")
        canvas.drawPath(star, paint)
        canvas.restoreToCount(save)
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Black screen background with the gold silk-light art (hz_home_backdrop, 0.2.32), scaled to cover
 * the whole window. One shared bitmap ([HzBackdrop]); glass panels sample the same art.
 */
class HomeBackdropDrawable(private val res: Resources) : Drawable() {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val m = android.graphics.Matrix()
    var dim = 0
    override fun draw(canvas: Canvas) {
        val b = bounds
        canvas.drawColor(Color.BLACK)
        val bm = HzBackdrop.sharp(res) ?: return
        HzBackdrop.cover(bm.width, bm.height, b.width(), b.height(), m)
        m.postTranslate(b.left.toFloat(), b.top.toFloat())
        canvas.drawBitmap(bm, m, paint)
        if (dim > 0) canvas.drawColor(Color.argb(dim, 0, 0, 0))
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
