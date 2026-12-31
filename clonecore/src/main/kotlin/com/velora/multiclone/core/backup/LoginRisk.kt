package com.velora.multiclone.core.backup

/**
 * 0.2.44 (owner 31 Dec): after a restore (same phone or another phone) the user sees which copies
 * may ask for one sign-in, and why. Pure rules (unit tested).
 *  - CHIP: when backed up, the copy kept a key in that phone's hardware keystore (a key from before
 *    «بازگردانی کامل», or one software could not stand in for). Hardware keys never leave a phone.
 *  - LEGACY: it used the shared key of Hamzad versions before 0.2.9 (also in the chip).
 *  - MISSING: after the restore the copy looked for a key that came with neither the backup nor
 *    this phone (seen at run time; the most direct sign).
 *  - FULL_RESTORE_OFF: «بازگردانی کامل حساب» was off for it, so its keys were in the chip.
 * No reason = everything the copy keeps came back (data, software keys, identity, accounts).
 */
object LoginRisk {
    /**
     * DUPLICATE (0.2.44, owner 31 Dec 22:54): the same copy (same device identity, same session)
     * now runs twice: in another slot here, or in the old app still installed on this phone. A
     * server that rotates sessions sees one device twice and signs both out.
     */
    enum class Reason { CHIP, LEGACY, MISSING, FULL_RESTORE_OFF, DUPLICATE }

    const val LEGACY_REASON = "shared key from before 0.2.9"

    fun reasons(e: BackupManifest.Entry, missingAfterRestore: Collection<String> = emptyList()): List<Reason> {
        val out = ArrayList<Reason>()
        if (!e.fullRestore && e.hardwareKeys != false) out += Reason.FULL_RESTORE_OFF
        val legacy = e.hardwareKeyReasons.any { it == LEGACY_REASON }
        // 0.2.45 «ضبط کلید»: the chip operations were recorded in the old app and are answered here;
        // whether they were enough shows at run time (MISSING)
        val recorded = e.hwOps > 0
        if (legacy && !recorded) out += Reason.LEGACY
        if (e.hardwareKeys == true && !recorded && (!legacy || e.hardwareKeyReasons.size > 1)) out += Reason.CHIP
        if (missingAfterRestore.isNotEmpty()) out += Reason.MISSING
        return out
    }

    /** One line per restored copy with a reason, for the saved summary: "key<TAB>REASON,REASON". */
    fun lines(entries: List<BackupManifest.Entry>, missing: (BackupManifest.Entry) -> Collection<String> = { emptyList() }): List<String> =
        entries.mapNotNull { e -> reasons(e, missing(e)).takeIf { it.isNotEmpty() }?.let { e.key + "\t" + it.joinToString(",") } }

    fun parse(line: String): Pair<String, List<Reason>>? {
        val t = line.indexOf('\t')
        if (t <= 0) return null
        val rs = line.substring(t + 1).split(',').mapNotNull { n -> Reason.values().firstOrNull { it.name == n } }
        return if (rs.isEmpty()) null else line.substring(0, t) to rs
    }
}
