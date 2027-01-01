package com.velora.multiclone.core.backup

/**
 * 0.2.38 (owner, real phone 0.2.37): a «بازیابی از پشتیبان» that keeps running when the user leaves
 * the screen, survives the process being killed, and restores copy by copy.
 *
 * This is the job's whole state, saved to a file after every change (encode / decode). Pure logic,
 * no Android: the runner in the app extracts and commits; this class decides what comes next and
 * what a restart may do.
 *
 * Per copy: QUEUED → RUNNING (its files go to a private staging folder; the copy does not exist
 * yet) → COMMITTING (saved BEFORE the copy is installed into its slot) → DONE (saved after its data,
 * keys and accounts are in place). A copy is visible to the user only from COMMITTING on, so a copy
 * opened early never has half its data.
 *
 * Restart ([resumeAfterRestart]): RUNNING goes back to QUEUED (its staging is thrown away and it is
 * extracted again; nothing was installed for it). COMMITTING stays COMMITTING: the runner finishes it
 * into the same slot (install is skipped when the slot already has it, moving the staged files is
 * repeatable). DONE is never touched again. So a restart never restores a copy twice.
 */
class RestoreJob(
    val id: String,
    val createdAt: Long,
    phase: Phase,
    items: List<Item>,
    order: List<String>,
) {
    enum class Phase { DRAFT, RUNNING, FINISHED }

    enum class State {
        /** Not chosen (draft unchecked), or its app is not on the phone. */
        SKIPPED,
        QUEUED, RUNNING, COMMITTING, DONE, CANCELLED, FAILED;

        val active get() = this == QUEUED || this == RUNNING || this == COMMITTING
    }

    class Item(
        val key: String,
        val packageName: String,
        val name: String,
        val bytes: Long,
        /** Position of the copy in the archive (copies are stored one after another, in this order). */
        val archiveIndex: Int,
        var targetSlot: Int,
        var state: State,
        /** Draft: chosen by the user (all by default). */
        var selected: Boolean = true,
        /** The phone app is missing: cannot be restored (shown, never queued). */
        val appMissing: Boolean = false,
        /** Bytes of this copy extracted so far (RUNNING only). */
        var doneBytes: Long = 0,
        var error: String? = null,
        /**
         * 0.2.46: the copy on this phone this backed-up copy is ([RestoreMatch]); -1 = none. With
         * [replace] the backup goes INTO that copy (its current data is moved aside first, never
         * deleted); without, it becomes a new copy in [newSlot].
         */
        val matchSlot: Int = -1,
        val matchHow: String? = null,
        val newSlot: Int = -1,
        var replace: Boolean = false,
    ) {
        val matched: Boolean get() = matchSlot >= 0
    }

    var phase: Phase = phase
        private set

    /**
     * 0.2.39 «بازیابی از Google Drive»: the backup is downloaded by the job itself (resumable) from
     * this Drive file of [driveAccount]; null = the file is already on the phone (folder / picked file).
     */
    var driveFileId: String? = null
    var driveAccount: String? = null
    var driveSize: Long = 0
    /** How the job's kept key opens the file: [KEY_PASSWORD] (Safe Backup) or [KEY_RING] (Google-account backup). */
    var keyKind: String = KEY_PASSWORD
    val fromDrive get() = driveFileId != null
    val items: List<Item> = items.toList()
    /** Queue order (keys); the archive order unless the user moved one up («بازیابی بعدی»). */
    private val order: MutableList<String> = order.toMutableList()
    var finishedAt: Long = 0
        private set
    /**
     * 0.2.47: duplicates this restore moved to «کلون‌های حذف‌شده» after filling the copies already on
     * the phone ([AutoDedupe]), as «pkg@slot:why». Set once, after the last copy; null = not run yet.
     */
    var dupsRemoved: List<String>? = null

    init {
        require(items.map { it.key }.toSet().size == items.size) { "duplicate copy in the job" }
    }

    fun item(key: String): Item? = items.firstOrNull { it.key == key }

    fun queueOrder(): List<String> = order.toList()

    // ---- draft ----

    fun select(key: String, on: Boolean) {
        check(phase == Phase.DRAFT)
        val i = item(key) ?: return
        if (!i.appMissing) i.selected = on
    }

    fun selectedCount() = items.count { it.selected && !it.appMissing }

    /**
     * 0.2.46 dialog choice for a matched copy: «جایگزینی اطلاعات نسخه‌های موجود» (true) or «ساخت نسخهٔ
     * جدید» (false). A new copy needs a free slot; false when there is none (nothing changed).
     */
    fun setReplace(key: String, on: Boolean): Boolean {
        check(phase == Phase.DRAFT)
        val i = item(key) ?: return false
        if (!i.matched) return false
        if (on) { i.replace = true; i.targetSlot = i.matchSlot; return true }
        if (i.newSlot < 0) return false
        i.replace = false; i.targetSlot = i.newSlot
        return true
    }

    /** Chosen copies that are already on the phone (the dialog lists them). */
    fun matchedSelected(): List<Item> = items.filter { it.selected && !it.appMissing && it.matched }

    /** Draft → running: chosen copies queued in archive order, the rest skipped. */
    fun start() {
        check(phase == Phase.DRAFT) { "already started" }
        for (i in items) {
            i.state = if (i.selected && !i.appMissing) State.QUEUED else State.SKIPPED
        }
        order.clear()
        order += items.sortedBy { it.archiveIndex }.filter { it.state == State.QUEUED }.map { it.key }
        phase = Phase.RUNNING
    }

    // ---- running ----

    /** A copy half-way through its commit: finished first, before anything new starts. */
    fun committing(): Item? = items.firstOrNull { it.state == State.COMMITTING }

    /** The next copy to extract, by queue order. */
    fun next(): Item? {
        if (phase != Phase.RUNNING) return null
        for (k in order) {
            val i = item(k) ?: continue
            if (i.state == State.QUEUED) return i
        }
        return null
    }

    /** «بازیابی بعدی»: a queued copy goes to the front of the queue. */
    fun restoreNext(key: String): Boolean {
        val i = item(key) ?: return false
        if (phase != Phase.RUNNING || i.state != State.QUEUED) return false
        order.remove(key); order.add(0, key)
        return true
    }

    /**
     * «لغو»: a queued or running copy is cancelled (the runner throws away a running copy's staging).
     * A copy being committed or done is never cancelled. Returns the state it had, or null.
     */
    fun cancel(key: String): State? {
        val i = item(key) ?: return null
        if (i.state != State.QUEUED && i.state != State.RUNNING) return null
        val was = i.state
        i.state = State.CANCELLED
        i.doneBytes = 0
        return was
    }

    fun markRunning(i: Item) { check(i.state == State.QUEUED); i.state = State.RUNNING; i.doneBytes = 0 }

    /** Extracted: the slot is fixed and saved before anything is installed. */
    fun markCommitting(i: Item, slot: Int) {
        check(i.state == State.RUNNING) { "commit of ${i.key} in ${i.state}" }
        i.targetSlot = slot; i.state = State.COMMITTING; i.doneBytes = i.bytes
    }

    fun markDone(i: Item) { check(i.state == State.COMMITTING); i.state = State.DONE; i.error = null; i.doneBytes = i.bytes }

    fun markFailed(i: Item, error: String) {
        if (i.state == State.DONE || i.state == State.CANCELLED) return
        i.state = State.FAILED; i.error = error; i.doneBytes = 0
    }

    /**
     * 0.2.41 (owner: some copies did not come back at all): a copy that failed for a reason that may
     * pass (the engine busy or restarting, an install or file error) goes back to the end of the
     * queue. The runner does this once per copy; reasons that cannot pass ([retryable]) are final.
     */
    fun requeue(i: Item): Boolean {
        if (phase != Phase.RUNNING || i.state != State.FAILED || !retryable(i.error)) return false
        i.state = State.QUEUED; i.error = null; i.doneBytes = 0
        order.remove(i.key); order += i.key
        return true
    }

    /** The copies restored so far, in the backup's order (for the layout, pins and favorites). */
    fun doneInArchiveOrder(): List<Item> = items.filter { it.state == State.DONE }.sortedBy { it.archiveIndex }

    fun progress(i: Item, bytes: Long) { if (i.state == State.RUNNING) i.doneBytes = bytes.coerceIn(0, i.bytes.coerceAtLeast(bytes)) }

    val isFinished: Boolean get() = phase == Phase.RUNNING && items.none { it.state.active } || phase == Phase.FINISHED

    fun finish(at: Long) { if (phase == Phase.RUNNING) { phase = Phase.FINISHED; finishedAt = at } }

    /**
     * After the process was killed: RUNNING copies go back to the queue (keys returned: their
     * staging must be thrown away). COMMITTING and DONE stay as they are.
     */
    fun resumeAfterRestart(): List<String> {
        val back = items.filter { it.state == State.RUNNING }
        for (i in back) { i.state = State.QUEUED; i.doneBytes = 0 }
        return back.map { it.key }
    }

    /**
     * The slot this copy goes into. Its planned slot unless the phone now has a copy there that is
     * not this job's (the user made a new copy meanwhile): then the lowest slot free on the phone and
     * not planned for another copy of this job. Null when none is left. [installed]: slots of this
     * app on the phone now. Called for a RUNNING copy only (a COMMITTING one keeps its slot: the
     * phone copy there is its own, from the interrupted commit).
     */
    fun slotFor(i: Item, installed: Set<Int>, maxPerApp: Int): Int? {
        // 0.2.46: into the matched copy (it is on the phone: that is the point)
        if (i.replace && i.matched) return i.matchSlot
        if (i.targetSlot !in installed) return i.targetSlot
        val planned = items.filter { it !== i && it.packageName == i.packageName && (it.state.active || it.state == State.DONE) && !it.replace }
            .mapTo(HashSet()) { it.targetSlot }
        return (0 until maxPerApp).firstOrNull { it !in installed && it !in planned }
    }

    // ---- numbers for the screen and the notification ----

    /** The copies this run restores (not skipped / cancelled / failed). */
    private fun counted() = items.filter { it.state.active || it.state == State.DONE }

    val totalBytes: Long get() = counted().sumOf { it.bytes }
    val doneBytes: Long get() = counted().sumOf { if (it.state == State.DONE || it.state == State.COMMITTING) it.bytes else if (it.state == State.RUNNING) it.doneBytes else 0 }
    val totalCopies: Int get() = counted().size
    val doneCopies: Int get() = items.count { it.state == State.DONE }
    val current: Item? get() = items.firstOrNull { it.state == State.COMMITTING } ?: items.firstOrNull { it.state == State.RUNNING }

    /** 0..1000 */
    val permille: Int get() {
        val t = totalBytes
        if (t <= 0L) return if (totalCopies == 0) 0 else doneCopies * 1000 / totalCopies
        return (doneBytes * 1000 / t).toInt().coerceIn(0, 1000)
    }

    fun count(s: State) = items.count { it.state == s }

    // ---- file ----

    fun encode(): String = MiniJson.write(linkedMapOf(
        "v" to 1,
        "id" to id,
        "createdAt" to createdAt,
        "finishedAt" to finishedAt,
        "phase" to phase.name,
        "driveFile" to driveFileId,
        "driveAccount" to driveAccount,
        "driveSize" to driveSize,
        "keyKind" to keyKind,
        "dupsRemoved" to dupsRemoved,
        "order" to order.toList(),
        "items" to items.map {
            linkedMapOf(
                "key" to it.key, "package" to it.packageName, "name" to it.name, "bytes" to it.bytes,
                "index" to it.archiveIndex, "slot" to it.targetSlot, "state" to it.state.name,
                "selected" to it.selected, "appMissing" to it.appMissing, "error" to it.error,
                "matchSlot" to it.matchSlot, "matchHow" to it.matchHow, "newSlot" to it.newSlot, "replace" to it.replace,
            )
        },
    ))

    companion object {
        /** Failure reasons that a second try cannot change (no key, file unreadable, Drive gone, no slot). */
        private val FINAL_ERRORS = setOf("key", "open", "missing", "drive", "drive_consent", "no_slot", "damaged", "cancelled")
        fun retryable(error: String?): Boolean = error != null && error !in FINAL_ERRORS

        const val KEY_PASSWORD = "password"
        const val KEY_RING = "ring"

        /**
         * A draft for the copies of a backup: all chosen, slots from the planner. 0.2.46: a copy
         * already on the phone ([Entry.matchSlot]) goes into it by default («جایگزینی», the dialog's
         * default); it can still become a new copy in its planned free slot.
         */
        fun draft(id: String, at: Long, entries: List<Entry>): RestoreJob {
            val items = entries.mapIndexed { idx, e ->
                val matched = e.matchSlot >= 0 && !e.appMissing
                val slot = if (matched) e.matchSlot else e.targetSlot
                Item(e.key, e.packageName, e.name, e.bytes, idx, slot, State.QUEUED, selected = slot >= 0 && !e.appMissing,
                    appMissing = e.appMissing || slot < 0, error = if (slot < 0 && !e.appMissing) "no_slot" else null,
                    matchSlot = if (matched) e.matchSlot else -1, matchHow = if (matched) e.matchHow else null,
                    newSlot = e.targetSlot, replace = matched)
            }
            return RestoreJob(id, at, Phase.DRAFT, items, items.map { it.key })
        }

        class Entry(val key: String, val packageName: String, val name: String, val bytes: Long, val targetSlot: Int, val appMissing: Boolean,
                    val matchSlot: Int = -1, val matchHow: String? = null)

        @Suppress("UNCHECKED_CAST")
        fun decode(text: String): RestoreJob {
            val m = MiniJson.parseObject(text)
            val items = (m["items"] as? List<Map<String, Any?>> ?: emptyList()).map { o ->
                Item(
                    key = o.str("key")!!, packageName = o.str("package")!!, name = o.str("name") ?: "",
                    bytes = o.long("bytes") ?: 0, archiveIndex = o.int("index") ?: 0, targetSlot = o.int("slot") ?: 0,
                    state = State.valueOf(o.str("state") ?: "QUEUED"), selected = o["selected"] as? Boolean ?: true,
                    appMissing = o["appMissing"] as? Boolean ?: false, error = o.str("error"),
                    matchSlot = o.int("matchSlot") ?: -1, matchHow = o.str("matchHow"), newSlot = o.int("newSlot") ?: -1,
                    replace = o["replace"] as? Boolean ?: false,
                )
            }
            val job = RestoreJob(m.str("id")!!, m.long("createdAt") ?: 0, Phase.valueOf(m.str("phase") ?: "DRAFT"), items,
                (m["order"] as? List<Any?>)?.mapNotNull { it as? String } ?: items.map { it.key })
            job.finishedAt = m.long("finishedAt") ?: 0
            job.driveFileId = m.str("driveFile")
            job.driveAccount = m.str("driveAccount")
            job.driveSize = m.long("driveSize") ?: 0
            job.keyKind = m.str("keyKind") ?: KEY_PASSWORD
            job.dupsRemoved = (m["dupsRemoved"] as? List<Any?>)?.mapNotNull { it as? String }
            return job
        }
    }
}
