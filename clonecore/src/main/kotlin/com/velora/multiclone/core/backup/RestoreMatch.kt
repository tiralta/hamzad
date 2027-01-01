package com.velora.multiclone.core.backup

/**
 * 0.2.46 (owner, 1 Jan 2027: «بازیابی رو زدم؛ در حالی که باید اطلاعات رو روی کلون‌هایی که داریم بیاره،
 * براشون کلون جدید ایجاد کرد»): which copy on this phone a backed-up copy IS, so a restore puts the
 * backup into that copy instead of making a second one.
 *
 * Pure logic. Passes, each over every copy not matched yet, each phone copy used at most once:
 *  1. "id":        a shared stable id (the backup's cloneId / lineage against the phone copy's own id
 *                  and the ids it was restored from). The phone copy whose OWN id is the backup's
 *                  cloneId wins over one that only came from it.
 *  2. "slot+name": same app, same slot (clone index), same name (both unnamed counts as the same).
 *  3. "name":      same app, the same non-empty name, in another slot (one candidate only).
 *  4. "slot":      same app, same slot, another name (the user renamed it after the backup).
 * Passes 2-4 are skipped when the backed-up copy has its own id (0.2.46+ backups), the phone copy has
 * ids, and none is shared: that copy is provably another one (e.g. another phone's own copy of the
 * same app). An older backup's only id («b:<install>/<pkg@slot>») never rules a copy out.
 */
object RestoreMatch {
    const val BY_ID = "id"
    const val BY_SLOT_NAME = "slot+name"
    const val BY_NAME = "name"
    const val BY_SLOT = "slot"

    data class Backed(
        val key: String,
        val packageName: String,
        val slot: Int,
        val customName: String?,
        /** The backup's cloneId as «c:<id>» plus its lineage; empty for older backups. */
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

    private fun norm(n: String?): String? = n?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()

    /** backup key -> the phone copy it is. */
    fun match(backed: List<Backed>, phone: List<Phone>): Map<String, Match> {
        val out = LinkedHashMap<String, Match>()
        val used = HashSet<String>() // "pkg@slot" of phone copies already matched
        fun free(p: Phone) = "${p.packageName}@${p.slot}" !in used
        fun take(b: Backed, p: Phone, how: String) { out[b.key] = Match(p.slot, how); used += "${p.packageName}@${p.slot}" }
        fun different(b: Backed, p: Phone) = b.ownId != null && p.ids.isNotEmpty() && b.ids.none { it in p.ids }

        // 1. ids: own id first, then any shared id
        for (b in backed) {
            if (b.ids.isEmpty()) continue
            val cands = phone.filter { it.packageName == b.packageName && free(it) && it.ids.any { id -> id in b.ids } }
            val best = cands.firstOrNull { b.ownId != null && it.ownId == b.ownId }
                ?: cands.firstOrNull { b.ownId != null && b.ownId in it.ids }
                ?: cands.minByOrNull { if (it.slot == b.slot) 0 else 1 }
            if (best != null) take(b, best, BY_ID)
        }
        // 2. same slot and same name
        for (b in backed) {
            if (b.key in out) continue
            val p = phone.firstOrNull { it.packageName == b.packageName && it.slot == b.slot && free(it) && !different(b, it) && norm(it.customName) == norm(b.customName) }
            if (p != null) take(b, p, BY_SLOT_NAME)
        }
        // 3. same non-empty name elsewhere (only when it is the one copy with that name)
        for (b in backed) {
            if (b.key in out) continue
            val n = norm(b.customName) ?: continue
            val cands = phone.filter { it.packageName == b.packageName && free(it) && !different(b, it) && norm(it.customName) == n }
            if (cands.size == 1) take(b, cands[0], BY_NAME)
        }
        // 4. same slot, renamed since
        for (b in backed) {
            if (b.key in out) continue
            val p = phone.firstOrNull { it.packageName == b.packageName && it.slot == b.slot && free(it) && !different(b, it) }
            if (p != null) take(b, p, BY_SLOT)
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
