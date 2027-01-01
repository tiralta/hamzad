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
import com.velora.multiclone.core.backup.BackupPlanner
import com.velora.multiclone.core.backup.DriveRestore
import com.velora.multiclone.core.backup.Keyring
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
    /** 0.2.39: the Google account's keyring for a Drive restore of an automatic account backup. */
    private const val RING_SLOT = "safe_restore_job_ring_v1"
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

    // ---- 0.2.39: the Drive download of a «بازیابی از Google Drive» (part of the job, resumable) ----

    /** Bytes of the Drive file already on the phone (the job's file grows while it downloads). */
    @Volatile var driveDone = 0L
        private set
    @Volatile private var driveComplete = false
    @Volatile private var driveFailure: Throwable? = null
    private val driveStop = java.util.concurrent.atomic.AtomicBoolean(false)

    /** (done, total) while the job is still downloading its backup from Drive, else null. */
    fun driveProgress(c: Context): Pair<Long, Long>? {
        val j = job(c) ?: return null
        if (!j.fromDrive || j.phase != RestoreJob.Phase.RUNNING || driveComplete) return null
        if (j.driveSize > 0 && backupFile(c).length() >= j.driveSize) return null
        return maxOf(driveDone, backupFile(c).length()) to j.driveSize
    }

    private fun driveClient(c: Context, email: String): DriveClient {
        val token = GoogleAuth.tokenBlocking(c, email) ?: throw DriveRestore.Fatal("drive_consent")
        return DriveClient(token) { old -> GoogleAuth.clearTokenBlocking(c, old); GoogleAuth.tokenBlocking(c, email) }
    }

    /** The worker's download thread: the rest of the job's Drive file (from the bytes it already has). */
    private fun startDriveDownload(c: Context, j: RestoreJob): Thread? {
        val f = backupFile(c)
        driveFailure = null
        driveStop.set(false)
        driveComplete = j.driveSize > 0 && f.length() >= j.driveSize
        driveDone = f.length()
        if (driveComplete) return null
        val id = j.driveFileId!!
        val email = j.driveAccount ?: run { driveFailure = DriveRestore.Fatal("drive_account"); return null }
        val t = Thread({
            try {
                val api = if (com.velora.multiclone.BuildConfig.DEBUG && email == DEBUG_DRIVE_ACCOUNT) LocalDriveApi(debugDriveRate)
                    else driveClient(c, email).restoreApi()
                val ok = DriveRestore.download(api, id, j.driveSize, f, onBytes = { driveDone = it; changed(c) }, isCancelled = { driveStop.get() })
                if (ok) driveComplete = true
                Log.i(TAG, "drive download ${if (ok) "complete" else "stopped"} at ${f.length()} of ${j.driveSize}")
            } catch (t: Throwable) {
                Log.w(TAG, "drive download failed at ${f.length()}: $t")
                CrashLog.record("safe restore drive download", t)
                driveFailure = t
            }
            changed(c, force = true)
        }, "hamzad-safe-restore-drive")
        t.start()
        return t
    }

    /**
     * 0.2.39 «بازیابی از Google Drive», after the backup was chosen (and its password typed, for a
     * «پشتیبان رمزدار»; [ring] = the Google account's keyring for an automatic account backup):
     * downloads only the start of the file (header + list of copies, resumable: kept for the job),
     * checks the password, and makes the draft (copy list). The rest downloads in the background
     * job after «شروع بازیابی». Blocking (background thread). Wrong password: [SafeBackupService.WrongPassword].
     */
    fun createDriveDraft(c: Context, api: DriveRestore.Api, email: String, b: DriveRestore.Backup, password: CharArray?, ring: Keyring?): RestoreJob {
        val app = c.applicationContext
        synchronized(lock) {
            job(app)?.let { if (it.phase == RestoreJob.Phase.RUNNING) throw IllegalStateException("a restore is running") }
            if (backup?.finished == false) throw IllegalStateException("a backup is running")
            clearFiles(app)
            job = null; manifest = null
        }
        val f = backupFile(app)
        if (b.size > 0 && dir(app).usableSpace < b.size + 200L * 1024 * 1024) throw BackupService.UserMessage(Msg.NO_SPACE)
        f.delete(); f.createNewFile()
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val failed = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val head = Thread({
            try { if (DriveRestore.download(api, b.id, b.size, f, isCancelled = { stop.get() })) done.set(true) } catch (t: Throwable) { failed.set(t) }
        }, "hamzad-safe-restore-head")
        head.start()
        fun growing() = DriveRestore.GrowingFileInput(f, { done.get() }, { failed.get() })
        try {
            var derived: PasswordKey.Derived? = null
            val spec: BackupCrypto.KeySpec = if (ring != null) BackupCrypto.KeySpec.Ring(ring) else {
                derived = try {
                    growing().use { BackupCrypto.passwordKeyFor(BufferedInputStream(it, 64 * 1024), password!!) }
                } catch (e: Exception) {
                    if (BackupCrypto.isWrongKey(e)) throw SafeBackupService.WrongPassword()
                    if (e is BackupCrypto.CorruptBackup) throw BackupService.UserMessage(Msg.DAMAGED)
                    throw e
                }
                BackupCrypto.KeySpec.PasswordKey(derived!!)
            }
            val m = try {
                BackupCrypto.decrypt(BufferedInputStream(growing(), 64 * 1024)) { spec }.use { BackupArchive.readManifest(it) }
            } catch (e: BackupManifest.NewerFormat) {
                throw BackupService.UserMessage(Msg.NEWER_FORMAT)
            } catch (e: Exception) {
                if (BackupCrypto.isWrongKey(e)) throw if (ring == null) SafeBackupService.WrongPassword() else BackupService.UserMessage(Msg.WRONG_KEY)
                if (e is BackupCrypto.CorruptBackup || e is BackupArchive.BadArchive || e is BackupManifest.Companion.InvalidManifest) throw BackupService.UserMessage(Msg.DAMAGED)
                throw e
            }
            stop.set(true)
            head.join(30_000)
            synchronized(lock) {
                if (ring != null) BackupPrefs.cacheBlob(app, RING_SLOT, ring.serialize()) else BackupPrefs.cacheBlob(app, KEY_SLOT, derived!!.encode())
                if (BackupPrefs.cachedBlob(app, if (ring != null) RING_SLOT else KEY_SLOT) == null) throw java.io.IOException("could not keep the backup key")
                val entries = SafeBackupService.draftEntries(app, m)
                job = RestoreJob.draft("r" + System.currentTimeMillis(), System.currentTimeMillis(), entries).also {
                    it.driveFileId = b.id; it.driveAccount = email; it.driveSize = b.size
                    it.keyKind = if (ring != null) RestoreJob.KEY_RING else RestoreJob.KEY_PASSWORD
                }
                manifest = m
                save(app)
            }
            Log.i(TAG, "drive draft ${b.kind} copies=${m.clones.size} head=${f.length()} of ${b.size}")
        } catch (t: Throwable) {
            stop.set(true)
            runCatching { head.join(10_000) }
            f.delete()
            throw t
        }
        changed(app, force = true)
        return job!!
    }

    private fun save(c: Context) {
        val j = job ?: return
        val tmp = File(dir(c), "job.json.tmp")
        // 0.2.48 (audit): synced before the rename, so a power cut never leaves an empty job file (the
        // runner would forget a copy half-way through its commit)
        java.io.FileOutputStream(tmp).use { it.write(j.encode().toByteArray(Charsets.UTF_8)); it.fd.sync() }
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

    /** 0.2.46 dialog: «جایگزینی اطلاعات نسخه‌های موجود» (true) / «ساخت نسخهٔ جدید» (false) for [key]. */
    fun setReplace(c: Context, key: String, on: Boolean): Boolean {
        val ok = synchronized(lock) { val j = job ?: return false; if (j.phase != RestoreJob.Phase.DRAFT) return false; j.setReplace(key, on).also { save(c) } }
        changed(c, force = true)
        return ok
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
        BackupPrefs.dropBlob(app, RING_SLOT)
        driveDone = 0; driveComplete = false; driveFailure = null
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
            // 0.2.39: a «پشتیبان رمزدار» from Drive: the new backups go to the same Drive (when none is set)
            if (j.fromDrive && j.keyKind == RestoreJob.KEY_PASSWORD && SafePrefs.driveAccount(app) == null && j.driveAccount != DEBUG_DRIVE_ACCOUNT) {
                j.driveAccount?.let { SafePrefs.setDriveAccount(app, it) }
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

    private fun key(c: Context): PasswordKey.Derived? =
        if (job?.keyKind == RestoreJob.KEY_RING) null else BackupPrefs.cachedBlob(c, KEY_SLOT)?.let { PasswordKey.Derived.decode(it) }

    /** How the job's file opens: the password key, or (0.2.39) the Google account's keyring. */
    private fun spec(c: Context): BackupCrypto.KeySpec? =
        if (job?.keyKind == RestoreJob.KEY_RING) BackupPrefs.cachedBlob(c, RING_SLOT)?.let { runCatching { Keyring.parse(it) }.getOrNull() }?.let { BackupCrypto.KeySpec.Ring(it) }
        else key(c)?.let { BackupCrypto.KeySpec.PasswordKey(it) }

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

    private fun openReader(c: Context, spec: BackupCrypto.KeySpec): BackupArchive.Reader {
        // 0.2.39: a Drive file still downloading is read as it grows
        val raw: java.io.InputStream = if (job?.fromDrive == true && !driveComplete)
            DriveRestore.GrowingFileInput(backupFile(c), { driveComplete }, { driveFailure })
        else FileInputStream(backupFile(c))
        val input = BackupCrypto.decrypt(BufferedInputStream(raw, 256 * 1024)) { spec }
        return BackupArchive.Reader(BufferedInputStream(input, 256 * 1024)).also { if (manifest == null) manifest = it.manifest }
    }

    /**
     * 0.2.47: reads the whole backup once (Drive: as it downloads) and throws when any encrypted chunk
     * fails its authentication, the file is cut short, or a zip entry's CRC does not match. Writes nothing.
     */
    private fun verifyWhole(c: Context, spec: BackupCrypto.KeySpec) {
        val raw: java.io.InputStream = if (job?.fromDrive == true && !driveComplete)
            DriveRestore.GrowingFileInput(backupFile(c), { driveComplete }, { driveFailure })
        else FileInputStream(backupFile(c))
        BackupCrypto.decrypt(BufferedInputStream(raw, 256 * 1024)) { spec }.use { plain ->
            val zip = java.util.zip.ZipInputStream(BufferedInputStream(plain, 256 * 1024))
            val buf = ByteArray(64 * 1024)
            var entries = 0
            while (zip.nextEntry != null) {
                entries++
                while (zip.read(buf) >= 0) Unit
                if (job?.items?.all { it.state == RestoreJob.State.CANCELLED || !it.state.active } == true) throw InterruptedException("cancelled")
            }
            if (entries == 0) throw BackupCrypto.CorruptBackup("no entries")
            // the rest of the encrypted stream (its last chunk / end mark) must check out too
            while (plain.read(buf) >= 0) Unit
        }
    }

    private fun work(c: Context) {
        val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hamzad:safe-restore").apply { setReferenceCounted(false) }
        runCatching { wake.acquire(6 * 60 * 60 * 1000L) }
        var reader: BackupArchive.Reader? = null
        var download: Thread? = null
        val retried = HashSet<String>()
        val filesFound = HashMap<String, Long>()
        try {
            val j = job ?: return
            // after a restart: copies cut off mid-extraction start again from nothing
            synchronized(lock) {
                for (k in j.resumeAfterRestart()) runCatching { BackupService.dropStaging(j.id, k) }
                save(c)
            }
            val d = spec(c)
            if (d != null && j.fromDrive) download = startDriveDownload(c, j)
            if (d == null) {
                synchronized(lock) { j.items.filter { it.state.active }.forEach { j.markFailed(it, "key") }; save(c) }
            } else {
                if (manifest == null) runCatching { openReader(c, d).close() }.onFailure { CrashLog.record("safe restore open", it) }
                val m = manifest
                // 0.2.47 (owner: a tampered file must be refused the same way every time): before the
                // first copy is committed, the WHOLE file is read once and every encrypted chunk (and
                // every zip entry's CRC) must check out; one bad chunk anywhere and nothing is restored.
                // Until 0.2.46 only the copy holding the bad chunk failed (restore-proof A4: 1 of 2).
                val damaged = if (m == null || j.items.any { it.state == RestoreJob.State.DONE || it.state == RestoreJob.State.COMMITTING }) null
                    else runCatching { verifyWhole(c, d) }.exceptionOrNull()?.also { Log.w(TAG, "backup file refused before any copy: $it") }
                if (m == null) synchronized(lock) { j.items.filter { it.state.active }.forEach { j.markFailed(it, "open") }; save(c) }
                else if (damaged != null) {
                    val why = when {
                        damaged is InterruptedException -> "cancelled"
                        j.fromDrive && driveFailure != null -> if (driveFailure?.message == "drive_consent") "drive_consent" else "drive"
                        BackupCrypto.isWrongKey(damaged) -> "key"
                        else -> "damaged"
                    }
                    if (why != "drive" && why != "drive_consent" && why != "cancelled") CrashLog.record("safe restore file refused", damaged)
                    synchronized(lock) { j.items.filter { it.state.active }.forEach { j.markFailed(it, why) }; save(c) }
                    changed(c, force = true)
                }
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
                        // 0.2.43: the Google services of this copy's backed-up slot (accounts, Play
                        // services / Store data) are staged before its first copy; they go into the
                        // slot when the copy is committed. A failure here never fails the copy.
                        val gsvc = m.servicesOf(entry.slot)
                        if (gsvc.isNotEmpty() && BackupService.googleResults(j.id)[entry.slot] == null &&
                            gsvc.any { !BackupService.isStaged(j.id, it.key) }) {
                            try {
                                for (sv in gsvc) {
                                    if (BackupService.isStaged(j.id, sv.key)) continue
                                    val st = BackupService.stagingParts(j.id, sv.key)
                                    BackupService.dropStaging(j.id, sv.key)
                                    if (reader == null || !reader.canReach(sv.key)) { runCatching { reader?.close() }; reader = openReader(c, d) }
                                    reader!!.extractCopy(sv.key, { part -> st[part]?.also { it.mkdirs() } },
                                        onBlob = { name, bytes -> File(st[BackupArchive.PART_KEYS]!!.apply { mkdirs() }, name).writeBytes(bytes) },
                                        isCancelled = { item.state == RestoreJob.State.CANCELLED })
                                    BackupService.markStaged(j.id, sv.key)
                                }
                            } catch (t: Throwable) {
                                runCatching { reader?.close() }; reader = null
                                for (sv in gsvc) BackupService.dropStaging(j.id, sv.key)
                                if (t !is InterruptedException && item.state != RestoreJob.State.CANCELLED && driveFailure == null) {
                                    CrashLog.record("safe restore google services of slot ${entry.slot}", t)
                                    BackupService.skipGoogle(j.id, entry.slot, "stageFailed:" + (t.message ?: t.javaClass.simpleName).replace(' ', '_').take(60))
                                }
                            }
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
                            val dlFailed = driveFailure
                            if (j.fromDrive && dlFailed != null) {
                                // 0.2.39: the Drive download gave up: every copy still waiting fails with it
                                val why = if (dlFailed.message == "drive_consent") "drive_consent" else "drive"
                                synchronized(lock) { j.items.filter { it.state.active }.forEach { j.markFailed(it, why) }; save(c) }
                                changed(c, force = true)
                                break
                            }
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
                    // 0.2.43: the slot's Google services first (before the copy's first start)
                    val gsvcCommit = m.servicesOf(entry.slot)
                    if (gsvcCommit.isNotEmpty() && BackupService.googleResults(j.id)[entry.slot] == null) {
                        runCatching { SafeBackupService.exclusive { BackupService.restoreGoogleSlot(c, gsvcCommit, entry.slot, item.targetSlot, j.id) } }
                            .onFailure { CrashLog.record("safe restore google services ${entry.slot}", it) }
                    }
                    val how = if (item.replace && item.matched && item.targetSlot == item.matchSlot) "replace" else "new"
                    try {
                        // 0.2.46 «جایگزینی اطلاعات نسخه‌های موجود»: the copy already on the phone is
                        // force-stopped and its current data moved aside (never deleted) before the
                        // backup goes into it; its recorded chip operations are merged in the commit
                        if (how == "replace") SafeBackupService.exclusive { BackupService.prepareReplace(j.id, item.key, item.packageName, item.targetSlot) }
                        val found = SafeBackupService.exclusive { BackupService.commitStaged(c, m, entry, item.targetSlot, j.id, how) }
                        synchronized(lock) { j.markDone(item); save(c) }
                        filesFound[item.key] = found
                        Log.i(TAG, "restored ${item.key} -> slot ${item.targetSlot} files=$found of ${entry.files}")
                        // 0.2.41: layout, pins and favorites of every copy restored so far, in the backup's order
                        val done = synchronized(lock) { j.doneInArchiveOrder() }
                        val steps = done.mapNotNull { d -> m.clones.firstOrNull { it.key == d.key }?.let { BackupPlanner.Step(it, d.targetSlot, replace = false) } }
                        runCatching { BackupService.restorePresentation(c, m, steps) }.onFailure { CrashLog.record("safe restore layout", it) }
                    } catch (t: Throwable) {
                        CrashLog.record("safe restore commit ${item.key}", t)
                        val why = t.message ?: t.javaClass.simpleName
                        synchronized(lock) { j.markFailed(item, why); save(c) }
                    }
                    changed(c, force = true)
                    // 0.2.41: once the queue is empty, copies that failed for a passing reason get one more try
                    if (synchronized(lock) { j.committing() == null && j.next() == null }) {
                        val again = synchronized(lock) {
                            j.items.filter { it.state == RestoreJob.State.FAILED && it.key !in retried && RestoreJob.retryable(it.error) }
                                .onEach { retried += it.key; Log.i(TAG, "retry ${it.key} after: ${it.error}"); j.requeue(it) }
                                .also { if (it.isNotEmpty()) save(c) }
                        }
                        if (again.isNotEmpty()) { runCatching { reader?.close() }; reader = null; Thread.sleep(3000) }
                    }
                }
            }
            driveStop.set(true)
            // 0.2.48 (audit): a «جایگزینی» that failed for good (after its one retry, or left FAILED by a kill)
            // puts the copy's own data back; until 0.2.47 the copy stayed with its data moved aside and part of
            // the backup in it. Only copies whose data this job moved aside (its «.aside» mark) are touched.
            val failedReplaces = synchronized(lock) { j.items.filter { i -> i.state == RestoreJob.State.FAILED && i.replace && i.matched } }
            for (fi in failedReplaces) {
                runCatching { SafeBackupService.exclusive { BackupService.rollbackReplace(c, j.id, fi.key, fi.packageName, fi.matchSlot) } }
                    .onSuccess { st -> if (st != null) Log.i(TAG, "replace of ${fi.key} failed: the copy's own data is back (aside $st)") }
                    .onFailure { t -> CrashLog.record("safe restore rollback ${fi.key}", t) }
            }
            // 0.2.47 (owner): duplicates an earlier restore made of the copies just filled go to
            // «کلون‌های حذف‌شده» by themselves (30 days, restorable); once per job (a restart skips it)
            if (j.dupsRemoved == null) {
                val filled = synchronized(lock) {
                    j.items.filter { it.state == RestoreJob.State.DONE && it.replace && it.matched && it.targetSlot == it.matchSlot }
                        .groupBy { it.packageName }.mapValues { e -> e.value.map { it.targetSlot }.toSet() }
                }
                val touched = synchronized(lock) {
                    j.items.filter { it.selected && !it.appMissing }.groupBy { it.packageName }
                        .mapValues { e -> e.value.flatMap { listOf(it.targetSlot, it.matchSlot) }.filter { it >= 0 }.toSet() }
                }
                val removed = if (CloneOrigin.debugLikeOld) emptyList() else runCatching {
                    SafeBackupService.exclusive { BackupService.autoDedupe(c, j.id, filled, touched) }
                }.onFailure { CrashLog.record("safe restore auto dedupe", it) }.getOrDefault(emptyList())
                synchronized(lock) { j.dupsRemoved = removed; save(c) }
                if (removed.isNotEmpty()) Log.i(TAG, "duplicates moved to the trash: $removed")
            }
            synchronized(lock) { j.finish(System.currentTimeMillis()); save(c) }
            Log.i(TAG, "finished done=${j.doneCopies} failed=${j.count(RestoreJob.State.FAILED)} cancelled=${j.count(RestoreJob.State.CANCELLED)}")
            runCatching { reportResult(c, j, manifest, filesFound, retried) }.onFailure { CrashLog.record("safe restore result report", it) }
            // the job's file and key are not needed any more; the result stays until dismissed
            runCatching { download?.join(10_000) }
            backupFile(c).delete()
            BackupPrefs.dropBlob(c, KEY_SLOT)
            BackupPrefs.dropBlob(c, RING_SLOT)
            runCatching { BackupService.dropAllStaging(null) }
            runCatching { SafeBackupWorker.sync(c) }
        } finally {
            driveStop.set(true)
            runCatching { reader?.close() }
            runCatching { if (wake.isHeld) wake.release() }
            worker = null
            changed(c, force = true)
            SafeJobService.finished(c)
        }
    }

    /**
     * 0.2.41 (owner: copies missing / without their data after a restore, and no way to see why on
     * our side): one automatic report per finished restore with every copy's outcome (restored, its
     * files found against the backup's, failed and why, skipped for a missing app, not chosen).
     * Package names and counts only; no file names, no account names.
     */
    private fun reportResult(c: Context, j: RestoreJob, m: BackupManifest?, found: Map<String, Long>, retried: Set<String>) {
        val sb = StringBuilder()
        val notDone = j.items.count { it.state != RestoreJob.State.DONE }
        val lowData = j.items.count { i -> i.state == RestoreJob.State.DONE && (m?.clones?.firstOrNull { e -> e.key == i.key }?.files ?: 0L) > 0L && found[i.key] == 0L }
        // 0.2.44: a letters-only tag of this job in the first line, so each restore gets its own report
        // signature (digits/hex are normalized away; the hourly dedupe had folded the owner's second
        // restore into the first one's report)
        val tag = j.id.filter { it.isLetterOrDigit() }.takeLast(6).map { ch -> 'g' + (maxOf(0, Character.digit(ch, 36)) % 20) }.joinToString("")
        sb.append("restore $tag finished: done=${j.doneCopies}/${j.items.size} notRestored=$notDone emptyAfterCommit=$lowData")
        sb.append(" duplicatesToTrash=").append(j.dupsRemoved?.size ?: 0)
        j.dupsRemoved?.takeIf { it.isNotEmpty() }?.let { sb.append(" [").append(it.joinToString(",")).append("]") }
        sb.append("\nsource=${if (j.fromDrive) "drive:" + j.keyKind else "file"} backupApp=${m?.appVersionName}(${m?.appVersionCode}) backupKind=${m?.kind} format=${m?.formatVersion} layout=${m?.homeLayout != null}")
        for (i in j.items.sortedBy { it.archiveIndex }) {
            val e = m?.clones?.firstOrNull { it.key == i.key }
            sb.append("\n").append(i.key).append(" -> ").append(i.state.name)
            if (i.state == RestoreJob.State.DONE) sb.append(" slot=").append(i.targetSlot).append(" files=").append(found[i.key] ?: "?").append("/").append(e?.files ?: "?")
            else sb.append(" files=").append(e?.files ?: "?")
            // 0.2.46: into the copy already on the phone (and how it was recognised), or a new one
            if (i.matched) sb.append(if (i.replace) " into=" else " newBeside=").append(i.matchSlot).append(":").append(i.matchHow)
            BackupService.lastKeyIssues[i.key]?.let { sb.append(" keyIssues=").append(it) }
            sb.append(" bytes=").append(e?.bytes ?: "?")
            // 0.2.42: what of the copy's sign-in could come back: software keys, accounts, its
            // ANDROID_ID, and whether a key stayed in the old phone/app's hardware keystore
            if (e != null) {
                sb.append(" softKeys=").append(e.softKeys).append(" fr=").append(if (e.fullRestore) 1 else 0)
                    .append(" acct=").append(if (e.accounts) 1 else 0)
                    .append(" id=").append(if (e.identity) "carried" else "new")
                    .append(" hwKeys=").append(e.hardwareKeys?.let { if (it) "yes" else "no" } ?: "?")
                if (e.hardwareKeyReasons.isNotEmpty()) sb.append(" hwWhy=").append(e.hardwareKeyReasons.joinToString("|").replace(' ', '_').take(120))
                if (i.state == RestoreJob.State.DONE) {
                    val rs = com.velora.multiclone.core.backup.LoginRisk.reasons(e)
                    if (rs.isNotEmpty()) sb.append(" mayNeedLogin=").append(rs.joinToString("+"))
                }
            }
            if (i.appMissing) sb.append(if (i.error == "no_slot") " noSlot" else " appMissing:" + phoneAppState(c, i.packageName))
            if (!i.selected) sb.append(" notChosen")
            if (i.key in retried) sb.append(" retried")
            i.error?.let { sb.append(" error=").append(it.take(160)) }
        }
        // 0.2.43: each backed-up slot's Google services (Google accounts, Play services / Store data)
        if (m != null && m.services.isNotEmpty()) {
            val g = BackupService.googleResults(j.id)
            for (slot in m.services.map { it.slot }.distinct().sorted()) {
                val sv = m.servicesOf(slot)
                sb.append("\ngoogle slot ").append(slot).append(": ")
                    .append(sv.joinToString("+") { it.packageName.substringAfterLast('.') + (if (it.accounts) "(acct)" else "") })
                    .append(" bytes=").append(sv.sumOf { it.bytes })
                    .append(" -> ").append(g[slot]?.substringAfter('>') ?: "not-reached")
            }
        }
        val dev = m?.device
        if (dev != null) sb.append("\nbackup device: ").append(dev.manufacturer).append(' ').append(dev.model).append(" api=").append(dev.sdkInt)
            .append(" sameInstall=").append(dev.installId == BackupPrefs.installId(c))
        // 0.2.44: kept for «گزارش خطا» (manual reports) and the post-restore sign-in list
        val done = j.items.filter { it.state == RestoreJob.State.DONE }
        RestoreSummary.save(c, sb.toString(), done.mapNotNull { i -> m?.clones?.firstOrNull { it.key == i.key } }) { e ->
            done.firstOrNull { it.key == e.key }?.targetSlot
        }
        com.velora.multiclone.CrashLog.note(sb.toString().lineSequence().take(40).joinToString("\n"))
        com.velora.multiclone.NonFatal.report(c, com.velora.multiclone.core.ProblemReports.Event.SAFE_RESTORE_RESULT, sb.toString())
    }

    /** For the result report: why a copy's app counts as missing (not installed, archived, disabled). */
    private fun phoneAppState(c: Context, pkg: String): String = runCatching {
        val pm = c.packageManager
        val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
        when {
            ai != null -> if (ai.enabled) "installed" else "disabled"
            android.os.Build.VERSION.SDK_INT >= 35 && runCatching {
                pm.getApplicationInfo(pkg, android.content.pm.PackageManager.ApplicationInfoFlags.of(1L shl 32))
            }.isSuccess -> "archived"
            else -> "not-installed"
        }
    }.getOrDefault("?")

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

    /** Debug builds only (offdevice D): a Drive job with this account reads [LocalDriveApi] at this rate. */
    const val DEBUG_DRIVE_ACCOUNT = "debug-local-drive"
    @Volatile var debugDriveRate = 512L * 1024

    /** Debug builds only: wait this long before each copy (smoke). */
    @Volatile var debugSlowMs = 0L

    fun workerAlive() = worker?.isAlive == true

    fun backupSeen() { backup?.seen = true }
}
