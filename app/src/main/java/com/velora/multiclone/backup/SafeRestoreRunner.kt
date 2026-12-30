package com.velora.multiclone.backup

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.velora.multiclone.CrashLog
import com.velora.multiclone.core.backup.BackupArchive
import com.velora.multiclone.core.backup.BackupCrypto
import com.velora.multiclone.core.backup.BackupManifest
import com.velora.multiclone.core.backup.PasswordKey
import com.velora.multiclone.core.backup.RestoreJob
import com.velora.multiclone.core.backup.TransferRate
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 0.2.38 (owner, real phone 0.2.37: leaving the restore screen started the restore over).
 *
 * «بازیابی از پشتیبان» and «پشتیبان‌گیری الان» run here, in the app process, on one worker thread,
 * kept alive by [SafeJobService] (foreground, progress notification). The screens only show this
 * state and send the user's choices; leaving them changes nothing. One job at a time (restore or
 * backup).
 *
 * Restore: the backup file and the job ([RestoreJob]) are kept in files/safe-restore; the file's
 * key (derived once from the password, never the password) is kept wrapped by this phone's
 * Keystore key until the job ends. Copy by copy: extracted into a private staging folder, then
 * committed into its slot (installed, files moved in, keys, accounts, name, look) and only then
 * shown on the home screen. After the process was killed the job continues where it stopped
 * ([resumeIfNeeded]): copies already restored are skipped, a copy half-way through its commit is
 * finished into the same slot, a copy half-way extracted starts again from its staging. Never twice.
 */
object SafeRestoreRunner {
    private const val TAG = "HamzadSafeRestore"
    private const val KEY_SLOT = "safe_restore_job_key_v1"
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile private var job: RestoreJob? = null
    @Volatile private var loaded = false
    @Volatile private var worker: Thread? = null
    @Volatile private var manifest: BackupManifest? = null
    val rate = TransferRate()
    private var lastTick = 0L
    private var lastNotify = 0L

    /** «پشتیبان‌گیری الان» in the background. */
    class BackupRun {
        @Volatile var stage: BackupService.Stage = BackupService.Stage.PREPARING
        @Volatile var done = 0L
        @Volatile var total = 0L
        @Volatile var finished = false
        @Volatile var outcome: SafeBackupService.BackupOutcome? = null
        @Volatile var error: Throwable? = null
        @Volatile var seen = false
        val rate = TransferRate()
    }

    @Volatile var backup: BackupRun? = null
        private set

    // ---- files ----

    private fun dir(c: Context) = File(c.filesDir, "safe-restore").apply { mkdirs() }
    private fun jobFile(c: Context) = File(dir(c), "job.json")
    fun backupFile(c: Context) = File(dir(c), "backup" + com.velora.multiclone.core.backup.SafeBackup.EXT)

    private fun save(c: Context) {
        val j = job ?: return
        val tmp = File(dir(c), "job.json.tmp")
        tmp.writeText(j.encode())
        if (!tmp.renameTo(jobFile(c))) { jobFile(c).delete(); tmp.renameTo(jobFile(c)) }
    }

    /** The job on this phone (draft, running or finished-not-dismissed), or null. */
    fun job(c: Context): RestoreJob? {
        if (!loaded) synchronized(lock) {
            if (!loaded) {
                job = runCatching { jobFile(c.applicationContext).takeIf { it.isFile }?.readText()?.let { RestoreJob.decode(it) } }
                    .onFailure { CrashLog.record("safe restore job read", it) }.getOrNull()
                loaded = true
            }
        }
        return job
    }

    fun hasActiveJob(c: Context) = job(c)?.phase == RestoreJob.Phase.RUNNING
    fun busy(c: Context) = hasActiveJob(c) || backup?.finished == false

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }

    private fun changed(c: Context, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        job?.let { if (it.phase == RestoreJob.Phase.RUNNING) rate.sample(now, it.doneBytes, it.totalBytes) }
        backup?.let { b -> if (!b.finished) b.rate.sample(now, b.done, b.total) }
        if (!force && now - lastTick < 250) return
        lastTick = now
        main.post { for (l in listeners) runCatching { l() }.onFailure { CrashLog.record("safe restore listener", it) } }
        if (force || now - lastNotify >= 1000) {
            lastNotify = now
            SafeJobService.update(c.applicationContext)
        }
    }

    // ---- draft (after the password) ----

    /**
     * Makes the draft of a restore from an opened backup: the file moves into the job's folder,
     * the key is kept wrapped. Replaces an older draft or finished job (never a running one).
     */
    fun createDraft(c: Context, file: File, m: BackupManifest, derived: PasswordKey.Derived): RestoreJob {
        val app = c.applicationContext
        synchronized(lock) {
            job(app)?.let { if (it.phase == RestoreJob.Phase.RUNNING) throw IllegalStateException("a restore is running") }
            clearFiles(app)
            val target = backupFile(app)
            if (!file.renameTo(target)) { file.copyTo(target, overwrite = true); file.delete() }
            BackupPrefs.cacheBlob(app, KEY_SLOT, derived.encode())
            if (BackupPrefs.cachedBlob(app, KEY_SLOT) == null) throw java.io.IOException("could not keep the backup key")
            val entries = SafeBackupService.draftEntries(app, m)
            job = RestoreJob.draft("r" + System.currentTimeMillis(), System.currentTimeMillis(), entries)
            manifest = m
            save(app)
        }
        changed(app, force = true)
        return job!!
    }

    fun select(c: Context, key: String, on: Boolean) {
        synchronized(lock) { val j = job ?: return; if (j.phase != RestoreJob.Phase.DRAFT) return; j.select(key, on); save(c) }
        changed(c, force = true)
    }

    fun selectAll(c: Context, on: Boolean) {
        synchronized(lock) { val j = job ?: return; if (j.phase != RestoreJob.Phase.DRAFT) return; j.items.forEach { j.select(it.key, on) }; save(c) }
        changed(c, force = true)
    }

    /** Draft or finished job: thrown away with its file and key. A running job is not touched. */
    fun dismiss(c: Context) {
        val app = c.applicationContext
        synchronized(lock) {
            val j = job(app) ?: return
            if (j.phase == RestoreJob.Phase.RUNNING) return
            clearFiles(app)
            job = null; manifest = null
        }
        changed(app, force = true)
    }

    private fun clearFiles(app: Context) {
        jobFile(app).delete()
        backupFile(app).delete()
        BackupPrefs.dropBlob(app, KEY_SLOT)
        runCatching { BackupService.dropAllStaging(null) }
    }

    /** «شروع بازیابی»: the chosen copies are queued; the work goes on in the background. */
    fun start(c: Context): Boolean {
        val app = c.applicationContext
        synchronized(lock) {
            val j = job ?: return false
            if (j.phase != RestoreJob.Phase.DRAFT || j.selectedCount() == 0) return false
            if (backup?.finished == false) return false
            // this install keeps the backup password from now on (the same password, this file's salt)
            if (!SafePrefs.hasPassword(app)) {
                key(app)?.let { d -> runCatching { SafePrefs.setDerived(app, d, null) }.onFailure { CrashLog.record("safe restore keep password", it) } }
            }
            SafePrefs.setOfferAnswered(app)
            j.start()
            save(app)
        }
        rate.reset()
        ensureRunning(app)
        SafeJobService.start(app)
        changed(app, force = true)
        return true
    }

    fun cancelCopy(c: Context, key: String) {
        synchronized(lock) { val j = job ?: return; j.cancel(key) ?: return; save(c) }
        Log.i(TAG, "cancel $key")
        changed(c, force = true)
    }

    fun restoreNext(c: Context, key: String) {
        synchronized(lock) { val j = job ?: return; if (!j.restoreNext(key)) return; save(c) }
        Log.i(TAG, "next $key")
        changed(c, force = true)
    }

    /** App start / screen shown: a running job without its worker (the process was killed) goes on. */
    fun resumeIfNeeded(c: Context) {
        val app = c.applicationContext
        val j = job(app) ?: return
        if (j.phase != RestoreJob.Phase.RUNNING || worker?.isAlive == true) return
        ensureRunning(app)
        SafeJobService.start(app)
    }

    /** [SafeJobService] (re)started, possibly by Android after the process was killed. */
    fun resumeIfNeededFromService(c: Context) {
        if (hasActiveJob(c.applicationContext)) ensureRunning(c)
    }

    private fun key(c: Context): PasswordKey.Derived? = BackupPrefs.cachedBlob(c, KEY_SLOT)?.let { PasswordKey.Derived.decode(it) }

    // ---- the worker ----

    @Synchronized
    fun ensureRunning(c: Context) {
        val app = c.applicationContext
        if (worker?.isAlive == true) return
        val j = job(app) ?: return
        if (j.phase != RestoreJob.Phase.RUNNING) return
        val t = Thread({ runCatching { work(app) }.onFailure { CrashLog.record("safe restore worker", it) } }, "hamzad-safe-restore")
        worker = t
        t.start()
    }

    private fun openReader(c: Context, d: PasswordKey.Derived): BackupArchive.Reader {
        val spec = BackupCrypto.KeySpec.PasswordKey(d)
        val input = BackupCrypto.decrypt(BufferedInputStream(FileInputStream(backupFile(c)), 256 * 1024)) { spec }
        return BackupArchive.Reader(BufferedInputStream(input, 256 * 1024)).also { if (manifest == null) manifest = it.manifest }
    }

    private fun work(c: Context) {
        val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hamzad:safe-restore").apply { setReferenceCounted(false) }
        runCatching { wake.acquire(6 * 60 * 60 * 1000L) }
        var reader: BackupArchive.Reader? = null
        try {
            val j = job ?: return
            // after a restart: copies cut off mid-extraction start again from nothing
            synchronized(lock) {
                for (k in j.resumeAfterRestart()) runCatching { BackupService.dropStaging(j.id, k) }
                save(c)
            }
            val d = key(c)
            if (d == null) {
                synchronized(lock) { j.items.filter { it.state.active }.forEach { j.markFailed(it, "key") }; save(c) }
            } else {
                if (manifest == null) runCatching { openReader(c, d).close() }.onFailure { CrashLog.record("safe restore open", it) }
                val m = manifest
                if (m == null) synchronized(lock) { j.items.filter { it.state.active }.forEach { j.markFailed(it, "open") }; save(c) }
                else while (true) {
                    var commitOnly = false
                    val item = synchronized(lock) {
                        j.committing()?.also { commitOnly = true } ?: j.next()?.also { j.markRunning(it); save(c) }
                    } ?: break
                    changed(c, force = true)
                    val entry = m.clones.firstOrNull { it.key == item.key }
                    if (entry == null) { synchronized(lock) { j.markFailed(item, "missing"); save(c) }; continue }
                    if (!commitOnly) {
                        // debug builds only (offdevice smoke H/Z): a slow copy, so HOME / a kill lands mid-restore
                        if (com.velora.multiclone.BuildConfig.DEBUG && debugSlowMs > 0) {
                            var w = 0L
                            while (w < debugSlowMs && item.state == RestoreJob.State.RUNNING) { Thread.sleep(250); w += 250 }
                        }
                        val staged = BackupService.stagingParts(j.id, item.key)
                        BackupService.dropStaging(j.id, item.key)
                        try {
                            if (reader == null || !reader.canReach(item.key)) { runCatching { reader?.close() }; reader = openReader(c, d) }
                            reader!!.extractCopy(item.key, { part -> staged[part]?.also { it.mkdirs() } },
                                onBytes = { b -> synchronized(lock) { j.progress(item, b) }; changed(c) },
                                onBlob = { name, bytes ->
                                    val f = File(staged[BackupArchive.PART_KEYS]!!.apply { mkdirs() }, name)
                                    f.writeBytes(bytes)
                                },
                                isCancelled = { item.state == RestoreJob.State.CANCELLED })
                        } catch (t: Throwable) {
                            runCatching { reader?.close() }; reader = null
                            BackupService.dropStaging(j.id, item.key)
                            if (t is InterruptedException || item.state == RestoreJob.State.CANCELLED) {
                                Log.i(TAG, "cancelled ${item.key}")
                            } else {
                                CrashLog.record("safe restore extract ${item.key}", t)
                                synchronized(lock) { j.markFailed(item, t.message ?: t.javaClass.simpleName) }
                            }
                            synchronized(lock) { save(c) }
                            changed(c, force = true)
                            continue
                        }
                        val slot = runCatching {
                            j.slotFor(item, BackupService.installedSlots(c, item.packageName), com.velora.multiclone.core.ClonePlanner.MAX_CLONES_PER_APP)
                        }.getOrNull()
                        val go = synchronized(lock) {
                            when {
                                item.state == RestoreJob.State.CANCELLED -> false
                                slot == null -> { j.markFailed(item, "no_slot"); false }
                                else -> { j.markCommitting(item, slot); true }
                            }.also { save(c) }
                        }
                        if (!go) { BackupService.dropStaging(j.id, item.key); changed(c, force = true); continue }
                    }
                    try {
                        SafeBackupService.exclusive { BackupService.commitStaged(c, m, entry, item.targetSlot, j.id) }
                        synchronized(lock) { j.markDone(item); save(c) }
                        Log.i(TAG, "restored ${item.key} -> slot ${item.targetSlot}")
                    } catch (t: Throwable) {
                        CrashLog.record("safe restore commit ${item.key}", t)
                        synchronized(lock) { j.markFailed(item, t.message ?: t.javaClass.simpleName); save(c) }
                    }
                    changed(c, force = true)
                }
            }
            synchronized(lock) { j.finish(System.currentTimeMillis()); save(c) }
            Log.i(TAG, "finished done=${j.doneCopies} failed=${j.count(RestoreJob.State.FAILED)} cancelled=${j.count(RestoreJob.State.CANCELLED)}")
            // the job's file and key are not needed any more; the result stays until dismissed
            backupFile(c).delete()
            BackupPrefs.dropBlob(c, KEY_SLOT)
            runCatching { BackupService.dropAllStaging(null) }
            runCatching { SafeBackupWorker.sync(c) }
        } finally {
            runCatching { reader?.close() }
            runCatching { if (wake.isHeld) wake.release() }
            worker = null
            changed(c, force = true)
            SafeJobService.finished(c)
        }
    }

    // ---- «پشتیبان‌گیری الان» ----

    /** Starts a manual backup in the background; false when a backup or restore is running. */
    fun startBackup(c: Context): Boolean {
        val app = c.applicationContext
        synchronized(lock) {
            if (busy(app)) return false
            backup = BackupRun()
        }
        val run = backup!!
        SafeJobService.start(app)
        Thread({
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hamzad:safe-backup").apply { setReferenceCounted(false) }
            runCatching { wake.acquire(2 * 60 * 60 * 1000L) }
            try {
                run.outcome = SafeBackupService.backupNow(app, BackupManifest.KIND_MANUAL, BackupService.ProgressListener { stage, done, total ->
                    run.stage = stage
                    if (total > 0) { run.done = done; run.total = total }
                    changed(app)
                })
            } catch (t: Throwable) {
                if (t !is SafeBackupService.NotReady) CrashLog.record("safe backup now", t)
                run.error = t
            } finally {
                SafeBackupService.cleanTemp(app)
                run.finished = true
                runCatching { if (wake.isHeld) wake.release() }
                changed(app, force = true)
                SafeJobService.finished(app)
            }
        }, "hamzad-safe-backup-now").start()
        changed(app, force = true)
        return true
    }

    /** Debug builds only: wait this long before each copy (smoke). */
    @Volatile var debugSlowMs = 0L

    fun workerAlive() = worker?.isAlive == true

    fun backupSeen() { backup?.seen = true }
}
