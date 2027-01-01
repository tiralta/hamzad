package com.velora.multiclone.backup

import top.niunaijun.blackbox.core.softks.FullRestore
import java.io.File

/**
 * 0.2.46 (owner: a restore into a phone that already had the copies made duplicates): each copy's
 * stable id and where it came from, in its own keystore folder (blackbox/keystore/<slot>/<pkg>/
 * origin.txt, next to its ANDROID_ID: it goes into the trash and back with the copy, and a new copy
 * in that slot starts without it). Lines:
 *   id<TAB><random id>              made once, the first time the copy is backed up or restored
 *   src<TAB><source id>             one per id it was restored from («c:<id>», «b:<install>/<pkg@slot>»)
 *   restored<TAB><ms><TAB><job><TAB><how>   the last restore into it (how: new | replace | merge)
 * Copies restored before 0.2.46 have no file; their restore mark (FullRestore restored_from.txt)
 * still tells when they were restored ([restoreMark]).
 */
object CloneOrigin {
    const val FILE = "origin.txt"

    /** Debug builds only (restorematch smoke): restore like 0.2.45 (no origin written). */
    @Volatile var debugLikeOld = false

    data class Origin(val id: String?, val sources: List<String>, val restoredAt: Long, val job: String?, val how: String?)

    private fun file(slot: Int, pkg: String) = File(FullRestore.dir(slot, pkg), FILE)

    fun read(slot: Int, pkg: String): Origin = runCatching { parse(file(slot, pkg).takeIf { it.isFile }?.readText()) }.getOrDefault(Origin(null, emptyList(), 0, null, null))

    fun parse(text: String?): Origin {
        if (text == null) return Origin(null, emptyList(), 0, null, null)
        var id: String? = null; val src = ArrayList<String>(); var at = 0L; var job: String? = null; var how: String? = null
        for (l in text.lineSequence()) {
            val p = l.split('\t')
            when (p[0]) {
                "id" -> id = p.getOrNull(1)?.takeIf { it.isNotBlank() }
                "src" -> p.getOrNull(1)?.takeIf { it.isNotBlank() && it !in src }?.let { src += it }
                "restored" -> { at = p.getOrNull(1)?.toLongOrNull() ?: 0; job = p.getOrNull(2); how = p.getOrNull(3) }
            }
        }
        return Origin(id, src, at, job, how)
    }

    private fun write(slot: Int, pkg: String, o: Origin) {
        val sb = StringBuilder()
        o.id?.let { sb.append("id\t").append(it).append('\n') }
        for (s in o.sources.distinct().take(64)) sb.append("src\t").append(s.replace('\t', ' ').replace('\n', ' ')).append('\n')
        if (o.restoredAt > 0) sb.append("restored\t").append(o.restoredAt).append('\t').append(o.job ?: "").append('\t').append(o.how ?: "").append('\n')
        val f = file(slot, pkg)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, "$FILE.tmp")
        tmp.writeText(sb.toString())
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    private fun newId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(20)

    /** The copy's own id, made now when it has none. */
    fun ensureId(slot: Int, pkg: String): String {
        val o = read(slot, pkg)
        o.id?.let { return it }
        val id = newId()
        runCatching { write(slot, pkg, o.copy(id = id)) }
        return id
    }

    /** The ids that say which copy this is: «c:<own id>» and where it came from. */
    fun ids(o: Origin): Set<String> = (listOfNotNull(o.id?.let { "c:$it" }) + o.sources).toSet()

    /**
     * After a restore into [slot]: keeps [keep] (the copy's origin before a «جایگزینی», which moved
     * its folder aside) and adds [sources]. A new copy gets a new id (never the backup's own, so a
     * copy restored «as new» next to the original stays another copy).
     */
    fun recordRestore(slot: Int, pkg: String, sources: List<String>, job: String, how: String, keep: Origin? = null) {
        if (debugLikeOld) return
        runCatching {
            val now = read(slot, pkg)
            val id = keep?.id ?: now.id ?: newId()
            write(slot, pkg, Origin(id, ((keep?.sources ?: emptyList()) + now.sources + sources).distinct(), System.currentTimeMillis(), job, how))
        }.onFailure { com.velora.multiclone.CrashLog.record("clone origin $pkg@$slot", it) }
    }

    /** Copies restored by 0.2.38–0.2.45: (time, job) of their last restore, from the restore mark. */
    fun restoreMark(slot: Int, pkg: String): Pair<Long, String>? = runCatching {
        val f = File(FullRestore.dir(slot, pkg), FullRestore.RESTORED)
        if (!f.isFile) return@runCatching null
        val p = f.readText().trim().lineSequence().firstOrNull()?.split('\t') ?: return@runCatching null
        val at = p.getOrNull(1)?.trim()?.toLongOrNull() ?: f.lastModified()
        at to (p.getOrNull(0) ?: "")
    }.getOrNull()
}
