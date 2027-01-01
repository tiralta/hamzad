package com.velora.multiclone.core.backup

/**
 * 0.2.46 (owner, 1 Jan 2027: «بازیابی رو زدم؛ در حالی که باید اطلاعات رو روی کلون‌هایی که داریم بیاره،
 * براشون کلون جدید ایجاد کرد»): which copy on this phone a backed-up copy IS, so a restore puts the
 * backup into that copy instead of making a second one.
 *
 * 0.2.47 (owner, real phone after 0.2.46: duplicates not recognised; when the app already has a copy, the
 * restore replaces it by itself and never makes a new copy): the primary key is the app (source
 * package). Within one app, EVERY backed-up copy goes into a copy already on the phone while one is
 * left; a new copy is made only for backed-up copies beyond the phone's copies of that app. 0.2.46
 * fell back from ids only to "same slot" or a unique custom name and refused copies whose ids
 * differed: unnamed copies («Atomic Mail ۱…۴», «Chrome ۱») in slots shifted by an earlier duplicate
 * restore, or after the user deleted the first set, matched nothing and became new copies.
 *
 * Pure logic. Per app, passes over the copies not matched yet, each phone copy used at most once:
 *  1. "id":        a shared stable id (the backup's cloneId / lineage / «b:<install>/<pkg@slot>» against
 *                  the phone copy's own id and the ids it was restored from). Own id first.
 *  2. "name":      the same non-empty name («X» and «X (2)» / «X ۲» count as the same name only when
 *                  nothing matches exactly); same slot first, then the lowest slot.
 *  3. "slot":      the same copy number (slot).
 *  4. "order":     the rest, both sides in slot order.
 */
object RestoreMatch {
    const val BY_ID = "id"
    const val BY_NAME = "name"
    const val BY_SLOT = "slot"
    const val BY_ORDER = "order"
    /** Kept for the report / older job files. */
    const val BY_SLOT_NAME = "slot+name"

    data class Backed(
        val key: String,
        val packageName: String,
        val slot: Int,
        val customName: String?,
        /** The backup's cloneId as «c:<id>» plus its lineage plus «b:<install>/<key>». */
        val ids: Set<String>,
        /** «c:<cloneId>» when the backup has one. */
        val ownId: String? = null,
    )

    data class Phone(
        val packageName: String,
        val slot: Int,
        val customName: String?,
        /** «c:<own id>» plus the ids it was restored from; empty for copies restored before 0.2.46. */
        val ids: Set<String>,
        val ownId: String? = null,
    )

    data class Match(val slot: Int, val how: String)

    private val PERSIAN = "۰۱۲۳۴۵۶۷۸۹"
    private val ARABIC = "٠١٢٣٤٥٦٧٨٩"

    /** Trimmed, lower case, Persian/Arabic digits as ASCII, no direction marks, single spaces. */
    fun norm(n: String?): String? {
        if (n == null) return null
        val sb = StringBuilder()
        for (ch in n) {
            val p = PERSIAN.indexOf(ch); val a = ARABIC.indexOf(ch)
            when {
                p >= 0 -> sb.append('0' + p)
                a >= 0 -> sb.append('0' + a)
                ch in "\u200e\u200f\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069\u200c\u200d\ufeff" -> sb.append(if (ch == '\u200c') ' ' else '\u0000')
                else -> sb.append(ch)
            }
        }
        val s = sb.toString().replace("\u0000", "").replace(Regex("\\s+"), " ").trim().lowercase()
        return s.takeIf { it.isNotEmpty() }
    }

    /** The name without a copy counter: «X (2)», «X 2», «X - 2», «X copy» -> «x». */
    fun baseName(n: String?): String? {
        var s = norm(n) ?: return null
        s = s.replace(Regex("\\s*[\\(\\[]\\s*\\d+\\s*[\\)\\]]$"), "")
            .replace(Regex("\\s*[-_#.]?\\s*\\d+$"), "")
            .replace(Regex("\\s*(copy|کپی|تکراری)$"), "")
            .trim()
        return s.takeIf { it.isNotEmpty() } ?: norm(n)
    }

    /** backup key -> the phone copy it is. */
    fun match(backed: List<Backed>, phone: List<Phone>): Map<String, Match> {
        val out = LinkedHashMap<String, Match>()
        for ((pkg, bs0) in backed.groupBy { it.packageName }) {
            val bs = bs0.sortedBy { it.slot }
            val ps = phone.filter { it.packageName == pkg }.sortedBy { it.slot }
            if (ps.isEmpty()) continue
            val used = HashSet<Int>()
            fun free(p: Phone) = p.slot !in used
            fun take(b: Backed, p: Phone, how: String) { out[b.key] = Match(p.slot, how); used += p.slot }
            fun left() = bs.filter { it.key !in out }
            // 1. ids: own id first, then any shared id
            for (b in left()) {
                if (b.ids.isEmpty()) continue
                val cands = ps.filter { free(it) && it.ids.any { id -> id in b.ids } }
                val best = cands.firstOrNull { b.ownId != null && it.ownId == b.ownId }
                    ?: cands.firstOrNull { b.ownId != null && b.ownId in it.ids }
                    ?: cands.minByOrNull { if (it.slot == b.slot) -1 else it.slot }
                if (best != null) take(b, best, BY_ID)
            }
            // 2a. exact non-empty name (same slot first)
            for (b in left()) {
                val n = norm(b.customName) ?: continue
                val p = ps.filter { free(it) && norm(it.customName) == n }.minByOrNull { if (it.slot == b.slot) -1 else it.slot }
                if (p != null) take(b, p, BY_NAME)
            }
            // 2b. the same name without a copy counter («X» / «X (2)»)
            for (b in left()) {
                val n = baseName(b.customName) ?: continue
                val p = ps.filter { free(it) && it.customName != null && baseName(it.customName) == n }.minByOrNull { if (it.slot == b.slot) -1 else it.slot }
                if (p != null) take(b, p, BY_NAME)
            }
            // 3. same copy number
            for (b in left()) {
                val p = ps.firstOrNull { free(it) && it.slot == b.slot }
                if (p != null) take(b, p, BY_SLOT)
            }
            // 4. the rest in order
            val rest = ps.filter { free(it) }
            for ((b, p) in left().zip(rest)) take(b, p, BY_ORDER)
        }
        return out
    }

    /** The ids a restored copy keeps: where it came from (its own id is kept apart). */
    fun sourcesOf(cloneId: String?, lineage: List<String>, backupInstallId: String, key: String): List<String> {
        val s = LinkedHashSet<String>()
        cloneId?.let { s += "c:$it" }
        s += lineage
        if (backupInstallId.isNotBlank()) s += "b:$backupInstallId/$key"
        return s.toList().take(64)
    }
}

/**
 * 0.2.47 (owner, 1 Jan 2027 17:24: the restore also removes duplicates by itself, no button): after a
 * restore filled the copies already on the phone, which OTHER copies of the same apps are duplicates
 * an earlier restore made (e.g. 0.2.45 restored the same backup twice) and go to «کلون‌های حذف‌شده»
 * (30 days, restorable). Pure logic; when unsure, a copy is kept.
 *
 * A candidate is a copy of an app this restore filled (at least one copy DONE into an existing copy),
 * that this restore did not touch, and that a restore made (a restore mark of another restore). It is
 * a duplicate of a copy this restore filled ONLY with a definite marker: a shared source id, or the
 * same device identity (ANDROID_ID carried from one backup entry). Names and times are never enough
 * (owner 1 Jan 2027 18:13: nothing may be deleted by mistake). A copy never restored (made by the
 * user, e.g. a second copy with its own data) is never removed; an uncertain copy is left untouched.
 */
object AutoDedupe {
    data class Copy(
        val packageName: String,
        val slot: Int,
        val customName: String?,
        val sources: Set<String>,
        /** When a restore put it here (0 = never restored / unknown) and which restore. */
        val restoredAt: Long,
        val restoreJob: String?,
        /** Its own ANDROID_ID, or null. */
        val identity: String?,
    )

    data class Removal(val copy: Copy, val duplicateOf: Int, val why: String)

    /**
     * [filled]: package -> slots this restore put backup data into (DONE). [touched]: package -> every
     * slot this restore targeted (done or not). [copies]: every copy on the phone now.
     */
    fun plan(jobId: String, filled: Map<String, Set<Int>>, touched: Map<String, Set<Int>>, copies: List<Copy>): List<Removal> {
        val out = ArrayList<Removal>()
        for ((pkg, slots) in filled) {
            if (slots.isEmpty()) continue
            val group = copies.filter { it.packageName == pkg }
            val refs = group.filter { it.slot in slots }
            if (refs.isEmpty()) continue
            val mine = touched[pkg] ?: slots
            for (c in group.sortedBy { it.slot }) {
                if (c.slot in mine) continue
                if (c.restoredAt <= 0 || c.restoreJob.isNullOrBlank() || c.restoreJob == jobId) continue
                var why: String? = null; var of = -1
                for (r in refs) {
                    why = when {
                        c.sources.isNotEmpty() && c.sources.any { it in r.sources } -> "source"
                        c.identity != null && c.identity == r.identity -> "identity"
                        // 0.2.47 (owner 18:13): a name or a time alone is never enough
                        else -> null
                    }
                    if (why != null) { of = r.slot; break }
                }
                if (why != null) out += Removal(c, of, why)
            }
        }
        return out
    }
}

/**
 * 0.2.46 «ادغام نسخه‌های تکراری»: pairs of copies on this phone that are the same backed-up copy restored
 * twice (original + duplicate). Pure logic.
 *  - sure ("id"): both were restored from a shared source id (recorded since 0.2.46); the duplicate is
 *    the one restored later.
 *  - probable («احتمالی», "guess"): copies restored by 0.2.45 carry no source id. Same app, both
 *    restored (restore mark), by DIFFERENT restores, and the same device identity (the backup's
 *    ANDROID_ID: a copy restored twice from one backup entry has it twice) or, without identities, the
 *    same name; the later restore's copy is the duplicate. Pairs are made in slot order.
 */
object DuplicateFinder {
    data class Copy(
        val packageName: String,
        val slot: Int,
        val customName: String?,
        val ownId: String?,
        val sources: Set<String>,
        /** When a restore put it here (0 = never restored / unknown) and which restore. */
        val restoredAt: Long,
        val restoreJob: String?,
        /** Its own ANDROID_ID (restored with it), or null. */
        val identity: String?,
    )

    data class Pair(val original: Copy, val duplicate: Copy, val sure: Boolean)

    private fun norm(n: String?): String? = n?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()

    fun find(copies: List<Copy>): List<Pair> {
        val out = ArrayList<Pair>()
        val used = HashSet<String>()
        fun k(c: Copy) = "${c.packageName}@${c.slot}"
        fun earlier(a: Copy, b: Copy): Boolean =
            if (a.restoredAt != b.restoredAt) a.restoredAt < b.restoredAt else a.slot < b.slot
        for ((_, group) in copies.groupBy { it.packageName }) {
            val sorted = group.sortedWith(compareBy({ it.restoredAt }, { it.slot }))
            // sure pairs: shared source ids (own ids are not sources: two copies made «as new» from the same
            // backup share the backup's source, which is exactly a duplicate)
            for (dup in sorted.reversed()) {
                if (k(dup) in used || dup.sources.isEmpty()) continue
                val orig = sorted.firstOrNull { o ->
                    o !== dup && k(o) !in used && earlier(o, dup) &&
                        (o.sources.any { it in dup.sources } || (o.ownId != null && o.ownId in dup.sources))
                } ?: continue
                out += Pair(orig, dup, sure = true); used += k(orig); used += k(dup)
            }
            // probable pairs (0.2.45 restores): different restores, same identity, else same name
            val left = sorted.filter { k(it) !in used && it.restoredAt > 0 && it.restoreJob != null }
            for (dup in left.sortedWith(compareBy({ -it.restoredAt }, { it.slot }))) {
                if (k(dup) in used) continue
                val older = left.filter { o -> o !== dup && k(o) !in used && o.restoreJob != dup.restoreJob && earlier(o, dup) }
                val orig = older.filter { it.identity != null && it.identity == dup.identity }.minByOrNull { it.slot }
                    ?: if (dup.identity == null) older.filter { it.identity == null && norm(it.customName) == norm(dup.customName) }.minByOrNull { it.slot } else null
                if (orig != null) { out += Pair(orig, dup, sure = false); used += k(orig); used += k(dup) }
            }
        }
        return out.sortedWith(compareBy({ it.original.packageName }, { it.original.slot }))
    }
}
