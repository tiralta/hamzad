package com.velora.multiclone.backup

import android.content.Context
import android.util.Log
import com.velora.multiclone.CrashLog
import com.velora.multiclone.core.backup.BackupArchive
import com.velora.multiclone.core.backup.BackupCrypto
import com.velora.multiclone.core.backup.BackupManifest
import com.velora.multiclone.core.backup.BackupPlanner
import com.velora.multiclone.core.backup.PasswordKey
import com.velora.multiclone.core.backup.SafeBackup
import com.velora.multiclone.core.backup.SafeSync
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * 0.2.22 «پشتیبان رمزدار» (owner 2026-12-25). Everything blocks: call from a background thread.
 * The archive is the same as every Hamzad backup (BackupService.writeBackup: per copy its data,
 * de, Android/data, software keys and AccountManager accounts, plus the manifest), encrypted
 * with the user's password ([BackupCrypto.KeySpec.Password] / [PasswordKey]) and written to the
 * picked phone folder and/or the user's Google Drive ([SafeSync]). Restore puts the chosen copies
 * into free slots only, never over a live copy ([SafeBackup.plan]).
 */
object SafeBackupService {
    private const val TAG = "HamzadSafeBackup"
    private val lock = Any()

    class NotReady(val reason: Reason) : IOException(reason.name)
    enum class Reason { NO_PASSWORD, NO_PLACE, NO_COPIES }

    class WrongPassword : IOException("wrong password")

    private fun tempDir(c: Context) = File(c.cacheDir, "safe-tmp").apply { mkdirs() }

    /**
     * 0.2.49 (audit): under the backup lock (no backup is writing its «safe-» file then), and a backup
     * the user downloaded / picked for «بازیابی» stays until it is stale ([TempSweep]); before, the sweep
     * after any automatic backup deleted it while the user was typing the key.
     */
    fun cleanTemp(c: Context) = synchronized(lock) {
        val now = System.currentTimeMillis()
        tempDir(c).listFiles()?.forEach { f -> // our own cache files only
            if (com.velora.multiclone.core.backup.TempSweep.shouldDelete(f.name, now - f.lastModified())) f.delete()
        }
    }

    /** The phone folder (picked SAF folder, or the debug test directory), when set up. */
    fun folderPlace(c: Context): SafeSync.Place? {
        SafePrefs.testDir(c)?.let { return DirPlace(File(it)) }
        val uri = SafePrefs.folder(c)
        val held = uri != null && c.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
        if (held) return SafFolderPlace(c, uri!!)
        // 0.2.44 (owner): no folder to pick: Hamzad keeps its backups in Documents/Hamzad by itself
        return AutoFolderPlace.create(c)
    }

    /**
     * The Drive place, when connected and a token can be had without a screen. Null when not
     * connected; throws [NeedsConsent] when Google wants the user to approve again.
     */
    fun drivePlace(c: Context): SafeSync.Place? {
        val email = SafePrefs.driveAccount(c) ?: return null
        val token = GoogleAuth.tokenBlocking(c, email) ?: throw NeedsConsent()
        return DrivePlace(DriveClient(token) { old -> GoogleAuth.clearTokenBlocking(c, old); GoogleAuth.tokenBlocking(c, email) })
    }

    class NeedsConsent : IOException("drive needs consent")

    data class Places(val list: List<SafeSync.Place>, val errors: Map<SafeBackup.Where, Throwable>)

    fun places(c: Context): Places {
        val out = ArrayList<SafeSync.Place>()
        val errors = LinkedHashMap<SafeBackup.Where, Throwable>()
        runCatching { folderPlace(c) }.onSuccess { it?.let(out::add) }.onFailure { errors[SafeBackup.Where.PHONE] = it }
        runCatching { drivePlace(c) }.onSuccess { it?.let(out::add) }.onFailure { errors[SafeBackup.Where.DRIVE] = it }
        return Places(out, errors)
    }

    data class BackupOutcome(val manifest: BackupManifest, val sync: SafeSync.Outcome, val placeErrors: Map<SafeBackup.Where, Throwable>)

    /** Makes one encrypted backup of every copy and stores it in every place set up. */
    fun backupNow(c: Context, kind: String, progress: BackupService.ProgressListener? = null): BackupOutcome = synchronized(lock) {
        val derived = SafePrefs.derived(c) ?: throw NotReady(Reason.NO_PASSWORD)
        val places = places(c)
        if (places.list.isEmpty()) {
            places.errors.values.firstOrNull()?.let { throw it }
            throw NotReady(Reason.NO_PLACE)
        }
        val clones = BackupService.listClones(c)
        if (clones.isEmpty()) throw NotReady(Reason.NO_COPIES)
        val tmp = File(tempDir(c), "safe-${System.currentTimeMillis()}${SafeBackup.EXT}")
        try {
            val manifest = FileOutputStream(tmp).use { out ->
                BackupService.writeBackup(
                    // 0.2.48 (audit): «پشتیبان‌گیری الان» closes the copies first (as exportTo always did): a copy
                    // writing its database while it is read gives a backup whose database and journal do not
                    // match. The automatic backup still reads running copies (it must not close them).
                    c, out, BackupCrypto.KeySpec.PasswordKey(derived, null, perFile = true), kind, clones, stopClones = kind == BackupManifest.KIND_MANUAL,
                    progress = progress ?: BackupService.ProgressListener { _, _, _ -> },
                )
            }
            progress?.onProgress(BackupService.Stage.UPLOADING, 0, 0)
            val sync = SafeSync.distribute(tmp, manifest.createdAt, BackupPrefs.installId(c), manifest.clones.size, places.list)
            val errors = LinkedHashMap(places.errors).apply { putAll(sync.errors) }
            for ((w, t) in errors) CrashLog.record("safe backup to $w", t)
            Log.i(TAG, "backup ${manifest.clones.size} copies -> ${sync.written} errors=${errors.keys} pruned=${sync.pruned} size=${tmp.length()}")
            SafePrefs.recordBackup(c, if (sync.anyWritten) manifest.createdAt else SafePrefs.lastBackupAt(c),
                errors.entries.firstOrNull()?.let { "${it.key}: ${it.value.javaClass.simpleName}" })
            if (!sync.anyWritten) throw errors.values.firstOrNull() ?: IOException("no place written")
            return BackupOutcome(manifest, sync, errors)
        } finally {
            tmp.delete()
        }
    }

    /** Every backup in the places set up, newest first. */
    fun list(c: Context): Pair<List<SafeBackup.Stored>, Map<SafeBackup.Where, Throwable>> {
        val p = places(c)
        val (all, errors) = SafeSync.listAll(p.list)
        return all to (p.errors + errors)
    }

    /** The optional hint stored with a backup (read from its header), or null. */
    fun hintOf(file: File): String? = runCatching {
        (FileInputStream(file).use { BackupCrypto.peekHeader(it) } as? BackupCrypto.HeaderInfo.Password)?.hint
    }.getOrNull()

    /** Downloads (Drive) or copies (folder) a backup to a temp file so it can be read twice. */
    fun fetch(c: Context, s: SafeBackup.Stored): File {
        val place = places(c).list.firstOrNull { it.where == s.where } ?: throw NotReady(Reason.NO_PLACE)
        val tmp = File(tempDir(c), "restore-${System.currentTimeMillis()}${SafeBackup.EXT}")
        try {
            FileOutputStream(tmp).use { place.download(s, it) }
        } catch (t: Throwable) {
            tmp.delete(); throw t
        }
        return tmp
    }

    /** A file the user picked (ACTION_OPEN_DOCUMENT) copied to a temp file. */
    fun fetchUri(c: Context, uri: android.net.Uri): File {
        val tmp = File(tempDir(c), "picked-${System.currentTimeMillis()}${SafeBackup.EXT}")
        try {
            (c.contentResolver.openInputStream(uri) ?: throw IOException("not readable")).use { i ->
                FileOutputStream(tmp).use { i.copyTo(it, 256 * 1024) }
            }
        } catch (t: Throwable) {
            tmp.delete(); throw t
        }
        return tmp
    }

    /**
     * Opens a fetched backup with [password]. Wrong password -> [WrongPassword] (nothing read,
     * nothing changed); damaged / newer -> BackupService.UserMessage.
     */
    fun open(file: File, password: CharArray): BackupService.Opened {
        val spec = BackupCrypto.KeySpec.Password((com.velora.multiclone.core.backup.BackupKey.normalize(password)?.toCharArray()) ?: password.copyOf())
        val manifest = try {
            BackupCrypto.decrypt(BufferedInputStream(FileInputStream(file))) { spec }.use { BackupArchive.readManifest(it) }
        } catch (e: BackupManifest.NewerFormat) {
            throw BackupService.UserMessage(Msg.NEWER_FORMAT)
        } catch (e: Exception) {
            if (BackupCrypto.isWrongKey(e)) throw WrongPassword()
            if (e is BackupCrypto.CorruptBackup || e is BackupArchive.BadArchive || e is BackupManifest.Companion.InvalidManifest) {
                throw BackupService.UserMessage(Msg.DAMAGED)
            }
            throw e
        }
        return BackupService.Opened(file, manifest, spec, temp = true)
    }

    /**
     * 0.2.38: opens a fetched backup with [password] and also returns the key derived for this file
     * (its own salt), so the background restore reads it without the password. Same errors as [open].
     */
    fun openForJob(file: File, password: CharArray): Pair<BackupService.Opened, PasswordKey.Derived> {
        // 0.2.44: a generated «کلید پشتیبان» is accepted pasted with spaces/dashes/any case; a
        // passphrase (advanced option) as typed
        var derived: PasswordKey.Derived? = null
        for (candidate in com.velora.multiclone.core.backup.BackupKey.candidates(password)) {
            try {
                derived = FileInputStream(file).use { BackupCrypto.passwordKeyFor(BufferedInputStream(it), candidate) }
                break
            } catch (e: Exception) {
                if (BackupCrypto.isWrongKey(e)) continue
                if (e is BackupCrypto.CorruptBackup) throw BackupService.UserMessage(Msg.DAMAGED)
                throw e
            } finally {
                candidate.fill('\u0000')
            }
        }
        if (derived == null) throw WrongPassword()
        val d: PasswordKey.Derived = derived!!
        return openWithKey(file, d) to d
    }

    /** Opens a backup with a key from [openForJob] (no password, no Argon2). */
    fun openWithKey(file: File, derived: PasswordKey.Derived): BackupService.Opened {
        val spec = BackupCrypto.KeySpec.PasswordKey(derived)
        val manifest = try {
            BackupCrypto.decrypt(BufferedInputStream(FileInputStream(file))) { spec }.use { BackupArchive.readManifest(it) }
        } catch (e: BackupManifest.NewerFormat) {
            throw BackupService.UserMessage(Msg.NEWER_FORMAT)
        } catch (e: Exception) {
            if (BackupCrypto.isWrongKey(e)) throw WrongPassword()
            if (e is BackupCrypto.CorruptBackup || e is BackupArchive.BadArchive || e is BackupManifest.Companion.InvalidManifest) {
                throw BackupService.UserMessage(Msg.DAMAGED)
            }
            throw e
        }
        return BackupService.Opened(file, manifest, spec, temp = false)
    }

    /**
     * The copies of a backup with the slot each would go to now (-1: no free slot), and missing apps.
     * 0.2.46: and the copy on this phone each one already is ([com.velora.multiclone.core.backup.RestoreMatch]),
     * which the restore goes into by default.
     */
    fun draftEntries(c: Context, manifest: BackupManifest): List<com.velora.multiclone.core.backup.RestoreJob.Companion.Entry> {
        val clones = BackupService.listClones(c)
        val existing = clones.groupBy { it.packageName }.mapValues { e -> e.value.mapTo(HashSet()) { it.slot } }
        val installed = manifest.clones.map { it.packageName }.filter { phoneHas(c, it) }.toSet()
        val matches = runCatching { matchesFor(manifest, clones) }
            .onFailure { CrashLog.record("restore match", it) }.getOrDefault(emptyMap())
        // 0.2.47: free slots are planned only for the copies that are NOT already on the phone (a matched
        // copy goes into its copy and needs no slot); the matched ones get a spare new slot after those
        // (debug / smoke «new» only, the screen no longer offers it)
        val unmatched = manifest.clones.map { it.key }.filter { it !in matches }.toSet()
        val plan = SafeBackup.plan(manifest.clones, unmatched, existing, installed)
        val slots = plan.steps.associate { it.entry.key to it.targetSlot }
        val taken = HashMap<String, Set<Int>>()
        for ((pkg, s) in existing) taken[pkg] = s
        for (st in plan.steps) taken[st.entry.packageName] = (taken[st.entry.packageName] ?: emptySet()) + st.targetSlot
        val spare = runCatching {
            BackupPlanner.steps(BackupPlanner.plan(manifest.clones.filter { it.key in matches }, taken, installed).map {
                if (it.action == BackupPlanner.Action.RESTORE) it.copy(action = BackupPlanner.Action.CONFLICT) else it
            }, taken, BackupPlanner.ConflictChoice.AS_NEW_COPY).associate { it.entry.key to it.targetSlot }
        }.getOrDefault(emptyMap())
        return manifest.clones.map { e ->
            val m = matches[e.key]
            com.velora.multiclone.core.backup.RestoreJob.Companion.Entry(e.key, e.packageName, displayName(e), e.bytes,
                (if (m != null) spare[e.key] else slots[e.key]) ?: -1, e.packageName !in installed, matchSlot = m?.slot ?: -1, matchHow = m?.how)
        }
    }

    /** 0.2.46: backup copy key -> the copy on this phone it is. */
    fun matchesFor(manifest: BackupManifest, clones: List<com.velora.multiclone.core.Clone>): Map<String, com.velora.multiclone.core.backup.RestoreMatch.Match> {
        val backed = manifest.clones.map { e ->
            val own = e.cloneId?.let { "c:$it" }
            com.velora.multiclone.core.backup.RestoreMatch.Backed(e.key, e.packageName, e.slot, e.customName,
                (listOfNotNull(own) + e.lineage + "b:${manifest.device.installId}/${e.key}").toSet(), own)
        }
        val phone = clones.map { cl ->
            val o = CloneOrigin.read(cl.slot, cl.packageName)
            com.velora.multiclone.core.backup.RestoreMatch.Phone(cl.packageName, cl.slot, cl.customName, CloneOrigin.ids(o), o.id?.let { "c:$it" })
        }
        return com.velora.multiclone.core.backup.RestoreMatch.match(backed, phone)
    }

    fun displayName(e: BackupManifest.Entry): String =
        e.customName?.takeIf { it.isNotBlank() } ?: (e.appLabel + " " + com.velora.multiclone.core.PersianDigits.toPersian(e.slot + 1))

    /** Lock for backup vs. restore: one at a time (the restore runner holds it per copy). */
    fun <T> exclusive(block: () -> T): T = synchronized(lock) { block() }

    data class RestoreOutcome(
        val restored: List<String>,
        val failed: Map<String, String>,
        val missingApps: List<String>,
        val noSlot: List<String>,
        val slots: Map<String, Int>,
    )

    private fun phoneHas(c: Context, pkg: String) =
        runCatching { c.packageManager.getApplicationInfo(pkg, 0); true }.getOrDefault(false)

    /**
     * Restores the [chosen] copies ("pkg@slot" of the backup) into free slots. Never replaces or
     * moves a live copy. When this install has no backup password yet, [password] becomes it (so
     * the automatic backup continues with the same password after a reinstall).
     */
    fun restore(c: Context, opened: BackupService.Opened, chosen: Set<String>, password: CharArray?): RestoreOutcome = synchronized(lock) {
        val existing = BackupService.listClones(c).groupBy { it.packageName }.mapValues { e -> e.value.mapTo(HashSet()) { it.slot } }
        val installed = opened.manifest.clones.map { it.packageName }.filter { phoneHas(c, it) }.toSet()
        val plan = SafeBackup.plan(opened.manifest.clones, chosen, existing, installed)
        val missing = plan.missingApps.map { it.customName ?: it.appLabel }
        val r = BackupService.restore(c, opened, plan.steps, missing)
        if (password != null && !SafePrefs.hasPassword(c)) {
            runCatching {
                SafePrefs.setDerived(c, PasswordKey.derive(password), hintOf(opened.file))
            }.onFailure { CrashLog.record("safe restore keep password", it) }
        }
        SafePrefs.setOfferAnswered(c)
        runCatching { SafeBackupWorker.sync(c) }
        Log.i(TAG, "restore ${plan.steps.joinToString { "${it.entry.key}->${it.targetSlot}" }} failed=${r.failed.keys} missing=$missing noSlot=${plan.noSlot.map { it.key }}")
        return RestoreOutcome(r.restored, r.failed, missing, plan.noSlot.map { it.customName ?: it.appLabel },
            plan.steps.associate { it.entry.key to it.targetSlot })
    }
}
