package com.velora.multiclone

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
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
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.CompoundButton
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 0.2.32 glass look (owner mockup design/…/reference_home.png, «ظاهر اینطوری باشه»): the gold
 * backdrop shared by every glass panel, the frosted sampling of it, the liquid «water droplet»
 * press, the gliding gold blob of the bottom bar and the gold glass switch.
 *
 * Glass = the backdrop behind a panel, blurred (API 31+: RenderEffect on a RenderNode, live;
 * below: a small pre-blurred copy of the same art, upscaled), a translucent dark fill, fine
 * noise, a diagonal gloss, a specular line along the top and a white→gold rim
 * ([GoldEdgeDrawable]). The backdrop never moves, so what a panel shows of it only depends on
 * where the panel is on screen; scrolling invalidates the glass ([GlassFx.install]).
 */
object HzBackdrop {
    @Volatile private var sharp: Bitmap? = null
    @Volatile private var soft: Bitmap? = null

    /** The backdrop art at full size (one shared bitmap for every screen). */
    fun sharp(res: Resources): Bitmap? {
        sharp?.let { return it }
        synchronized(this) {
            sharp?.let { return it }
            val b = runCatching {
                BitmapFactory.decodeResource(res, R.drawable.hz_home_backdrop, BitmapFactory.Options().apply { inScaled = false })
            }.getOrNull()
            sharp = b
            return b
        }
    }

    /** A quarter-size copy of the art, box-blurred three times: the frosted glass below API 31. */
    fun soft(res: Resources): Bitmap? {
        soft?.let { return it }
        synchronized(this) {
            soft?.let { return it }
            val b = runCatching {
                val small = BitmapFactory.decodeResource(res, R.drawable.hz_home_backdrop,
                    BitmapFactory.Options().apply { inScaled = false; inSampleSize = 4 }) ?: return null
                blur(small, 5, 3)
            }.getOrNull()
            soft = b
            return b
        }
    }

    /**
     * [m] = the art scaled to cover a W×H window (what [HomeBackdropDrawable] draws). 0.2.33: top
     * aligned (the mockup's swooshes stay where they are on shorter screens; the bottom is cropped).
     */
    fun cover(bw: Int, bh: Int, w: Int, h: Int, m: Matrix) {
        // exact replica: the mockup is a full screen with a 102 px (of 852 = 47 dp at 393) status
        // bar; the home lays its content out from 47 dp·k below the screen top (or from the
        // phone's status bar when that is taller), so the art stays top-aligned and only moves
        // down by what a taller status bar adds
        var s = w.toFloat() / bw
        val shift = max(0f, topInsetPx - 102f / 852f * bw * s)
        s = max(s, (h - shift) / bh)
        m.setScale(s, s)
        m.postTranslate((w - bw * s) / 2f, shift)
    }

    /** The phone's status bar height (px); the home sets the inset it really got after layout. */
    @Volatile var topInsetPx: Float = run {
        val r = Resources.getSystem()
        val id = r.getIdentifier("status_bar_height", "dimen", "android")
        if (id > 0) r.getDimensionPixelSize(id).toFloat() else 24f * r.displayMetrics.density
    }

    private fun blur(src: Bitmap, radius: Int, passes: Int): Bitmap {
        val w = src.width; val h = src.height
        val a = IntArray(w * h); val b = IntArray(w * h)
        src.getPixels(a, 0, w, 0, 0, w, h)
        repeat(passes) {
            boxPass(a, b, w, h, radius, true)
            boxPass(b, a, w, h, radius, false)
        }
        return Bitmap.createBitmap(a, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun boxPass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val n = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val div = 2 * r + 1
        for (line in 0 until lines) {
            var sr = 0; var sg = 0; var sb = 0
            fun idx(i: Int): Int { val c = i.coerceIn(0, n - 1); return if (horizontal) line * w + c else c * w + line }
            for (i in -r..r) { val p = src[idx(i)]; sr += (p shr 16) and 255; sg += (p shr 8) and 255; sb += p and 255 }
            for (i in 0 until n) {
                dst[idx(i)] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val pOut = src[idx(i - r)]; val pIn = src[idx(i + r + 1)]
                sr += ((pIn shr 16) and 255) - ((pOut shr 16) and 255)
                sg += ((pIn shr 8) and 255) - ((pOut shr 8) and 255)
                sb += (pIn and 255) - (pOut and 255)
            }
        }
    }
}

object GlassFx {
    @Volatile private var noiseBmp: Bitmap? = null

    /** False when the phone's «remove animations» / animator scale 0 is on: no squish, ripple or glide. */
    fun animationsOn(): Boolean = ValueAnimator.areAnimatorsEnabled()

    /** Fine film grain tile for the glass (fallback look below API 31 too). */
    fun noiseShader(): Shader {
        val b = noiseBmp ?: synchronized(this) {
            noiseBmp ?: run {
                val n = 96
                val px = IntArray(n * n)
                val rnd = java.util.Random(0x4A5A)
                for (i in px.indices) {
                    val v = rnd.nextInt(256)
                    px[i] = if (v > 128) Color.argb((v - 128) / 4, 255, 255, 255) else Color.argb((128 - v) / 4, 0, 0, 0)
                }
                Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888).also { noiseBmp = it }
            }
        }
        return BitmapShader(b, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    /**
     * Keeps the glass of [activity] in step with the screen: re-samples the backdrop when anything
     * scrolls or moves, and gives every clickable glass / gold view the liquid press.
     */
    fun install(activity: Activity) {
        val decor = activity.window.decorView
        val vto = decor.viewTreeObserver
        vto.addOnScrollChangedListener { invalidateGlass(decor) }
        vto.addOnGlobalLayoutListener { autoLiquid(decor); invalidateGlass(decor) }
    }

    fun invalidateGlass(v: View) {
        if (v.visibility != View.VISIBLE) return
        if (v.background is GoldEdgeDrawable) v.invalidate()
        if (v is ViewGroup) for (i in 0 until v.childCount) invalidateGlass(v.getChildAt(i))
    }

    private fun autoLiquid(v: View) {
        if (v.visibility == View.GONE) return
        if (v.isClickable && v.getTag(R.id.hz_liquid) == null && v.getTag(R.id.hz_liquid_state) == null) {
            val bg = v.background
            if (bg is GoldPillDrawable || bg is GoldEdgeDrawable || bg is GoldRingDrawable || bg is GoldHexDrawable) {
                // wide rows and big cards squish less than buttons
                LiquidPress.attach(v, depth = if (v.height > HzGold.dp(100f) || v.width > HzGold.dp(240f)) 0.55f else 1f)
            }
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) autoLiquid(v.getChildAt(i))
    }
}

/**
 * The «water droplet» press (owner 2026-12-29): on touch the view squishes (≈0.94, a little wider
 * than tall), on release it springs back with a bouncy overshoot (damping 0.45, medium
 * stiffness), and a soft gold liquid ring spreads from the finger. The glass highlight of the
 * view's [GoldEdgeDrawable] / [GoldPillDrawable] slides with the squish. Off when the phone's
 * animations are off. The touch listener never consumes, so clicks and long-presses are unchanged.
 */
object LiquidPress {
    /**
     * [target] squishes, [touch] receives the finger (the target or a view inside it), [surface]
     * is the glass whose highlight slides and that shows the ripple.
     */
    fun attach(target: View, touch: View = target, depth: Float = 1f, surface: View = target) {
        if (touch.getTag(R.id.hz_liquid) != null) return
        val st = State(target, depth, surface)
        touch.setTag(R.id.hz_liquid, st)
        target.setTag(R.id.hz_liquid_state, st)
        if (surface.foreground == null) {
            st.ripple = LiquidRippleDrawable(radiusOf(surface)).also { surface.foreground = it }
        }
        touch.setOnTouchListener { v, e -> st.onTouch(v, e); false }
    }

    /** Stops a squish at once (a drag took the view over). */
    fun cancel(target: View) { (target.getTag(R.id.hz_liquid_state) as? State)?.stop() }

    private fun radiusOf(v: View): Float = when (val bg = v.background) {
        is GoldEdgeDrawable -> bg.radiusDp
        is GoldPillDrawable -> 100f
        is GoldRingDrawable, is GoldHexDrawable -> 100f
        else -> 18f
    }

    class State(private val t: View, private val depth: Float, private val surface: View = t) {
        var ripple: LiquidRippleDrawable? = null
        private val sx = SpringAnimation(t, DynamicAnimation.SCALE_X, 1f)
        private val sy = SpringAnimation(t, DynamicAnimation.SCALE_Y, 1f).apply {
            addUpdateListener { _, value, _ -> glass((1f - value) / (0.075f * depth)) }
            addEndListener { _, _, _, _ -> glass(0f) }
        }
        private val loc = IntArray(2); private val loc2 = IntArray(2)
        /** A drag took the view over: the CANCEL that follows must not spring it (the drag scales it). */
        private var held = false

        private fun glass(f: Float) {
            val k = f.coerceIn(-1f, 1f)
            when (val bg = surface.background) {
                is GoldEdgeDrawable -> bg.squish = k
                is GoldPillDrawable -> bg.squish = k
            }
        }

        fun onTouch(v: View, e: MotionEvent) {
            if (!GlassFx.animationsOn()) return
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    held = false
                    press()
                    var x = e.x; var y = e.y
                    if (v !== surface) { v.getLocationInWindow(loc); surface.getLocationInWindow(loc2); x += loc[0] - loc2[0]; y += loc[1] - loc2[1] }
                    ripple?.start(x, y)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (!held) release()
            }
        }

        private fun press() {
            t.pivotX = t.width / 2f; t.pivotY = t.height * 0.55f
            sx.setSpring(SpringForce(1f - 0.03f * depth).setStiffness(1400f).setDampingRatio(0.75f))
            sy.setSpring(SpringForce(1f - 0.075f * depth).setStiffness(1400f).setDampingRatio(0.75f))
            sx.start(); sy.start()
        }

        private fun release() {
            val deep = t.scaleY < 1f - 0.04f * depth
            sx.setSpring(SpringForce(1f).setStiffness(SpringForce.STIFFNESS_MEDIUM).setDampingRatio(0.45f))
            sy.setSpring(SpringForce(1f).setStiffness(SpringForce.STIFFNESS_MEDIUM).setDampingRatio(0.45f))
            // counter-phase start: taller while narrower, like a drop settling
            sx.setStartVelocity(-(if (deep) 0.5f else 0.9f) * depth)
            sy.setStartVelocity((if (deep) 0.9f else 1.5f) * depth)
            sx.start(); sy.start()
        }

        fun stop() {
            held = true
            if (sx.isRunning) sx.cancel(); if (sy.isRunning) sy.cancel()
            glass(0f)
        }
    }
}

/** Soft gold liquid ring spreading from the finger, clipped to the view's rounded shape. */
class LiquidRippleDrawable(private val radiusDp: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path(); private val wave = Path(); private val rect = RectF()
    private var cx = 0f; private var cy = 0f; private var t = 1f
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 620
        interpolator = DecelerateInterpolator(1.6f)
        addUpdateListener { t = it.animatedValue as Float; invalidateSelf() }
    }

    fun start(x: Float, y: Float) {
        cx = x; cy = y; t = 0f
        anim.cancel(); anim.start()
    }

    override fun draw(canvas: Canvas) {
        if (t >= 1f) return
        val b = bounds; if (b.isEmpty) return
        rect.set(b)
        val r = min(HzGold.dp(radiusDp), min(rect.width(), rect.height()) / 2f)
        clip.reset(); clip.addRoundRect(rect, r, r, Path.Direction.CW)
        val far = max(max(hypot(cx - rect.left, cy - rect.top), hypot(cx - rect.right, cy - rect.top)),
            max(hypot(cx - rect.left, cy - rect.bottom), hypot(cx - rect.right, cy - rect.bottom)))
        val rad = max(1f, far * (0.15f + 0.95f * t))
        val a = (1f - t).let { it * it }
        wave.reset()
        val n = 36
        for (i in 0..n) {
            val th = (i.toDouble() / n) * Math.PI * 2
            val rr = rad * (1f + 0.035f * sin(th * 5 + t * 9).toFloat())
            val x = cx + (rr * cos(th)).toFloat(); val y = cy + (rr * sin(th)).toFloat()
            if (i == 0) wave.moveTo(x, y) else wave.lineTo(x, y)
        }
        wave.close()
        canvas.save()
        canvas.clipPath(clip)
        paint.shader = RadialGradient(cx, cy, rad,
            intArrayOf(Color.argb((40 * a).toInt(), 246, 220, 142), Color.argb((26 * a).toInt(), 246, 220, 142),
                Color.argb((95 * a).toInt(), 255, 226, 150), Color.argb(0, 246, 220, 142)),
            floatArrayOf(0f, 0.6f, 0.9f, 1f), Shader.TileMode.CLAMP)
        canvas.drawPath(wave, paint)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** The gear's seat top-left on the home screen: a dark glass hexagon with a gold rim. */
class GoldHexDrawable : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    var pressed = false
    override fun draw(canvas: Canvas) {
        val b = bounds; if (b.isEmpty) return
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        val r = min(b.width(), b.height()) / 2f * 0.7f
        path.reset()
        for (i in 0 until 6) {
            val a = Math.toRadians((60 * i - 90).toDouble())
            val x = cx + (r * cos(a)).toFloat(); val y = cy + (r * sin(a)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(cx, cy, r * 1.3f, Color.argb(if (pressed) 90 else 50, 240, 190, 80), Color.argb(0, 240, 190, 80), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r * 1.3f, paint)
        paint.shader = LinearGradient(0f, cy - r, 0f, cy + r, Color.argb(200, 34, 30, 22), Color.argb(225, 8, 8, 8), Shader.TileMode.CLAMP)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = HzGold.dp(1.6f)
        paint.shader = LinearGradient(cx - r, cy - r, cx + r, cy + r, intArrayOf(HzGold.LIGHT, HzGold.MID, HzGold.DARK), null, Shader.TileMode.CLAMP)
        canvas.drawPath(path, paint)
        paint.shader = null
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

/** Round metallic gold count badge (number of the copy on a home tile), ring in the copy's color. */
class GoldBadgeDrawable(private val ringColor: Int = HzGold.DARK) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun draw(canvas: Canvas) {
        val b = bounds; if (b.isEmpty) return
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        val r = min(b.width(), b.height()) / 2f
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(cx, cy, r, Color.argb(110, 240, 190, 80), Color.argb(0, 240, 190, 80), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, paint)
        val rr = r * 0.8f
        paint.shader = null; paint.color = Color.parseColor("#FF1A1206")
        canvas.drawCircle(cx, cy, rr + HzGold.dp(1.2f), paint)
        paint.color = ringColor
        canvas.drawCircle(cx, cy, rr + HzGold.dp(0.6f), paint)
        paint.color = Color.BLACK
        paint.shader = LinearGradient(0f, cy - rr, 0f, cy + rr,
            intArrayOf(Color.parseColor("#FFFBE7A8"), Color.parseColor("#FFE6BC5E"), Color.parseColor("#FFB57A22")), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, rr, paint)
        paint.shader = LinearGradient(0f, cy - rr, 0f, cy, Color.argb(120, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        canvas.drawOval(cx - rr * 0.7f, cy - rr * 0.92f, cx + rr * 0.7f, cy - rr * 0.05f, paint)
        paint.shader = null
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * The raised gold circle of the bottom bar. It sits under the active item and glides to another
 * one like a liquid blob: a spring moves it, and it stretches along the way with its speed.
 */
class NavBlobView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var count = 3
    /** 0.2.33: the home's width scale ([HomeScale]); the disc keeps the mockup's proportions. */
    var scale = 1f
    private var index = 1
    private var pos = -1f
    private var stretch = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val artDst = android.graphics.RectF()
    private val holder = FloatValueHolder(0f)
    private val spring = SpringAnimation(holder).apply {
        setSpring(SpringForce().setStiffness(380f).setDampingRatio(0.62f))
        addUpdateListener { _, value, velocity ->
            pos = value
            stretch = (abs(velocity) / (width.coerceAtLeast(1) * 2.2f)).coerceAtMost(0.5f)
            invalidate()
        }
        addEndListener { _, _, _, _ -> stretch = 0f; invalidate() }
    }

    private fun centerOf(i: Int) = width * (i + 0.5f) / count

    fun moveTo(i: Int, animate: Boolean = true) {
        index = i
        if (width == 0) return
        val to = centerOf(i)
        if (!animate || !GlassFx.animationsOn() || pos < 0f) {
            spring.cancel(); pos = to; holder.value = to; stretch = 0f; invalidate(); return
        }
        holder.value = pos
        spring.animateToFinalPosition(to)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        spring.cancel(); pos = centerOf(index); holder.value = pos; stretch = 0f
    }

    override fun onDraw(canvas: Canvas) {
        if (width == 0 || pos < 0f) return
        // 0.2.33 (mockup spec): a gold rounded square 0.190W × 0.163W (74.7 × 64.1 dp at 393 dp),
        // corner ≈ 0.075W, halo all round, top-left specular light, light gold rim
        val hw = HzGold.dp(37.35f) * scale * (1f + stretch); val hh = HzGold.dp(32.05f) * scale * (1f - stretch * 0.3f)
        val cy = height / 2f
        val cr = min(HzGold.dp(29.5f) * scale, hh)
        // 0.2.33 exact replica: the mockup's own disc (cut from reference_home.png: gold squircle,
        // its glassy upper rim, the halo on the capsule), face (18,18)–(179,156) of the art mapped
        // onto the disc rect; it stretches with the glide
        val bm = RefArt.get(resources, R.drawable.hz_ref_disc)
        if (bm != null) {
            val sx = 2f * hw / 161f; val sy = 2f * hh / 138f
            artDst.set(pos - hw - 18f * sx, cy - hh - 18f * sy, pos - hw + (bm.width - 18f) * sx, cy - hh + (bm.height - 18f) * sy)
            paint.shader = null; paint.style = Paint.Style.FILL
            canvas.drawBitmap(bm, null, artDst, paint)
            return
        }
        // halo
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(pos, cy, hw * 1.25f, intArrayOf(Color.argb(115, 245, 193, 90), Color.argb(60, 245, 193, 90), Color.argb(0, 245, 193, 90)),
            floatArrayOf(0.6f, 0.8f, 1f), Shader.TileMode.CLAMP)
        canvas.save(); canvas.scale(1f, (hh + HzGold.dp(9f) * scale) / (hw * 1.25f), pos, cy)
        canvas.drawCircle(pos, cy, hw * 1.25f, paint)
        canvas.restore()
        // gold body
        paint.shader = LinearGradient(0f, cy - hh, 0f, cy + hh,
            intArrayOf(Color.parseColor("#FFFEE177"), Color.parseColor("#FFE5B155"), Color.parseColor("#FFE0A842")),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(pos - hw, cy - hh, pos + hw, cy + hh, cr, cr, paint)
        // specular highlight, top-left, slides with the stretch
        val shift = if (stretch > 0f) stretch * hw * 0.3f else 0f
        paint.shader = LinearGradient(0f, cy - hh, 0f, cy - hh * 0.3f, Color.argb(95, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        canvas.drawOval(pos - hw * 0.62f + shift, cy - hh * 0.95f, pos + hw * 0.38f + shift, cy - hh * 0.3f, paint)
        // rim
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = HzGold.dp(1.2f)
        paint.shader = LinearGradient(0f, cy - hh, 0f, cy + hh, Color.argb(240, 255, 241, 184), Color.argb(200, 200, 140, 50), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(pos - hw, cy - hh, pos + hw, cy + hh, cr, cr, paint)
        paint.shader = null
    }
}

/**
 * Gold glass switch: dark glass track that fills with gold when on, a glass knob that springs
 * across (bouncy, stretching while it moves) and squishes under the finger. A [CompoundButton],
 * so checked state, listeners and accessibility («Switch») work as with the old Material switch.
 */
class HzSwitch @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : CompoundButton(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val track = RectF()
    private var pos = 0f
    private var stretch = 0f
    private var press = 0f
    private var holder: FloatValueHolder? = null
    private var spring: SpringAnimation? = null

    init {
        buttonDrawable = null
        background = null
        isClickable = true; isFocusable = true
        minWidth = 0; minHeight = 0
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        pos = if (isChecked) 1f else 0f
        val h = FloatValueHolder(pos)
        holder = h
        spring = SpringAnimation(h).apply {
            setSpring(SpringForce().setStiffness(SpringForce.STIFFNESS_MEDIUM).setDampingRatio(0.45f))
            setMinimumVisibleChange(0.002f)
            addUpdateListener { _, value, velocity ->
                pos = value
                stretch = (abs(velocity) / 9f).coerceAtMost(0.45f)
                invalidate()
            }
            addEndListener { _, _, _, _ -> stretch = 0f; invalidate() }
        }
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Switch"

    override fun setChecked(checked: Boolean) {
        val was = isChecked
        super.setChecked(checked)
        val s = spring ?: return
        val target = if (checked) 1f else 0f
        if (was == checked && s.isRunning.not()) { pos = target; invalidate(); return }
        if (!isAttachedToWindow || !isLaidOut || !GlassFx.animationsOn()) {
            s.cancel(); pos = target; holder?.value = target; stretch = 0f; invalidate(); return
        }
        holder?.value = pos
        s.animateToFinalPosition(target)
    }

    override fun jumpDrawablesToCurrentState() {
        super.jumpDrawablesToCurrentState()
        spring?.cancel(); pos = if (isChecked) 1f else 0f; holder?.value = pos; stretch = 0f; invalidate()
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        val p = if (isPressed && GlassFx.animationsOn()) 1f else 0f
        if (p != press) { press = p; invalidate() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = (HzGold.dp(54f) + paddingLeft + paddingRight).toInt()
        val h = (HzGold.dp(34f) + paddingTop + paddingBottom).toInt()
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val l = paddingLeft.toFloat(); val t = paddingTop.toFloat()
        val w = width - paddingLeft - paddingRight.toFloat(); val h = height - paddingTop - paddingBottom.toFloat()
        val th = min(h, HzGold.dp(30f)); val ty = t + (h - th) / 2f
        track.set(l + HzGold.dp(1f), ty, l + w - HzGold.dp(1f), ty + th)
        val r = th / 2f
        val alphaOn = (pos.coerceIn(0f, 1f) * 255).toInt()
        // off: dark glass
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(0f, track.top, 0f, track.bottom, Color.argb(200, 46, 41, 33), Color.argb(220, 16, 14, 11), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(track, r, r, paint)
        // on: gold fill fades in
        paint.shader = LinearGradient(0f, track.top, 0f, track.bottom,
            intArrayOf(Color.argb(alphaOn, 251, 231, 168), Color.argb(alphaOn, 226, 182, 90), Color.argb(alphaOn, 181, 122, 34)), null, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(track, r, r, paint)
        // rim
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = HzGold.dp(1f)
        paint.shader = LinearGradient(0f, track.top, 0f, track.bottom, Color.argb(170, 255, 250, 235), Color.argb(150, 185, 132, 40), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(track, r, r, paint)
        // knob
        val kr = r - HzGold.dp(3f)
        val x0 = track.left + r; val x1 = track.right - r
        val kx = x0 + (x1 - x0) * pos
        val sq = stretch + press * 0.22f
        val krx = kr * (1f + sq); val kry = kr * (1f - sq * 0.25f)
        val ky = track.centerY()
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(kx, ky + kry * 0.3f, krx * 1.4f, Color.argb(90, 0, 0, 0), Color.argb(0, 0, 0, 0), Shader.TileMode.CLAMP)
        canvas.drawOval(kx - krx * 1.4f, ky - kry * 1.2f, kx + krx * 1.4f, ky + kry * 1.6f, paint)
        val on = pos.coerceIn(0f, 1f)
        val top = blend(Color.parseColor("#FFEDE7DA"), Color.parseColor("#FF3A2C14"), on)
        val bottom = blend(Color.parseColor("#FFA59D8E"), Color.parseColor("#FF140E05"), on)
        paint.shader = LinearGradient(0f, ky - kry, 0f, ky + kry, top, bottom, Shader.TileMode.CLAMP)
        canvas.drawOval(kx - krx, ky - kry, kx + krx, ky + kry, paint)
        // knob highlight slides with the squish
        paint.shader = LinearGradient(0f, ky - kry, 0f, ky, Color.argb(160, 255, 255, 255), Color.argb(0, 255, 255, 255), Shader.TileMode.CLAMP)
        val hs = sq * krx * 0.25f
        canvas.drawOval(kx - krx * 0.6f + hs, ky - kry * 0.9f, kx + krx * 0.6f + hs, ky - kry * 0.1f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = HzGold.dp(0.8f)
        paint.shader = null
        paint.color = blend(Color.argb(120, 255, 255, 255), Color.argb(200, 246, 220, 142), on)
        canvas.drawOval(kx - krx, ky - kry, kx + krx, ky + kry, paint)
        if (!isEnabled) {
            paint.style = Paint.Style.FILL; paint.color = Color.argb(120, 0, 0, 0)
            canvas.drawRoundRect(track, r, r, paint)
        }
    }

    private fun blend(a: Int, b: Int, f: Float): Int {
        val g = 1f - f
        return Color.argb((Color.alpha(a) * g + Color.alpha(b) * f).toInt(), (Color.red(a) * g + Color.red(b) * f).toInt(),
            (Color.green(a) * g + Color.green(b) * f).toInt(), (Color.blue(a) * g + Color.blue(b) * f).toInt())
    }
}

/** API 31+: the live frosted glass — the backdrop behind a panel through a RenderEffect blur. */
internal object GlassBlur31 {
    fun draw(d: GoldEdgeDrawable, canvas: Canvas, sharp: Bitmap, m: Matrix, w: Int, h: Int, key: Long, radius: Float): Boolean {
        if (Build.VERSION.SDK_INT < 31 || !canvas.isHardwareAccelerated) return false
        return runCatching {
            val node = (d.blurNode as? android.graphics.RenderNode) ?: android.graphics.RenderNode("hz-glass").also { d.blurNode = it }
            if (d.blurKey != key || !node.hasDisplayList()) {
                node.setPosition(0, 0, w, h)
                val c = node.beginRecording(w, h)
                c.drawBitmap(sharp, m, d.bitmapPaint)
                node.endRecording()
                node.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP))
                d.blurKey = key
            }
            canvas.drawRenderNode(node)
            true
        }.getOrDefault(false)
    }
}
