package com.velora.multiclone.core.backup

import com.velora.multiclone.core.PersianDigits

/**
 * 0.2.38 (owner): the progress of a restore / backup the way a careful app shows it: a real
 * percentage of bytes, bytes done of total, speed and time left, smoothed so nothing jumps.
 *
 * [sample] is fed the bytes done so far (any rate; samples closer than [minIntervalMs] are only
 * remembered). Speed is an exponential moving average of the per-interval speed; the time left is
 * remaining / speed, and the shown value moves towards a new estimate gradually and never jumps up
 * by a small amount (it is shown rounded: «حدود ۳ دقیقه مانده»). The percent never goes back while
 * the total stays the same.
 */
class TransferRate(
    private val alpha: Double = 0.25,
    private val minIntervalMs: Long = 700,
) {
    private var lastAt = -1L
    private var lastBytes = 0L
    private var lastTotal = -1L
    private var shownPermille = 0
    var bytesPerSecond: Double = 0.0
        private set
    private var etaShown: Double = -1.0

    fun reset() { lastAt = -1; lastBytes = 0; bytesPerSecond = 0.0; etaShown = -1.0; shownPermille = 0; lastTotal = -1 }

    fun sample(nowMs: Long, doneBytes: Long, totalBytes: Long) {
        if (totalBytes != lastTotal) { lastTotal = totalBytes; shownPermille = 0 }
        if (lastAt < 0 || doneBytes < lastBytes) { lastAt = nowMs; lastBytes = doneBytes; return }
        val dt = nowMs - lastAt
        if (dt < minIntervalMs) return
        val inst = (doneBytes - lastBytes) * 1000.0 / dt
        bytesPerSecond = if (bytesPerSecond <= 0.0) inst else bytesPerSecond + alpha * (inst - bytesPerSecond)
        lastAt = nowMs; lastBytes = doneBytes
        val remaining = (totalBytes - doneBytes).coerceAtLeast(0)
        if (bytesPerSecond > 1.0) {
            val est = remaining / bytesPerSecond
            etaShown = when {
                etaShown < 0 -> est
                // counting down by itself plus a gentle pull towards the new estimate
                else -> (etaShown - dt / 1000.0).coerceAtLeast(0.0).let { it + 0.3 * (est - it) }
            }
        }
    }

    /** Seconds left (smoothed), or null while unknown (no speed yet). */
    fun etaSeconds(): Long? = if (etaShown < 0) null else Math.round(etaShown)

    /** 0..1000, never going back while the total is unchanged. */
    fun permille(doneBytes: Long, totalBytes: Long): Int {
        if (totalBytes != lastTotal) { lastTotal = totalBytes; shownPermille = 0 }
        val p = if (totalBytes <= 0) 0 else (doneBytes.coerceAtLeast(0) * 1000 / totalBytes).toInt().coerceIn(0, 1000)
        if (p > shownPermille) shownPermille = p
        return shownPermille
    }
}

/** Persian texts of a transfer (Persian digits, «٫» as the decimal separator). */
object TransferText {
    private const val KB = 1024L
    private const val MB = 1024L * KB
    private const val GB = 1024L * MB

    private fun oneDecimal(v: Long, unit: Long): String {
        val tenths = (v * 10 + unit / 2) / unit
        return if (tenths % 10 == 0L) "${tenths / 10}" else "${tenths / 10}٫${tenths % 10}"
    }

    /** "۴۵٪" from 0..1000 (whole percent, rounded down so 100٪ means done). */
    fun percent(permille: Int): String = PersianDigits.toPersian((permille.coerceIn(0, 1000) / 10).toString()) + "٪"

    private fun unitOf(total: Long): Pair<Long, String> = when {
        total >= GB -> GB to "گیگابایت"
        total >= MB -> MB to "مگابایت"
        else -> KB to "کیلوبایت"
    }

    /** One size: "۳٫۴ گیگابایت", "۲۴۰ مگابایت". */
    fun size(bytes: Long): String {
        val (u, name) = unitOf(bytes.coerceAtLeast(0))
        val v = if (u == GB) oneDecimal(bytes, u) else ((bytes + u / 2) / u).toString()
        return PersianDigits.toPersian(v) + " " + name
    }

    /** "۱٫۲ از ۳٫۴ گیگابایت" (both in the total's unit). */
    fun ofTotal(done: Long, total: Long): String {
        val (u, name) = unitOf(total.coerceAtLeast(0))
        fun f(b: Long) = if (u == GB) oneDecimal(b.coerceAtLeast(0), u) else ((b.coerceAtLeast(0) + u / 2) / u).toString()
        return PersianDigits.toPersian(f(done.coerceAtMost(total))) + " از " + PersianDigits.toPersian(f(total)) + " " + name
    }

    /** "۱۲ مگابایت در ثانیه", or null below 1 KB/s. */
    fun speed(bytesPerSecond: Double): String? {
        if (bytesPerSecond < 1024) return null
        val b = bytesPerSecond.toLong()
        val text = when {
            b >= GB -> oneDecimal(b, GB) + " گیگابایت"
            b >= 10 * MB -> ((b + MB / 2) / MB).toString() + " مگابایت"
            b >= MB -> oneDecimal(b, MB) + " مگابایت"
            else -> ((b + KB / 2) / KB).toString() + " کیلوبایت"
        }
        return PersianDigits.toPersian(text) + " در ثانیه"
    }

    /** "حدود ۳ دقیقه مانده", "کمتر از یک دقیقه مانده", "حدود ۱ ساعت و ۱۰ دقیقه مانده"; null when unknown. */
    fun timeLeft(seconds: Long?): String? {
        if (seconds == null || seconds < 0) return null
        if (seconds < 60) return "کمتر از یک دقیقه مانده"
        val minutes = (seconds + 30) / 60
        if (minutes < 60) return "حدود ${PersianDigits.toPersian(minutes.toString())} دقیقه مانده"
        val h = minutes / 60
        val m = (minutes % 60) / 5 * 5
        return if (m == 0L) "حدود ${PersianDigits.toPersian(h.toString())} ساعت مانده"
        else "حدود ${PersianDigits.toPersian(h.toString())} ساعت و ${PersianDigits.toPersian(m.toString())} دقیقه مانده"
    }

    /** "۳ از ۵ نسخه" */
    fun copies(done: Int, total: Int): String = PersianDigits.toPersian(done) + " از " + PersianDigits.toPersian(total) + " نسخه"
}
