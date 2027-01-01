package com.velora.multiclone.core

/**
 * 0.2.50 (owner 2027-01-02): the messenger-style home («ظاهر صفحهٔ اصلی: تلگرامی»), the pure rules
 * behind it: which home the user picked, the folder tabs, the rows of a tab (pinned copies first),
 * the search filter and the row's time label (today: clock, this week: weekday, else the Jalali
 * date). Layout and behaviour follow Telegram Android's chat list (studied only for its metrics and
 * behaviour; no Telegram code or asset is used, see NOTICE).
 */
object TgHomeRules {
    const val STYLE_TELEGRAM = "telegram"
    const val STYLE_CLASSIC = "classic"

    /** The stored choice; anything unknown or unset is the default, the messenger-style home. */
    fun style(raw: String?): String = if (raw == STYLE_CLASSIC) STYLE_CLASSIC else STYLE_TELEGRAM

    /** One folder tab. [folderId] null = «همه». [unread]: a count to show (0 = nothing shown). */
    data class Tab(val folderId: String?, val title: String, val unread: Int = 0)

    /** «همه» then every folder of [layout] in the user's order (only when there is at least one folder). */
    fun tabs(layout: HomeLayout, live: List<String>, allTitle: String = "همه"): List<Tab> {
        val folders = HomeLayouts.resolve(layout, live).filterIsInstance<HomeItem.Folder>().map { it.folder }
        // a folder the grid does not place (no live member) is still a tab: it was made by the user
        val rest = layout.folders.filter { f -> folders.none { it.id == f.id } }
        val all = folders + rest
        if (all.isEmpty()) return emptyList()
        return listOf(Tab(null, allTitle)) + all.map { Tab(it.id, it.name) }
    }

    /**
     * The copy keys of tab [folderId] (null = «همه»), in order: the user's home order with every
     * folder's copies in place (folder order), then the [pinned] copies (pin order) moved to the top.
     */
    fun rows(layout: HomeLayout, live: List<String>, pinned: List<String>, folderId: String?): List<String> {
        val liveSet = live.toHashSet()
        val flat = ArrayList<String>()
        for (item in HomeLayouts.resolve(layout, live)) when (item) {
            is HomeItem.Copy -> flat.add(item.key)
            is HomeItem.Folder -> if (folderId == null || item.folder.id == folderId) flat.addAll(item.members)
        }
        // copies the layout does not know yet (new) keep the list order
        if (folderId == null) for (k in live) if (k !in flat) flat.add(k)
        val base = if (folderId == null) flat.distinct()
            else flat.filter { k -> layout.folder(folderId)?.members?.contains(k) == true }.distinct()
        val pins = pinned.filter { it in liveSet && it in base }
        return pins + base.filter { it !in pins }
    }

    /** Arabic ي/ك/ة and the zero-width non-joiner folded, lower case: «کلاب» finds «كلاب». */
    fun normalize(s: String): String = buildString(s.length) {
        for (c in s.lowercase()) when (c) {
            'ي', 'ى' -> append('ی')
            'ك' -> append('ک')
            'ة' -> append('ه')
            '\u200c', '\u200f', '\u200e' -> {}
            else -> append(c)
        }
    }.trim()

    /** Keys whose name or package contains [query] (blank query = all), order kept. */
    fun <T> filter(items: List<T>, query: String?, name: (T) -> String, pkg: (T) -> String): List<T> {
        val q = normalize(query ?: "")
        if (q.isEmpty()) return items
        return items.filter { normalize(name(it)).contains(q) || pkg(it).lowercase().contains(q) }
    }

    private const val DAY_MS = 86_400_000L
    private val WEEKDAYS = arrayOf("دوشنبه", "سه‌شنبه", "چهارشنبه", "پنجشنبه", "جمعه", "شنبه", "یکشنبه")
    val JALALI_MONTHS = arrayOf("فروردین", "اردیبهشت", "خرداد", "تیر", "مرداد", "شهریور", "مهر", "آبان", "آذر", "دی", "بهمن", "اسفند")

    /**
     * Telegram-style time of the row (when the copy was last opened), Persian digits:
     * same day «۱۴:۰۵», the day before «دیروز», within 7 days the weekday, same Jalali year «۱۲ دی»,
     * else «۱۴۰۴/۱۰/۱۲». [offsetMs]: the phone's time zone offset at [then]. null/0 = «» (never opened).
     */
    fun timeLabel(now: Long, then: Long?, offsetMs: Long): String {
        if (then == null || then <= 0L) return ""
        val dNow = Math.floorDiv(now + offsetMs, DAY_MS)
        val tLocal = then + offsetMs
        val dThen = Math.floorDiv(tLocal, DAY_MS)
        val diff = dNow - dThen
        if (diff <= 0L) {
            val min = Math.floorMod(tLocal, DAY_MS) / 60_000L
            return PersianDigits.toPersian("%02d:%02d".format(min / 60, min % 60))
        }
        if (diff == 1L) return "دیروز"
        if (diff < 7L) return WEEKDAYS[Math.floorMod(dThen + 3, 7L).toInt()]
        val (jy, jm, jd) = jalali(dThen)
        val (ny, _, _) = jalali(dNow)
        return if (jy == ny) PersianDigits.toPersian("$jd ") + JALALI_MONTHS[jm - 1]
            else PersianDigits.toPersian("$jy/${"%02d".format(jm)}/${"%02d".format(jd)}")
    }

    /** Jalali (year, month 1-12, day) of the day [epochDay] days after 1970-01-01. */
    fun jalali(epochDay: Long): Triple<Int, Int, Int> {
        val (gy, gm, gd) = civil(epochDay)
        return gregorianToJalali(gy, gm, gd)
    }

    /** Gregorian (y, m, d) of an epoch day (days-from-civil inverse, proleptic Gregorian). */
    fun civil(epochDay: Long): Triple<Int, Int, Int> {
        val z = epochDay + 719468
        val era = Math.floorDiv(z, 146097L)
        val doe = z - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = (doy - (153 * mp + 2) / 5 + 1).toInt()
        val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
        return Triple((if (m <= 2) y + 1 else y).toInt(), m, d)
    }

    /** Gregorian date to the Jalali (Solar Hijri) calendar, arithmetic (33-year cycle) method. */
    fun gregorianToJalali(gy: Int, gm: Int, gd: Int): Triple<Int, Int, Int> {
        val gdm = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334)
        val gy2 = if (gm > 2) gy + 1 else gy
        var days = 355666L + 365L * gy + (gy2 + 3) / 4 - (gy2 + 99) / 100 + (gy2 + 399) / 400 + gd + gdm[gm - 1]
        var jy = -1595 + 33 * (days / 12053).toInt()
        days %= 12053
        jy += 4 * (days / 1461).toInt()
        days %= 1461
        if (days > 365) {
            jy += ((days - 1) / 365).toInt()
            days = (days - 1) % 365
        }
        val jm = if (days < 186) 1 + (days / 31).toInt() else 7 + ((days - 186) / 30).toInt()
        val jd = 1 + if (days < 186) (days % 31).toInt() else ((days - 186) % 30).toInt()
        return Triple(jy, jm, jd)
    }

    /** The selection bar's pin action: pins all when any selected copy is not pinned, else unpins all. */
    fun pinAll(selected: Collection<String>, pinned: Collection<String>): Boolean = selected.any { it !in pinned }
}
