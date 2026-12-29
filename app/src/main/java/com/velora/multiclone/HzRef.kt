package com.velora.multiclone

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import kotlin.math.min

/**
 * 0.2.33 home (owner: «دقیق همون»): the glass of the owner's mockup (reference_home.png), after the
 * measured spec: dark, almost clear glass (70 % black + a faint white top gradient and a top-left
 * sheen), a thin silver rim (bright top-left, dim bottom-left) that turns gold only along the
 * bottom-right arc, a gold glow bleeding out of the bottom-right corner only, a soft drop shadow
 * and, for tiles, a thin slab edge (the glass thickness). The face is drawn [padDp] inside the
 * bounds, so the shadow and glow have room. A [GoldEdgeDrawable], so the liquid press and the
 * glass invalidation work on it unchanged.
 */
class RefGlassDrawable(
    radius: Float,
    private val padDp: Float = 6f,
    /** 0…1: strength of the bottom-right gold glow (pill ≈ 1, tiles ≈ 0.45). */
    private val gold: Float = 1f,
    private val slab: Boolean = false,
    /** Fill opacity of the black base (capsule darker). */
    private val baseAlpha: Int = 179,
    /** Gold light bleeding inside along the bottom edge (the add pill). */
    private val innerGold: Boolean = false,
    /** The glass's thick lower-right lip lit gold (the add pill and the bottom capsule in the mockup). */
    private val lip: Float = 0f,
) : GoldEdgeDrawable(radiusDp = radius, strokeDp = 1f, shadowDp = 0f) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val face = RectF(); private val tmp = RectF(); private val path = Path()

    override fun onBoundsChange(b: android.graphics.Rect) {
        super.onBoundsChange(b)
        val pad = HzGold.dp(padDp)
        face.set(b.left + pad, b.top + pad, b.right - pad, b.bottom - pad)
        val r = r()
        path.reset(); path.addRoundRect(face, r, r, Path.Direction.CW)
    }

    private fun r() = min(HzGold.dp(radiusDp), min(face.width(), face.height()) / 2f)

    override fun draw(canvas: Canvas) {
        if (face.isEmpty) return
        val r = r(); val w = face.width(); val h = face.height(); val d = HzGold.dp(1f)
        // drop shadow (soft, below)
        p.style = Paint.Style.FILL; p.shader = null
        canvas.save(); canvas.clipOutPath(path)
        for (i in 1..4) {
            val g = d * 2.2f * i
            p.color = Color.argb(46 - i * 9, 0, 0, 0)
            tmp.set(face.left - g * 0.4f, face.top + g * 0.5f, face.right + g * 0.4f, face.bottom + g * 0.9f)
            canvas.drawRoundRect(tmp, r + g * 0.5f, r + g * 0.5f, p)
        }
        canvas.restore()
        // gold glow out of the bottom-right corner
        if (gold > 0f) {
            val gx = face.left + w * 0.86f; val gy = face.bottom
            val gr = w * 0.42f
            p.shader = RadialGradient(gx, gy, gr, intArrayOf(Color.argb((115 * gold).toInt(), 242, 181, 74), Color.argb((40 * gold).toInt(), 242, 181, 74), Color.argb(0, 242, 181, 74)),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            canvas.save(); canvas.clipOutPath(path)
            canvas.drawRect(face.left + w * 0.35f, face.top + h * 0.35f, face.right + HzGold.dp(padDp), face.bottom + HzGold.dp(padDp), p)
            canvas.restore()
        }
        // slab edge: the glass's thickness, a little left and below the face
        if (slab) {
            tmp.set(face.left - d * 1.6f, face.top + d * 2.4f, face.right - d * 0.6f, face.bottom + d * 2.4f)
            canvas.save(); canvas.clipOutPath(path)
            p.shader = null; p.color = Color.argb(235, 14, 12, 11)
            canvas.drawRoundRect(tmp, r, r, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = d * 0.8f
            p.shader = LinearGradient(tmp.left, tmp.top, tmp.right, tmp.bottom,
                intArrayOf(Color.argb(70, 255, 255, 255), Color.argb(26, 255, 255, 255), Color.argb((150 * gold).toInt(), 242, 196, 106)),
                floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRoundRect(tmp, r, r, p)
            p.style = Paint.Style.FILL
            canvas.restore()
        }
        // face: 70 % black, white top gradient, top-left sheen
        canvas.save(); canvas.clipPath(path)
        p.shader = null; p.color = Color.argb(baseAlpha, 0, 0, 0)
        canvas.drawRect(face, p)
        p.color = Color.BLACK
        p.shader = LinearGradient(0f, face.top, 0f, face.bottom, intArrayOf(Color.argb(58, 255, 255, 255), Color.argb(22, 255, 255, 255), Color.argb(12, 255, 255, 255)),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(face, p)
        p.shader = LinearGradient(face.left, face.top, face.left + w * 0.6f, face.top + h * 0.6f, Color.argb(31, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        canvas.drawRect(face, p)
        if (innerGold) {
            p.shader = RadialGradient(face.left + w * 0.8f, face.bottom + h * 0.05f, w * 0.5f, Color.argb(42, 217, 164, 64), Color.argb(0, 217, 164, 64), Shader.TileMode.CLAMP)
            canvas.drawRect(face, p)
        }
        if (pressed) { p.shader = null; p.color = Color.argb(26, 255, 230, 170); canvas.drawRect(face, p) }
        canvas.restore()
        // inner rim (thickness)
        val ii = d * 2.2f
        tmp.set(face.left + ii, face.top + ii, face.right - ii, face.bottom - ii)
        p.style = Paint.Style.STROKE; p.strokeWidth = d * 1.4f; p.shader = null; p.color = Color.argb(28, 255, 255, 255)
        canvas.drawRoundRect(tmp, (r - ii).coerceAtLeast(0f), (r - ii).coerceAtLeast(0f), p)
        // rim: silver, bright top-left, gold on the bottom-right arc
        p.strokeWidth = d * 1.3f
        p.shader = LinearGradient(face.left, face.top, face.right, face.bottom,
            intArrayOf(Color.argb(235, 255, 255, 255), Color.argb(150, 255, 255, 255), Color.argb(110, 255, 255, 255),
                Color.argb((60 + 170 * gold).toInt().coerceAtMost(235), 242, 196, 106), Color.argb((90 + 160 * gold).toInt().coerceAtMost(245), 248, 206, 120)),
            floatArrayOf(0f, 0.32f, 0.62f, 0.84f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(face, r, r, p)
        // a soft gold light on the rim's bottom-right arc
        if (gold > 0f && android.os.Build.VERSION.SDK_INT >= 28) {
            p.strokeWidth = d * 3f
            p.maskFilter = BlurMaskFilter(d * 3f, BlurMaskFilter.Blur.NORMAL)
            p.shader = LinearGradient(face.left, face.top, face.right, face.bottom,
                intArrayOf(Color.argb(0, 245, 193, 90), Color.argb(0, 245, 193, 90), Color.argb((150 * gold).toInt(), 245, 193, 90)),
                floatArrayOf(0f, 0.7f, 1f), Shader.TileMode.CLAMP)
            canvas.drawRoundRect(face, r, r, p)
            p.maskFilter = null
        }
        // the lit lower-right lip: a gold edge just below the face's bottom-right, fading to the left
        if (lip > 0f) {
            val o = d * 2.6f
            tmp.set(face.left + o, face.top + o, face.right + o * 0.4f, face.bottom + o)
            canvas.save(); canvas.clipOutPath(path)
            canvas.clipRect(face.left + w * 0.3f, face.top + h * 0.4f, face.right + o * 3f, face.bottom + o * 3f)
            p.style = Paint.Style.STROKE
            p.shader = LinearGradient(face.left + w * 0.3f, 0f, face.right, 0f,
                intArrayOf(Color.argb(0, 248, 206, 120), Color.argb((150 * lip).toInt(), 248, 206, 120), Color.argb((245 * lip).toInt(), 255, 222, 140)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                p.strokeWidth = d * 5f; p.maskFilter = BlurMaskFilter(d * 4f, BlurMaskFilter.Blur.NORMAL)
                canvas.drawRoundRect(tmp, r, r, p); p.maskFilter = null
            }
            p.strokeWidth = d * 1.6f
            canvas.drawRoundRect(tmp, r, r, p)
            canvas.restore()
        }
        p.style = Paint.Style.FILL; p.shader = null
    }

    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** The «+» of «افزودن برنامه»: glassy disc with gold glow top-left and bottom-right, bright gold rim and a round-capped gold plus. */
class RefPlusRingDrawable : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    var pressed = false
    override fun draw(canvas: Canvas) {
        val b = bounds; if (b.isEmpty) return
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        val halo = min(b.width(), b.height()) / 2f
        val r = halo * 0.86f // the ring itself; the rest is the outer glow
        p.style = Paint.Style.FILL
        p.shader = RadialGradient(cx, cy, halo, intArrayOf(Color.argb(0, 245, 193, 90), Color.argb(102, 245, 193, 90), Color.argb(0, 245, 193, 90)),
            floatArrayOf(r / halo * 0.92f, r / halo, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, halo, p)
        // disc: dark glass, gold light top-left and bottom-right
        p.shader = RadialGradient(cx - r * 0.4f, cy - r * 0.5f, r * 1.4f,
            intArrayOf(Color.argb(200, 245, 210, 122), Color.argb(225, 70, 50, 22), Color.argb(235, 30, 22, 10)), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, p)
        p.shader = RadialGradient(cx + r * 0.5f, cy + r * 0.7f, r * 0.8f, Color.argb(150, 210, 148, 56), Color.argb(0, 210, 148, 56), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, p)
        if (pressed) { p.shader = null; p.color = Color.argb(40, 255, 220, 140); canvas.drawCircle(cx, cy, r, p) }
        // rim
        p.style = Paint.Style.STROKE
        p.strokeWidth = HzGold.dp(2.1f)
        p.shader = LinearGradient(cx - r, cy - r, cx + r, cy + r, intArrayOf(Color.parseColor("#FFFFF2B0"), Color.parseColor("#FFFFE684"), Color.parseColor("#FFD9962E")), null, Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r - p.strokeWidth / 2f, p)
        // plus: 0.062W long, 0.008W stroke, round caps
        p.shader = null; p.color = Color.parseColor("#FFFACF64"); p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = r * 0.093f
        val l = r * 0.36f
        canvas.drawLine(cx - l, cy, cx + l, cy, p); canvas.drawLine(cx, cy - l, cx, cy + l, p)
        p.style = Paint.Style.FILL
    }
    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean {
        val pr = state.contains(android.R.attr.state_pressed)
        if (pr != pressed) { pressed = pr; invalidateSelf(); return true }
        return false
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** The gold count badge of a home tile (mockup): gold gradient circle with a soft glow; the digit is the TextView's. */
class RefBadgeDrawable : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun draw(canvas: Canvas) {
        val b = bounds; if (b.isEmpty) return
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        val halo = min(b.width(), b.height()) / 2f
        val r = halo * 0.8f
        p.style = Paint.Style.FILL
        p.shader = RadialGradient(cx, cy, halo, intArrayOf(Color.argb(90, 245, 193, 90), Color.argb(0, 245, 193, 90)), floatArrayOf(r / halo, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, halo, p)
        p.shader = null; p.color = Color.argb(200, 20, 14, 6)
        canvas.drawCircle(cx, cy + HzGold.dp(0.6f), r + HzGold.dp(0.6f), p)
        p.color = Color.BLACK
        p.shader = LinearGradient(0f, cy - r, 0f, cy + r, Color.parseColor("#FFFCE38A"), Color.parseColor("#FFD9A440"), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, p)
        p.shader = LinearGradient(0f, cy - r, 0f, cy, Color.argb(110, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        canvas.drawOval(cx - r * 0.7f, cy - r * 0.92f, cx + r * 0.7f, cy - r * 0.08f, p)
        p.shader = null
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * 0.2.33: the home is laid out in dp for the mockup's width (393 dp). On other widths every size,
 * margin, padding and text size of the home is scaled by [k] = width / 393, so the screen keeps
 * the mockup's proportions on every phone (360 dp, 412 dp, …).
 */
object HomeScale {
    const val BASE_DP = 393f
    @Volatile var k = 1f

    fun of(res: android.content.res.Resources): Float {
        val m = res.displayMetrics
        return (m.widthPixels / m.density / BASE_DP).coerceIn(0.6f, 1.6f)
    }

    fun apply(v: android.view.View, k: Float) {
        if (k in 0.995f..1.005f) return
        scale(v, k)
    }

    private fun scale(v: android.view.View, k: Float) {
        v.layoutParams?.let { lp ->
            if (lp.width > 0) lp.width = (lp.width * k).toInt()
            if (lp.height > 0) lp.height = (lp.height * k).toInt()
            if (lp is android.view.ViewGroup.MarginLayoutParams) {
                lp.leftMargin = (lp.leftMargin * k).toInt(); lp.rightMargin = (lp.rightMargin * k).toInt()
                lp.topMargin = (lp.topMargin * k).toInt(); lp.bottomMargin = (lp.bottomMargin * k).toInt()
            }
            v.layoutParams = lp
        }
        v.setPadding((v.paddingLeft * k).toInt(), (v.paddingTop * k).toInt(), (v.paddingRight * k).toInt(), (v.paddingBottom * k).toInt())
        if (v is android.widget.TextView) v.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, v.textSize * k)
        if (v is android.view.ViewGroup && v !is androidx.recyclerview.widget.RecyclerView) {
            for (i in 0 until v.childCount) scale(v.getChildAt(i), k)
        }
    }
}

/**
 * 0.2.33 exact replica: the mockup's own glass, cut out of reference_home.png (the add pill, a home
 * tile rectified to an upright rectangle, the bottom capsule, the gold disc, the + ring and the
 * badge; texts, icons and digits removed, they are real views). [face] is the panel's face inside
 * the art (px of the art); it is mapped onto the drawable's bounds inset by [padDp], and the rest
 * of the art (rim light, slab, glow) is drawn around it, past the bounds where the parent allows
 * (clipChildren=false). A [GoldEdgeDrawable], so the liquid press and its pressed light work.
 */
class RefArtDrawable(
    private val res: android.content.res.Resources,
    private val art: Int,
    private val face: RectF,
    radius: Float,
    private val padDp: Float = 0f,
    private val round: Boolean = false,
) : GoldEdgeDrawable(radiusDp = radius, strokeDp = 1f, shadowDp = 0f) {
    private val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val f = RectF(); private val dst = RectF()

    override fun draw(canvas: Canvas) {
        val bm = RefArt.get(res, art) ?: return
        val b = bounds; if (b.isEmpty) return
        val pad = HzGold.dp(padDp)
        f.set(b.left + pad, b.top + pad, b.right - pad, b.bottom - pad)
        val sx = f.width() / face.width(); val sy = f.height() / face.height()
        dst.set(f.left - face.left * sx, f.top - face.top * sy, f.left + (bm.width - face.left) * sx, f.top + (bm.height - face.top) * sy)
        canvas.drawBitmap(bm, null, dst, p)
        if (pressed) {
            p.color = Color.argb(30, 255, 230, 170)
            if (round) canvas.drawCircle(f.centerX(), f.centerY(), min(f.width(), f.height()) * 0.43f, p)
            else { val r = min(HzGold.dp(radiusDp), min(f.width(), f.height()) / 2f); canvas.drawRoundRect(f, r, r, p) }
            p.color = Color.BLACK
        }
    }

    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean {
        val pr = state.contains(android.R.attr.state_pressed)
        if (pr != pressed) { pressed = pr; invalidateSelf(); return true }
        return false
    }
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** Art boxes (px of each PNG) of the panel faces, from the cut (shots233/art/build.py). */
        fun pill(res: android.content.res.Resources, k: Float) = RefArtDrawable(res, R.drawable.hz_ref_pill, RectF(21f, 25f, 781f, 221f), 40.5f * k, 8f * k)
        fun plus(res: android.content.res.Resources) = RefArtDrawable(res, R.drawable.hz_ref_plus, RectF(0f, 0f, 170f, 170f), 0f, 0f, round = true)
        fun tile(res: android.content.res.Resources, k: Float) = RefArtDrawable(res, R.drawable.hz_ref_tile, RectF(18f, 18f, 250f, 224f), 18.5f * k, 6f * k)
        fun bar(res: android.content.res.Resources, k: Float) = RefArtDrawable(res, R.drawable.hz_ref_bar, RectF(14f, 26f, 771f, 157f), 30.45f * k, 4f * k)
        fun badge(res: android.content.res.Resources) = RefArtDrawable(res, R.drawable.hz_ref_badge, RectF(0f, 0f, 54f, 54f), 0f, 0f, round = true)
    }
}

/** The cut art, decoded once at full size. */
object RefArt {
    private val cache = HashMap<Int, android.graphics.Bitmap>()
    @Synchronized fun get(res: android.content.res.Resources, id: Int): android.graphics.Bitmap? =
        cache[id] ?: runCatching {
            android.graphics.BitmapFactory.decodeResource(res, id, android.graphics.BitmapFactory.Options().apply { inScaled = false })
        }.getOrNull()?.also { cache[id] = it }
}
