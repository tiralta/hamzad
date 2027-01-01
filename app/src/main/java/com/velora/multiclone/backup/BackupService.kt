package com.velora.multiclone.backup

import android.content.Context
import android.os.Build
import android.os.Looper
import android.util.Log
import com.velora.multiclone.CrashLog
import com.velora.multiclone.Engine
import com.velora.multiclone.CloneLook
import com.velora.multiclone.core.Clone
import com.velora.multiclone.core.GmsPolicy
import com.velora.multiclone.core.backup.BackupArchive
import com.velora.multiclone.core.backup.BackupCrypto
import com.velora.multiclone.core.backup.BackupManifest
import com.velora.multiclone.core.backup.BackupPlanner
import com.velora.multiclone.core.backup.BackupSummary
import com.velora.multiclone.core.backup.FullBackupCheck
import com.velora.multiclone.core.backup.KeyEnvelope
import com.velora.multiclone.core.backup.Keyring
import com.velora.multiclone.core.backup.RecoveryCode
import com.velora.multiclone.core.backup.KeySources
import com.velora.multiclone.core.backup.SecureEnvelope
import com.velora.multiclone.core.backup.RestoreSafety
import com.velora.multiclone.core.backup.LookRestore
import com.velora.multiclone.core.HomeLayouts
import com.velora.multiclone.HomeLayoutStore
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.CloneLabels
import top.niunaijun.blackbox.core.CloneStyles
import top.niunaijun.blackbox.core.env.BEnvironment
import top.niunaijun.blackbox.core.softks.FullRestore
import top.niunaijun.blackbox.fake.device.CopyIdentity
import top.niunaijun.blackbox.core.softks.SoftKeyStore
import top.niunaijun.blackbox.fake.frameworks.BAccountManager
import top.niunaijun.blackbox.utils.KeystoreNamespace

/**
 * Backup and restore of copies. Everything here blocks: call it from a background thread
 * (BackupJobs for the screen, BackupWorker for the periodic backup), never the UI thread.
 *
 * Saved for each copy: its virtual data as the engine stores it (see BackupArchive: private
 * data, device-encrypted data, its Android/data folder) and its name. The apps themselves are
 * not saved: a copy runs from the app installed on the phone, so on restore that app must be
 * installed on the phone (from its store) first.
 *
 * Local data is never deleted: a restore only adds copies, or with REPLACE (chosen explicitly)
 * first moves the copy's current data to a "restore-safety" folder.
 *
 * Full restore («بازگردانی کامل حساب»): a copy's software keystore (its key list, decrypted from
 * this install's master key) goes into the archive, which BackupCrypto encrypts with the
 * account's backup key; on restore it is re-encrypted with the new install's master key before
 * the copy can start, and the option is turned on again for that copy.
 */
object BackupService {
    private const val TAG = "MultiCloneBackup"
    const val BACKUP_PREFIX = "hamzad-backup-"
    /** 0.2.9 final: Drive names say nothing (no app name, version or date): "hz-b-<random>.bin". */
    const val DRIVE_PREFIX = "hz-b-"
    const val EXT = ".hmzb"

    /** An error whose message is already user-facing Persian. */
    class UserMessage(message: String) : IOException(message)

    /** Asked for the optional passphrase when the account key is protected by one. */
    fun interface PassphraseProvider {
        /** Null = the user cancelled. [wrongBefore]: the previous one did not match. */
        fun passphrase(wrongBefore: Boolean): CharArray?
    }

    enum class Stage { PREPARING, PACKING, UPLOADING, DOWNLOADING, RESTORING }

    fun interface ProgressListener {
        fun onProgress(stage: Stage, done: Long, total: Long)
    }

    private val NO_PROGRESS = ProgressListener { _, _, _ -> }

    // ---- engine helpers (blocking) ----

    private fun <T> await(start: ((Result<T>) -> Unit) -> Unit): T {
        check(Looper.myLooper() != Looper.getMainLooper()) { "backup call on the UI thread" }
        val latch = CountDownLatch(1)
        var out: Result<T>? = null
        start { out = it; latch.countDown() }
        if (!latch.await(3, TimeUnit.MINUTES)) throw IOException("engine did not answer")
        return out!!.getOrThrow()
    }

    private fun <T> engine(task: () -> T): T = await { done -> Engine.run(task, done) }

    /**
     * The copies to back up: the engine's list plus every copy saved on disk that the engine did
     * not load (its phone app uninstalled / archived / mid-update). Before, such a hidden copy
     * was left out of the automatic backups, and pruning then dropped the older backups that
     * still had it. Throws when the engine could not be asked (never "no copies").
     */
    fun listClones(context: Context): List<Clone> {
        val live = await<List<Clone>> { done -> Engine.read({ Engine.listClones(context.applicationContext) }, done) }
        val disk = Engine.listClonesFromDisk(context.applicationContext)
        val hidden = com.velora.multiclone.core.CloneList.hiddenOnDisk(live, disk)
        if (hidden.isNotEmpty()) Log.w(TAG, "backing up copies the engine did not load: " + hidden.joinToString { it.packageName + "@" + it.slot })
        return com.velora.multiclone.core.CloneList.union(live, disk)
    }

    private fun parts(pkg: String, slot: Int): Map<String, File> {
        val m = LinkedHashMap<String, File>()
        m[BackupArchive.PART_DATA] = BEnvironment.getDataDir(pkg, slot)
        m[BackupArchive.PART_DE] = BEnvironment.getDeDataDir(pkg, slot)
        if (BEnvironment.getExternalVirtualRoot() != null) {
            m[BackupArchive.PART_EXT] = BEnvironment.getExternalDataDir(pkg, slot)
            // 0.2.44: the copy's Android/media and Android/obb folders go with it too
            m[BackupArchive.PART_MEDIA] = File(BEnvironment.getExternalUserDir(slot), "Android/media/$pkg")
            m[BackupArchive.PART_OBB] = BEnvironment.getExternalObbDir(pkg, slot)
        }
        return m
    }

    /**
     * 0.2.44: why [pkg] in [slot] keeps keys in this phone's chip, as short reasons (empty: none
     * known). From the copy's own routing notes (keys the engine sent to the real keystore since
     * 0.2.44), the shared pre-0.2.9 keys it used, and its namespaced real keys from before.
     */
    fun hardwareKeyReasons(pkg: String, slot: Int, hasRealKeys: Boolean): List<String> {
        val out = LinkedHashSet<String>()
        runCatching {
            for ((alias, v) in FullRestore.routes(slot, pkg)) {
                if (!v.startsWith("REAL")) continue
                // only keys that still exist in software do not count; a REAL route is a chip key
                out += v.substringAfter('\t').ifEmpty { "real keystore" }
            }
            if (FullRestore.legacyUsed(slot, pkg).isNotEmpty()) out += "shared key from before 0.2.9"
        }
        if (hasRealKeys && out.isEmpty()) out += "made before full restore"
        return out.toList()
    }

    private fun versionOf(context: Context, pkg: String): Pair<String?, Long?> = runCatching {
        val pi = context.packageManager.getPackageInfo(pkg, 0)
        pi.versionName to (if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong())
    }.getOrDefault(null to null)

    private fun phoneHas(context: Context, pkg: String): Boolean =
        runCatching { context.packageManager.getApplicationInfo(pkg, 0); true }.getOrDefault(false)

    // ---- account keys (0.2.9 final: never readable in Drive) ----

    /**
     * Shows a new recovery code once and asks for one (called from a background thread; blocks
     * until the user answered). The default path with Google Block Store E2EE never uses it.
     */
    interface RecoveryUi {
        /** [code] made on this phone; true once the user says it is saved, false = cancelled. */
        fun showNewCode(code: String): Boolean

        /** The recovery code as typed, or null when cancelled. [wrongBefore]: the last one did not match. */
        fun askCode(wrongBefore: Boolean): CharArray?
    }

    /**
     * The account's keyring (see Keyring / SecureEnvelope / KeySources, docs/backup.md):
     *  1. this phone's cached copy (wrapped by a key of this phone's Android Keystore), when it
     *     matches the key file in Drive;
     *  2. Google Block Store (this phone, or restored with the phone's own restore);
     *  3. 0.2.10: the Drive escrow in the key file (the Google account alone is enough: after
     *     «Clear storage», reinstall or on a new phone with phone backup off);
     *  4. the recovery code ([ui] asks for it), for key files made before 0.2.10 on a phone that
     *     has none of the above;
     *  5. none yet: made now, with Block Store (when E2EE is available) and the Drive escrow. The
     *     key of the old plain/passphrase key file (if any) is kept in the ring so older backups
     *     still open. A recovery code is optional («ساخت کد بازیابی تازه»).
     * A key file without an escrow (made before 0.2.10) gets one as soon as this phone holds the
     * keyring.
     */
    fun accountKeyring(context: Context, drive: DriveClient, email: String, ui: RecoveryUi?, passphrase: PassphraseProvider?): Keyring {
        val file = drive.list(SecureEnvelope.FILE_NAME).minByOrNull { it.createdTime }
        if (file != null) {
            val env = SecureEnvelope.parse(String(drive.downloadBytes(file.id)))
            var ring: Keyring? = null
            var fromBlockStore = false
            for (src in KeySources.order(env, canAskUser = ui != null)) {
                ring = when (src) {
                    KeySources.Source.CACHE -> cachedRing(context, email)?.takeIf { env.matches(it) }
                    KeySources.Source.BLOCK_STORE -> BlockStoreKeys.retrieve(context)
                        ?.let { runCatching { Keyring.parse(it) }.getOrNull() }?.takeIf { env.matches(it) }
                        ?.also { fromBlockStore = true }
                    KeySources.Source.ESCROW -> runCatching { env.openWithEscrow() }
                        .onFailure { Log.w(TAG, "Drive escrow does not open: $it") }.getOrNull()
                    KeySources.Source.RECOVERY_CODE -> openWithCode(env, ui)
                }
                if (ring != null) {
                    if (src != KeySources.Source.CACHE) {
                        BackupPrefs.cacheBlob(context, ringSlot(email), ring.serialize())
                        if (!fromBlockStore) BlockStoreKeys.store(context, ring.serialize(), cloud = BlockStoreKeys.e2eeAvailable(context) == true)
                    }
                    Log.i(TAG, "keyring from $src")
                    break
                }
            }
            val found = ring ?: throw UserMessage(if (env.recovery != null) Msg.NEEDS_CODE else Msg.KEYS_NOT_ON_PHONE)
            if (KeySources.needsEscrow(env)) {
                runCatching { drive.updateBytes(file.id, env.withEscrow(found).toJson().toByteArray()) }
                    .onSuccess { Log.i(TAG, "Drive escrow added to the key file") }
                    .onFailure { Log.w(TAG, "Drive escrow not added (next time): $it") }
            }
            return found
        }
        val legacy = legacyKey(context, drive, email, passphrase)
        val fresh = Keyring.new()
        val ring = if (legacy == null) fresh else Keyring(listOf(legacy) + fresh.keys, fresh.currentId)
        val e2ee = BlockStoreKeys.e2eeAvailable(context) == true
        val inBlockStore = BlockStoreKeys.store(context, ring.serialize(), cloud = e2ee)
        val env = SecureEnvelope.create(ring, blockStore = e2ee && inBlockStore, recoveryCode = null, escrow = true)
        drive.uploadBytes(env.toJson().toByteArray(), SecureEnvelope.FILE_NAME)
        BackupPrefs.cacheBlob(context, ringSlot(email), ring.serialize())
        // two phones making one at the same moment: the oldest file wins, the same on every phone
        val oldest = drive.list(SecureEnvelope.FILE_NAME).minByOrNull { it.createdTime }
        if (oldest != null) {
            val winner = SecureEnvelope.parse(String(drive.downloadBytes(oldest.id)))
            if (!winner.matches(ring)) {
                Log.w(TAG, "another phone made the key file first; using it")
                return accountKeyring(context, drive, email, ui, passphrase)
            }
        }
        Log.i(TAG, "secure key file made: blockStore=${env.blockStore} escrow=true keys=${ring.keys.size}")
        return ring
    }

    /**
     * 0.2.10, right after a Google sign-in: makes sure the account's keyring is escrowed in Drive
     * (key file made, or an older one upgraded) without asking anything. A key file this phone
     * cannot open without a recovery code is left as it is (the code is asked at the first restore).
     */
    fun ensureEscrow(context: Context, drive: DriveClient, email: String) {
        runCatching { accountKeyring(context, drive, email, ui = null, passphrase = null) }
            .onFailure { Log.w(TAG, "escrow at sign-in skipped: $it") }
    }

    private fun ringSlot(email: String) = "ring_" + email.lowercase()

    private fun cachedRing(context: Context, email: String): Keyring? =
        BackupPrefs.cachedBlob(context, ringSlot(email))?.let { runCatching { Keyring.parse(it) }.getOrNull() }

    private fun openWithCode(env: SecureEnvelope, ui: RecoveryUi?): Keyring {
        if (env.recovery == null) throw UserMessage(Msg.KEYS_NOT_ON_PHONE)
        val u = ui ?: throw UserMessage(Msg.NEEDS_CODE)
        var wrong = false
        repeat(5) {
            val c = u.askCode(wrong) ?: throw UserMessage(Msg.NEEDS_CODE)
            try {
                if (!RecoveryCode.looksLikeCode(c)) { wrong = true; return@repeat }
                return env.openWithCode(c)
            } catch (e: BackupCrypto.WrongKey) {
                wrong = true
            } finally {
                c.fill(' ')
            }
        }
        throw UserMessage(Msg.CODE_WRONG)
    }

    /** The key of the pre-0.2.9-final key file ("hamzad-key.json"), kept only to open older backups. */
    private fun legacyKey(context: Context, drive: DriveClient, email: String, passphrase: PassphraseProvider?): ByteArray? {
        val file = drive.list(KeyEnvelope.FILE_NAME).minByOrNull { it.createdTime } ?: return null
        val env = KeyEnvelope.parse(String(drive.downloadBytes(file.id)))
        BackupPrefs.cachedKey(context, email)?.let { if (BackupCrypto.keyIdHex(it) == env.keyIdHex) return it }
        return if (!env.needsPassphrase) env.open() else openWithPassphrase(env, passphrase)
    }

    private fun openWithPassphrase(env: KeyEnvelope, provider: PassphraseProvider?): ByteArray {
        var wrong = false
        repeat(5) {
            val p = provider?.passphrase(wrong) ?: throw UserMessage(Msg.PASSPHRASE_NEEDED)
            try {
                return env.open(p)
            } catch (e: BackupCrypto.WrongKey) {
                wrong = true
            } finally {
                p.fill(' ')
            }
        }
        throw UserMessage(Msg.PASSPHRASE_WRONG)
    }

    /**
     * «کد بازیابی تازه»: a new recovery code for the account's keyring (shown once); the key
     * file in Drive is rewritten with it (an older code stops working). Keys never change, so
     * every backup stays readable.
     */
    fun newRecoveryCode(context: Context, drive: DriveClient, email: String, ui: RecoveryUi, passphrase: PassphraseProvider?) {
        val ring = accountKeyring(context, drive, email, ui, passphrase)
        val file = drive.list(SecureEnvelope.FILE_NAME).minByOrNull { it.createdTime } ?: throw IOException("key file missing")
        val old = SecureEnvelope.parse(String(drive.downloadBytes(file.id)))
        val code = RecoveryCode.generate()
        if (!ui.showNewCode(code)) throw UserMessage(Msg.CODE_NOT_SAVED)
        val env = SecureEnvelope.create(ring, blockStore = old.blockStore, recoveryCode = code.toCharArray(), escrow = true)
        drive.updateBytes(file.id, env.toJson().toByteArray())
    }

    /** Whether the account's key file asks for a recovery code on a phone without the keys (info for the screen). */
    fun keyProtection(drive: DriveClient): SecureEnvelope? =
        drive.list(SecureEnvelope.FILE_NAME).minByOrNull { it.createdTime }?.let { SecureEnvelope.parse(String(drive.downloadBytes(it.id))) }

    // ---- backup ----

    /**
     * Writes an encrypted backup of [clones] (null = all) to [out]. [stopClones]: close the copies
     * first so their databases are consistent (manual backup); the automatic backup does not
     * close a copy the user may be using.
     */
    fun writeBackup(
        context: Context,
        out: OutputStream,
        spec: BackupCrypto.KeySpec,
        kind: String,
        clones: List<Clone>? = null,
        stopClones: Boolean,
        progress: ProgressListener = NO_PROGRESS,
    ): BackupManifest {
        progress.onProgress(Stage.PREPARING, 0, 0)
        val list = clones ?: listClones(context)
        // 0.2.43: the Google services installed in the slots of these copies (backed up with them)
        val googleInSlots: List<Pair<String, Int>> = runCatching {
            engine {
                list.map { it.slot }.distinct().sorted().flatMap { slot ->
                    GmsPolicy.GOOGLE_PACKAGES.filter { runCatching { BlackBoxCore.get().isInstalled(it, slot) }.getOrDefault(false) }.map { it to slot }
                }
            }
        }.onFailure { CrashLog.record("backup google services list", it) }.getOrDefault(emptyList())
        if (stopClones) {
            for (c in list) runCatching { engine { BlackBoxCore.get().stopPackage(c.packageName, c.slot) } }
            for ((p, slot) in googleInSlots) runCatching { engine { BlackBoxCore.get().stopPackage(p, slot) } }
        }
        // 0.2.11: each copy's look (PR #9: color, «سنجاق») goes into its entry; the name already did
        val styleColors = runCatching { CloneStyles.all() }.getOrDefault(emptyMap())
        val stylePins = runCatching { CloneStyles.pins() }.getOrDefault(emptyMap())
        val favorites = runCatching { com.velora.multiclone.FavoriteStore.all(context) }.getOrNull()
        // 0.2.42: copies that still keep a key in the phone's hardware keystore (cannot be backed up)
        val hardware = runCatching { copiesWithHardwareKeys(list).map { it.packageName to it.slot }.toSet() }
            .onFailure { CrashLog.record("backup hardware keys check", it) }.getOrNull()
        val sources = list.map { c ->
            val (vn, vc) = versionOf(context, c.packageName)
            val keys = runCatching { FullRestore.exportPlain(c.slot, c.packageName) }
                .onFailure { CrashLog.record("backup software keys ${c.packageName}@${c.slot}", it) }.getOrNull()
            // «بازیابی کامل»: the copy's own AccountManager accounts (sign-in of apps that keep it there)
            val accounts = runCatching { engine { BAccountManager.get().exportAccounts(c.slot, c.packageName) } }
                .onFailure { CrashLog.record("backup accounts ${c.packageName}@${c.slot}", it) }.getOrNull()
            // 0.2.42: the ANDROID_ID the copy sees goes with it (apps tie sign-ins to it)
            val identity = runCatching { CopyIdentity.export(c.slot, c.packageName) }
                .onFailure { CrashLog.record("backup identity ${c.packageName}@${c.slot}", it) }.getOrNull()
            val blobs = LinkedHashMap<String, ByteArray>()
            if (keys != null) blobs[BackupArchive.KEYS_FILE] = keys
            if (accounts != null && accounts.isNotEmpty()) blobs[BackupArchive.ACCOUNTS_FILE] = accounts
            if (identity != null) blobs[CopyIdentity.BLOB] = identity
            // 0.2.46: the copy's recorded chip operations («ضبط کلید») go on to the next move too
            runCatching { top.niunaijun.blackbox.core.softks.HwOpCache.exportPlain(c.slot, c.packageName) }
                .onFailure { CrashLog.record("backup recorded chip operations ${c.packageName}@${c.slot}", it) }.getOrNull()
                ?.let { blobs[top.niunaijun.blackbox.core.softks.HwOpCache.BLOB] = it }
            BackupArchive.Source(
                BackupManifest.Entry(
                    c.packageName, c.slot, c.appLabel, c.customName, vn, vc,
                    fullRestore = FullRestore.isOn(c.slot, c.packageName),
                    softKeys = if (keys != null) FullRestore.liveKeys(c.slot, c.packageName) else 0,
                    accounts = blobs.containsKey(BackupArchive.ACCOUNTS_FILE),
                    color = styleColors[CloneStyles.key(c.packageName, c.slot)],
                    pinSeq = stylePins[CloneStyles.key(c.packageName, c.slot)],
                    // 0.2.22: the account types in the backup (manifest, informational)
                    accountTypes = accountTypes(blobs[BackupArchive.ACCOUNTS_FILE]),
                    // 0.2.41 (owner): «مورد علاقه» comes back with the copy (it orders the grid too)
                    favorite = favorites?.let { c.packageName in it },
                    identity = identity != null,
                    hardwareKeys = hardware?.let { h ->
                        (c.packageName to c.slot) in h || hardwareKeyReasons(c.packageName, c.slot, false).isNotEmpty()
                    },
                    hardwareKeyReasons = hardwareKeyReasons(c.packageName, c.slot, hardware?.contains(c.packageName to c.slot) == true),
                    // 0.2.45 «ضبط کلید»: chip operations recorded in the old app, carried on to the next move
                    hwOps = if (blobs.containsKey(top.niunaijun.blackbox.core.softks.HwOpCache.BLOB)) top.niunaijun.blackbox.core.softks.HwOpCache.count(c.slot, c.packageName) else 0,
                    // 0.2.46: which copy this is, so a restore finds it again instead of making a second one
                    cloneId = if (debugNoCloneIds) null else runCatching { CloneOrigin.ensureId(c.slot, c.packageName) }.getOrNull(),
                    lineage = if (debugNoCloneIds) emptyList() else runCatching { CloneOrigin.read(c.slot, c.packageName).sources }.getOrDefault(emptyList()),
                ),
                parts(c.packageName, c.slot),
                blobs,
            )
        }
        // 0.2.43 (owner 31 Dec: every restored copy must open already signed in): each slot's Google
        // services with their data and the slot's Google accounts (accounts.bin of the GMS entry),
        // its ANDROID_ID and software keys, like a copy. Play services' downloaded modules are left out.
        val serviceSources = googleInSlots.mapNotNull { (p, slot) ->
            runCatching {
                val (vn, vc) = versionOf(context, p)
                val blobs = signInBlobs(p, slot)
                BackupArchive.Source(
                    BackupManifest.Entry(
                        p, slot, p, null, vn, vc,
                        fullRestore = FullRestore.isOn(slot, p),
                        softKeys = if (blobs.containsKey(BackupArchive.KEYS_FILE)) FullRestore.liveKeys(slot, p) else 0,
                        accounts = blobs.containsKey(BackupArchive.ACCOUNTS_FILE),
                        accountTypes = accountTypes(blobs[BackupArchive.ACCOUNTS_FILE]),
                        identity = blobs.containsKey(CopyIdentity.BLOB),
                    ),
                    parts(p, slot),
                    blobs,
                    skipTop = if (p == GmsPolicy.GMS) BackupArchive.SERVICE_SKIP_TOP else emptyMap(),
                )
            }.onFailure { CrashLog.record("backup google services $p@$slot", it) }.getOrNull()
        }
        val counted = sources.map { s ->
            val st = BackupArchive.scan(s)
            BackupArchive.Source(s.entry.copy(files = st.files, bytes = st.bytes), s.parts, s.blobs, s.skipTop)
        }
        val countedServices = serviceSources.map { s ->
            val st = BackupArchive.scan(s)
            BackupArchive.Source(s.entry.copy(files = st.files, bytes = st.bytes), s.parts, s.blobs, s.skipTop)
        }
        if (countedServices.isNotEmpty()) Log.i(TAG, "backup google services: " + countedServices.joinToString { "${it.entry.key} acct=${it.entry.accounts} files=${it.entry.files} bytes=${it.entry.bytes}" })
        val (appVn, appVc) = versionOf(context, context.packageName)
        val hasMediaOrObb = (counted + countedServices).any { s -> BackupArchive.FORMAT4_PARTS.any { BackupArchive.hasFiles(s, it) } }
        val manifest = BackupManifest(
            formatVersion = BackupManifest.versionFor(hasKeys = counted.any { it.blobs.isNotEmpty() }, hasServices = countedServices.isNotEmpty(), hasMediaOrObb = hasMediaOrObb),
            appVersionName = appVn ?: "?",
            appVersionCode = appVc ?: 0,
            createdAt = System.currentTimeMillis(),
            device = BackupManifest.Device(Build.MANUFACTURER ?: "", Build.MODEL ?: "", Build.VERSION.SDK_INT, BackupPrefs.installId(context)),
            kind = kind,
            clones = counted.map { it.entry },
            // 0.2.23 «مدیریت کلون‌ها»: the home order and folders of these copies (optional field)
            homeLayout = runCatching {
                HomeLayouts.restrictTo(HomeLayoutStore.get(context), counted.map { it.entry.key }.toSet()).takeIf { !it.isEmpty }
            }.onFailure { CrashLog.record("backup home layout", it) }.getOrNull(),
            services = countedServices.map { it.entry },
        )
        val total = manifest.totalBytes
        // 0.2.44: a password backup with a per-file key also gets the outer app-key layer (OuterSeal):
        // the file needs Hamzad AND the password; without the embedded key (native lib missing) it
        // is written with the password layer only (still complete and safe), and noted
        val sink: OutputStream = if (spec is BackupCrypto.KeySpec.PasswordKey && spec.perFile) {
            runCatching { com.velora.multiclone.core.backup.OuterSeal.seal(BufferedOutputStream(out, 256 * 1024)) }
                .onFailure { CrashLog.record("backup outer seal unavailable", it) }
                .getOrElse { BufferedOutputStream(out, 256 * 1024) }
        } else BufferedOutputStream(out, 256 * 1024)
        BackupCrypto.encrypt(sink, spec).use { enc ->
            BackupArchive.write(enc, manifest, counted + countedServices, onFile = { progress.onProgress(Stage.PACKING, it, total) })
        }
        return manifest
    }

    /** Software keys, AccountManager accounts and ANDROID_ID of [pkg] in [slot] (backup blobs). */
    private fun signInBlobs(pkg: String, slot: Int): LinkedHashMap<String, ByteArray> {
        val keys = runCatching { FullRestore.exportPlain(slot, pkg) }
            .onFailure { CrashLog.record("backup software keys $pkg@$slot", it) }.getOrNull()
        val accounts = runCatching { engine { BAccountManager.get().exportAccounts(slot, pkg) } }
            .onFailure { CrashLog.record("backup accounts $pkg@$slot", it) }.getOrNull()
        val identity = runCatching { CopyIdentity.export(slot, pkg) }
            .onFailure { CrashLog.record("backup identity $pkg@$slot", it) }.getOrNull()
        val blobs = LinkedHashMap<String, ByteArray>()
        if (keys != null) blobs[BackupArchive.KEYS_FILE] = keys
        if (accounts != null && accounts.isNotEmpty()) blobs[BackupArchive.ACCOUNTS_FILE] = accounts
        if (identity != null) blobs[CopyIdentity.BLOB] = identity
        // 0.2.45: recorded chip operations («ضبط کلید», from bridge 0.2.36d) go on with the copy
        runCatching { top.niunaijun.blackbox.core.softks.HwOpCache.exportPlain(slot, pkg) }
            .onFailure { CrashLog.record("backup recorded chip operations $pkg@$slot", it) }.getOrNull()
            ?.let { blobs[top.niunaijun.blackbox.core.softks.HwOpCache.BLOB] = it }
        return blobs
    }

    private fun accountTypes(blob: ByteArray?): List<String> = if (blob == null) emptyList() else runCatching {
        top.niunaijun.blackbox.core.system.accounts.AccountsCodec.decode(blob).mapNotNull { it.type }.distinct().sorted()
    }.getOrDefault(emptyList())

    private fun tempDir(context: Context): File = File(context.cacheDir, "backup-tmp").apply { mkdirs() }

    private fun ensureSpace(dir: File, need: Long) {
        if (dir.usableSpace < need + 50L * 1024 * 1024) throw UserMessage(Msg.NO_SPACE)
    }

    private fun fileName(at: Long) =
        BACKUP_PREFIX + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(at)) + EXT

    private fun driveName() = DRIVE_PREFIX + BackupCrypto.randomBytes(12).joinToString("") { "%02x".format(it) } + ".bin"

    data class BackupResult(val manifest: BackupManifest?, val skippedEmpty: Boolean = false)

    /** Backs up to the user's Drive appDataFolder. Automatic backups with no copies are skipped. */
    fun backupToDrive(
        context: Context,
        drive: DriveClient,
        email: String,
        kind: String,
        stopClones: Boolean,
        passphrase: PassphraseProvider?,
        progress: ProgressListener = NO_PROGRESS,
        ui: RecoveryUi? = null,
    ): BackupResult {
        val clones = listClones(context)
        if (kind == BackupManifest.KIND_AUTO && !BackupPlanner.shouldRunAuto(clones.size)) return BackupResult(null, true)
        if (clones.isEmpty()) throw UserMessage(Msg.NOTHING_TO_BACK_UP)
        val ring = accountKeyring(context, drive, email, ui, passphrase)
        val dir = tempDir(context)
        val tmp = File(dir, "upload-${System.currentTimeMillis()}$EXT")
        try {
            val estimate = clones.sumOf { c -> parts(c.packageName, c.slot).values.sumOf { du(it) } }
            ensureSpace(dir, estimate)
            val manifest = FileOutputStream(tmp).use {
                writeBackup(context, it, BackupCrypto.KeySpec.Ring(ring), kind, clones, stopClones, progress)
            }
            val size = tmp.length()
            drive.upload(tmp, driveName(), manifest.summary().toPrivateProperties()) { done, _ ->
                progress.onProgress(Stage.UPLOADING, done, size)
            }
            BackupPrefs.recordBackup(context, manifest.createdAt)
            if (kind == BackupManifest.KIND_AUTO) prune(drive, BackupPrefs.installId(context))
            return BackupResult(manifest)
        } finally {
            tmp.delete() // our own temporary file, never user data
        }
    }

    private fun du(f: File): Long {
        if (!f.exists()) return 0
        var n = 0L
        f.walkTopDown().onEnter { !java.nio.file.Files.isSymbolicLink(it.toPath()) }.forEach { if (it.isFile) n += it.length() }
        return n
    }

    private fun prune(drive: DriveClient, installId: String) {
        runCatching {
            for (r in BackupPlanner.autoBackupsToPrune(remoteBackups(drive), installId)) drive.delete(r.id)
        }.onFailure { Log.w(TAG, "prune", it) }
    }

    fun remoteBackups(drive: DriveClient): List<BackupPlanner.Remote> =
        (drive.list(DRIVE_PREFIX) + drive.list(BACKUP_PREFIX)).distinctBy { it.id }.mapNotNull { f ->
            BackupSummary.fromProperties(f.appProperties)?.let { BackupPlanner.Remote(f.id, it) }
        }.sortedByDescending { it.summary.createdAt }

    // ---- restore ----

    /** A backup downloaded (or picked) and opened: its manifest and how to read it again. */
    class Opened(val file: File, val manifest: BackupManifest, val spec: BackupCrypto.KeySpec, private val temp: Boolean) {
        fun discard() {
            if (temp) file.delete()
        }
    }

    fun downloadFromDrive(
        context: Context,
        drive: DriveClient,
        email: String,
        fileId: String,
        sizeHint: Long,
        passphrase: PassphraseProvider?,
        progress: ProgressListener = NO_PROGRESS,
        ui: RecoveryUi? = null,
    ): Opened {
        val ring = accountKeyring(context, drive, email, ui, passphrase)
        val dir = tempDir(context)
        ensureSpace(dir, sizeHint)
        val tmp = File(dir, "download-${System.currentTimeMillis()}$EXT")
        try {
            FileOutputStream(tmp).use { out -> drive.download(fileId, out) { progress.onProgress(Stage.DOWNLOADING, it, sizeHint) } }
            return open(tmp, temp = true) { BackupCrypto.KeySpec.Ring(ring) }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    /**
     * Opens a backup file. [keyFor] supplies the key the header asks for (the account key, or a
     * passphrase for a file exported without a Google account).
     */
    fun open(file: File, temp: Boolean, keyFor: (BackupCrypto.HeaderInfo) -> BackupCrypto.KeySpec?): Opened {
        var used: BackupCrypto.KeySpec? = null
        val manifest = try {
            BackupCrypto.decrypt(BufferedInputStream(FileInputStream(file))) { info -> keyFor(info).also { used = it } }
                .use { BackupArchive.readManifest(it) }
        } catch (e: BackupManifest.NewerFormat) {
            throw UserMessage(Msg.NEWER_FORMAT)
        } catch (e: Exception) {
            if (BackupCrypto.isWrongKey(e)) throw UserMessage(Msg.WRONG_KEY)
            if (e is BackupCrypto.CorruptBackup || e is BackupArchive.BadArchive) throw UserMessage(Msg.DAMAGED)
            throw e
        }
        return Opened(file, manifest, used!!, temp)
    }

    fun headerOf(file: File): BackupCrypto.HeaderInfo = try {
        FileInputStream(file).use { BackupCrypto.peekHeader(it) }
    } catch (e: BackupCrypto.CorruptBackup) {
        throw UserMessage(Msg.DAMAGED)
    }

    fun plan(context: Context, opened: Opened): Pair<List<BackupPlanner.Item>, Map<String, Set<Int>>> {
        val existing = listClones(context).groupBy { it.packageName }.mapValues { e -> e.value.mapTo(HashSet()) { it.slot } }
        val installed = opened.manifest.clones.map { it.packageName }.filter { phoneHas(context, it) }.toSet()
        return BackupPlanner.plan(opened.manifest.clones, existing, installed) to existing
    }

    data class RestoreResult(val restored: List<String>, val failed: Map<String, String>, val missingApps: List<String>)

    /** Restores [steps] from [opened]. Never deletes anything on the phone. */
    fun restore(
        context: Context,
        opened: Opened,
        steps: List<BackupPlanner.Step>,
        missingApps: List<String>,
        progress: ProgressListener = NO_PROGRESS,
    ): RestoreResult {
        progress.onProgress(Stage.RESTORING, 0, 0)
        val failed = LinkedHashMap<String, String>()
        val ready = HashMap<String, BackupPlanner.Step>() // backup clone key -> step
        val stamp = RestoreSafety.newStamp(safetyRoots(), System.currentTimeMillis())
        for (s in steps) {
            val label = s.entry.customName ?: s.entry.appLabel
            try {
                engine {
                    runCatching { BlackBoxCore.get().createUser(s.targetSlot) }
                    if (!BlackBoxCore.get().isInstalled(s.entry.packageName, s.targetSlot)) {
                        val r = BlackBoxCore.get().installPackageAsUser(s.entry.packageName, s.targetSlot)
                        if (r == null || !r.success) throw IOException(r?.msg ?: "install failed")
                        CloneLabels.clear(s.entry.packageName, s.targetSlot)
                    }
                    runCatching { BlackBoxCore.get().stopPackage(s.entry.packageName, s.targetSlot) }
                }
                if (s.replace) moveAside(s.entry.packageName, s.targetSlot, stamp)
                ready[s.entry.key] = s
            } catch (t: Throwable) {
                CrashLog.record("restore prepare ${s.entry.key}", t)
                failed[label] = t.message ?: t.javaClass.simpleName
            }
        }
        // 0.2.43: the Google services of each backed-up slot go to the slot its first restored copy lands in
        val legacyJob = "legacy-$stamp"
        val googleTarget = LinkedHashMap<Int, Int>() // source slot -> target slot
        for (s in steps) if (s.entry.key in ready && opened.manifest.servicesOf(s.entry.slot).isNotEmpty()) googleTarget.putIfAbsent(s.entry.slot, s.targetSlot)
        val serviceKeys = googleTarget.keys.flatMap { opened.manifest.servicesOf(it) }.mapTo(HashSet()) { it.key }
        val hwOpBlobs = LinkedHashMap<String, ByteArray>()
        if (ready.isNotEmpty()) {
            val total = ready.values.sumOf { it.entry.bytes }
            BackupCrypto.decrypt(BufferedInputStream(FileInputStream(opened.file))) { opened.spec }.use { input ->
                BackupArchive.extract(input, { key, part ->
                    if (key in serviceKeys) return@extract stagingParts(legacyJob, key)[part]?.also { it.mkdirs() }
                    val s = ready[key] ?: return@extract null
                    parts(s.entry.packageName, s.targetSlot)[part]?.also { it.mkdirs() }
                }, onBytes = { progress.onProgress(Stage.RESTORING, it, total) }, onBlob = { key, name, bytes ->
                    if (key in serviceKeys) {
                        File(stagingParts(legacyJob, key)[BackupArchive.PART_KEYS]!!.apply { mkdirs() }, name).writeBytes(bytes)
                        return@extract
                    }
                    val s = ready[key]
                    if (s != null && name == top.niunaijun.blackbox.core.softks.HwOpCache.BLOB) {
                        // 0.2.45: imported after every blob (the software keys must be in place first)
                        hwOpBlobs[s.entry.key] = bytes
                    } else if (s != null && name == BackupArchive.KEYS_FILE) {
                        // before the copy's first start: its keys, re-encrypted for this install
                        // (0.2.46: a key failure never stops the rest of the files)
                        runCatching { FullRestore.importPlain(s.targetSlot, s.entry.packageName, bytes, "restore-$stamp") }
                            .onFailure { CrashLog.record("restore keys ${s.entry.key}", it) }
                    } else if (s != null && name == CopyIdentity.BLOB) {
                        // 0.2.42: the copy keeps its ANDROID_ID (before its first start)
                        restoreIdentity(s.targetSlot, s.entry.packageName, bytes, s.entry.key)
                    } else if (s != null && name == BackupArchive.ACCOUNTS_FILE) {
                        // its AccountManager accounts, into the slot it is restored to
                        val n = runCatching { engine { BAccountManager.get().importAccounts(s.targetSlot, s.entry.packageName, bytes) } }
                            .onFailure { CrashLog.record("restore accounts ${s.entry.key}", it) }.getOrDefault(-1)
                        if (n < 0) CrashLog.note("restore accounts ${s.entry.key}: not restored")
                        Log.i(TAG, "restore accounts ${s.entry.key} -> slot ${s.targetSlot}: $n")
                    }
                })
            }
            for ((k, bytes) in hwOpBlobs) {
                val st = ready[k] ?: continue
                runCatching { top.niunaijun.blackbox.core.softks.HwOpCache.importPlain(st.targetSlot, st.entry.packageName, bytes) }
                    .onFailure { CrashLog.record("restore recorded chip operations $k", it) }
            }
            for (k in serviceKeys) markStaged(legacyJob, k)
            for ((src, dst) in googleTarget) {
                runCatching { restoreGoogleSlot(context, opened.manifest.servicesOf(src), src, dst, legacyJob) }
                    .onFailure { CrashLog.record("restore google services $src", it) }
            }
            runCatching { dropStaging(legacyJob) }
        }
        val restored = ArrayList<String>()
        for (s in ready.values) {
            if (s.entry.fullRestore) {
                runCatching { FullRestore.setOn(s.targetSlot, s.entry.packageName, true) }
                    .onFailure { CrashLog.record("restore full-restore flag ${s.entry.key}", it) }
            }
            CloneLabels.set(s.entry.packageName, s.targetSlot, s.entry.customName)
            runCatching { engine { Engine.syncGoogleServices(context.applicationContext, s.targetSlot) } }
            // 0.2.41: a process the install woke up before the files arrived must not keep its empty state
            runCatching { engine { BlackBoxCore.get().stopPackage(s.entry.packageName, s.targetSlot) } }
            restored += s.entry.customName ?: s.entry.appLabel
        }
        restorePresentation(context, opened.manifest, ready.values.toList())
        return RestoreResult(restored, failed, missingApps)
    }

    // ---- 0.2.38: restore copy by copy (SafeRestoreRunner) ----

    /** Where copy [key]'s parts are staged before it exists: same filesystem as its real folders. */
    fun stagingParts(jobId: String, key: String): Map<String, File> {
        val m = LinkedHashMap<String, File>()
        val internal = File(stagingRoot(), "hz-restore/$jobId/$key")
        m[BackupArchive.PART_DATA] = File(internal, BackupArchive.PART_DATA)
        m[BackupArchive.PART_DE] = File(internal, BackupArchive.PART_DE)
        BEnvironment.getExternalVirtualRoot()?.let {
            m[BackupArchive.PART_EXT] = File(it, "hz-restore/$jobId/$key/${BackupArchive.PART_EXT}")
            m[BackupArchive.PART_MEDIA] = File(it, "hz-restore/$jobId/$key/${BackupArchive.PART_MEDIA}")
            m[BackupArchive.PART_OBB] = File(it, "hz-restore/$jobId/$key/${BackupArchive.PART_OBB}")
        }
        m[BackupArchive.PART_KEYS] = File(internal, BackupArchive.PART_KEYS)
        return m
    }

    fun dropStaging(jobId: String, key: String? = null) {
        val internal = File(stagingRoot(), "hz-restore/$jobId" + (key?.let { "/$it" } ?: ""))
        deleteTree(internal)
        BEnvironment.getExternalVirtualRoot()?.let { deleteTree(File(it, "hz-restore/$jobId" + (key?.let { k -> "/$k" } ?: ""))) }
    }

    /** Every staging folder of every job (a job that is gone left them). */
    fun dropAllStaging(keepJob: String?) {
        val roots = listOfNotNull(File(stagingRoot(), "hz-restore"),
            BEnvironment.getExternalVirtualRoot()?.let { File(it, "hz-restore") })
        for (r in roots) r.listFiles()?.forEach { if (it.name != keepJob) deleteTree(it) }
    }

    /** Deletes a folder without following links (a link is removed, never what it points to). */
    fun deleteTree(f: File) {
        if (java.nio.file.Files.isSymbolicLink(f.toPath())) { f.delete(); return }
        if (f.isDirectory) f.listFiles()?.forEach { deleteTree(it) }
        f.delete()
    }

    /** Moves the staged tree into [dst] (files replace same-named ones, folders merge). Repeatable. */
    private fun mergeMove(src: File, dst: File) {
        if (!src.exists()) return
        if (!dst.isDirectory && !dst.mkdirs() && !dst.isDirectory) throw IOException("mkdir $dst")
        for (child in src.listFiles() ?: emptyArray()) {
            val d = File(dst, child.name)
            val dIsLink = java.nio.file.Files.isSymbolicLink(d.toPath())
            if (child.isDirectory && d.isDirectory && !dIsLink) {
                mergeMove(child, d)
                continue
            }
            if (d.exists() || dIsLink) deleteTree(d)
            if (!child.renameTo(d)) {
                if (child.isDirectory) mergeMove(child, d) else child.copyTo(d, overwrite = true)
                deleteTree(child)
            }
        }
        src.delete()
    }

    /**
     * Puts a fully staged copy into [slot]. Repeatable after a restart (blobs are deleted once
     * imported, moving the staged files is repeatable, install is skipped when the slot has it).
     *
     * 0.2.41 (owner, phone: "the apps came back but not their data"): the files are moved into the
     * copy's folders BEFORE the copy is installed, and the copy is stopped again at the end. Before,
     * the copy was installed first: from that moment the engine registers its receivers, so a
     * broadcast (or Google services in the slot) could start the app on EMPTY folders while its
     * files were still being moved in; that process kept running with its fresh state (open
     * databases, in-memory settings it writes back) and overwrote the restored sign-in. Now the
     * first process of a restored copy can only ever see the restored files.
     * Returns the files found in the copy's folders afterwards (checked against the backup).
     */
    fun commitStaged(context: Context, manifest: BackupManifest, entry: BackupManifest.Entry, slot: Int, jobId: String, how: String = "new"): Long {
        val staged = stagingParts(jobId, entry.key)
        val wasInstalled = engine {
            runCatching { BlackBoxCore.get().createUser(slot) }
            val has = BlackBoxCore.get().isInstalled(entry.packageName, slot)
            // the end of an interrupted commit: nothing may run while the rest of the files move in
            if (has) runCatching { BlackBoxCore.get().stopPackage(entry.packageName, slot) }
            has
        }
        val real = parts(entry.packageName, slot)
        for ((part, dir) in staged) {
            if (part == BackupArchive.PART_KEYS) continue
            val to = real[part] ?: continue
            mergeMove(dir, to)
        }
        if (com.velora.multiclone.BuildConfig.DEBUG && debugFailCommit && how == "replace") throw IOException("debug: commit refused")
        val keysDir = staged[BackupArchive.PART_KEYS]!!
        // 0.2.46 (owner: all local data must come back even when a key cannot): from here on nothing
        // about keys, recorded operations, identity or accounts can fail the copy or hold back its
        // files; each failure is noted and the copy is still installed with all its data
        val keyIssues = ArrayList<String>()
        fun soft(what: String, block: () -> Unit) {
            runCatching {
                if (com.velora.multiclone.BuildConfig.DEBUG && debugFailKeyImport && what == "keys") throw IOException("debug: key import refused")
                block()
            }.onFailure { t -> keyIssues += what; CrashLog.record("restore $what ${entry.key}", t) }
        }
        // software keys before the first start too (the copy's keystore reads them at start)
        File(keysDir, BackupArchive.KEYS_FILE).takeIf { it.isFile }?.let { f ->
            soft("keys") { FullRestore.importPlain(slot, entry.packageName, f.readBytes(), "restore-$jobId") }
            f.delete()
        }
        // 0.2.45 «ضبط کلید»: after the software keys, the recorded chip operations and a software
        // stand-in for each recorded chip key (the copy answers them with no sign-in).
        // 0.2.46: into an existing copy the records it had are kept too (merged, the backup's win)
        val kept = existingDir(jobId, entry.key)
        val existingOps = File(kept, EXISTING_HWOPS).takeIf { it.isFile }?.readBytes()
        val backupOps = File(keysDir, top.niunaijun.blackbox.core.softks.HwOpCache.BLOB).takeIf { it.isFile }?.readBytes()
        val ops = top.niunaijun.blackbox.core.softks.HwOpCache.mergePlain(existingOps, backupOps) ?: backupOps
        if (ops != null) {
            soft("hwops") {
                val n = top.niunaijun.blackbox.core.softks.HwOpCache.importPlain(slot, entry.packageName, ops)
                Log.i(TAG, "restore recorded chip operations ${entry.key} -> slot $slot: stand-ins=$n merged=${existingOps != null}")
            }
        }
        File(keysDir, top.niunaijun.blackbox.core.softks.HwOpCache.BLOB).delete()
        // 0.2.44: from now on a key this copy looks for in vain is noted (it stayed in the old phone's chip)
        runCatching { FullRestore.markRestored(slot, entry.packageName, "restore-$jobId") }
        // 0.2.42: and its ANDROID_ID, before the first start (apps tie their sign-in to it)
        val idBlob = File(keysDir, CopyIdentity.BLOB).takeIf { it.isFile }
            ?: File(kept, EXISTING_IDENTITY).takeIf { it.isFile } // «جایگزینی» from a backup without one: the copy keeps its own
        idBlob?.let { f ->
            soft("identity") { restoreIdentity(slot, entry.packageName, f.readBytes(), entry.key) }
            f.delete()
        }
        if (entry.fullRestore) soft("fullRestore") { FullRestore.setOn(slot, entry.packageName, true) }
        engine {
            if (!wasInstalled && !BlackBoxCore.get().isInstalled(entry.packageName, slot)) {
                val r = BlackBoxCore.get().installPackageAsUser(entry.packageName, slot)
                if (r == null || !r.success) throw IOException(r?.msg ?: "install failed")
                CloneLabels.clear(entry.packageName, slot)
            }
        }
        File(keysDir, BackupArchive.ACCOUNTS_FILE).takeIf { it.isFile }?.let { f ->
            val n = runCatching { engine { BAccountManager.get().importAccounts(slot, entry.packageName, f.readBytes()) } }
                .onFailure { CrashLog.record("restore accounts ${entry.key}", it) }.getOrDefault(-1)
            if (n < 0) { CrashLog.note("restore accounts ${entry.key}: not restored"); keyIssues += "accounts" }
            Log.i(TAG, "restore accounts ${entry.key} -> slot $slot: $n")
            f.delete()
        }
        CloneLabels.set(entry.packageName, slot, entry.customName)
        // 0.2.46: which copy this is now (its id kept through a «جایگزینی», the backup's ids added)
        val keep = File(kept, EXISTING_ORIGIN).takeIf { it.isFile }?.let { CloneOrigin.parse(it.readText()) }
        CloneOrigin.recordRestore(slot, entry.packageName,
            com.velora.multiclone.core.backup.RestoreMatch.sourcesOf(entry.cloneId, entry.lineage, manifest.device.installId, entry.key), jobId, how, keep)
        runCatching { engine { Engine.syncGoogleServices(context.applicationContext, slot) } }
        // anything the install woke up was started on the restored files; still, the user's first
        // start is a clean one
        runCatching { engine { BlackBoxCore.get().stopPackage(entry.packageName, slot) } }
        dropStaging(jobId, entry.key)
        runCatching { File(jobDir(jobId), "${entry.key}.aside").delete(); deleteTree(kept) }
        val found = real.values.sumOf { countFiles(it) }
        if (keyIssues.isNotEmpty()) lastKeyIssues[entry.key] = keyIssues.joinToString("+")
        Log.i(TAG, "commit ${entry.key} -> slot $slot ($how): files in backup=${entry.files} found=$found keyIssues=${keyIssues.joinToString("+").ifEmpty { "none" }}")
        return found
    }

    /** 0.2.46: per copy key, what of its sign-in could not be put back (the copy and its files were). */
    val lastKeyIssues = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Debug builds only (restorematch smoke L): every software-key import fails, the files must still come back. */
    @Volatile var debugFailKeyImport = false
    /** Debug builds only (restorematch smoke F): a «جایگزینی» commit fails after its files were moved in. */
    @Volatile var debugFailCommit = false
    /** Debug builds only (restorematch smoke): backups without copy ids, like the old app's. */
    @Volatile var debugNoCloneIds = false

    /** What a «جایگزینی» kept of the existing copy for its commit (beside the staging, survives a retry). */
    private fun existingDir(jobId: String, key: String) = File(jobDir(jobId), "$key.existing")
    private const val EXISTING_HWOPS = "hwops.existing.bin"
    private const val EXISTING_ORIGIN = "origin.existing.txt"
    private const val EXISTING_IDENTITY = "identity.existing.txt"

    /**
     * 0.2.46 «جایگزینی اطلاعات نسخه‌های موجود»: before backup copy [key] is committed INTO the
     * existing copy [pkg]@[slot]: the copy is force-stopped, its recorded chip operations and its
     * origin are kept for the commit (merged), and its current data, keys and identity are moved
     * aside into «restore-safety» (renamed, never deleted; undo in «نسخه‌های کنار گذاشته‌شده»).
     * Once per job and copy (a kill after it does not move the restored files aside again).
     */
    fun prepareReplace(jobId: String, key: String, pkg: String, slot: Int) {
        val mark = File(jobDir(jobId), "$key.aside")
        if (mark.isFile) return
        engine {
            runCatching { BlackBoxCore.get().stopPackage(pkg, slot) }
        }
        val keysDir = existingDir(jobId, key).apply { mkdirs() }
        runCatching { top.niunaijun.blackbox.core.softks.HwOpCache.exportPlain(slot, pkg) }.getOrNull()
            ?.let { File(keysDir, EXISTING_HWOPS).writeBytes(it) }
        runCatching { File(FullRestore.dir(slot, pkg), CloneOrigin.FILE).takeIf { it.isFile }?.readText() }.getOrNull()
            ?.let { File(keysDir, EXISTING_ORIGIN).writeText(it) }
        runCatching { CopyIdentity.read(slot, pkg) }.getOrNull()?.let { File(keysDir, EXISTING_IDENTITY).writeBytes(CopyIdentity.encode(it)) }
        val stamp = RestoreSafety.newStamp(safetyRoots(), System.currentTimeMillis())
        moveAside(pkg, slot, stamp)
        mark.parentFile?.mkdirs()
        mark.writeText(stamp)
        Log.i(TAG, "replace $key -> $pkg@$slot: current data aside under $stamp")
    }

    /**
     * 0.2.48 (audit): undoes [prepareReplace] after the commit of [key] into [pkg]@[slot] failed for good:
     * what the commit put in so far goes aside under a new stamp, the copy's own data comes back (both
     * only renamed, RestoreSafety.undo). Returns the stamp put back, or null when nothing was aside.
     */
    fun rollbackReplace(context: Context, jobId: String, key: String, pkg: String, slot: Int): String? {
        val mark = File(jobDir(jobId), "$key.aside")
        val stamp = mark.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val entry = listSafety().firstOrNull { it.stamp == stamp }?.entries?.firstOrNull { it.packageName == pkg && it.slot == slot } ?: return null
        engine { runCatching { BlackBoxCore.get().stopPackage(pkg, slot) } }
        RestoreSafety.undo(safetyRoots(), entry, safetyTarget(pkg, slot), System.currentTimeMillis(), CloneLabels.get(pkg, slot) ?: "")
        entry.customName?.let { CloneLabels.set(pkg, slot, it.ifEmpty { null }) }
        mark.delete()
        runCatching { deleteTree(existingDir(jobId, key)) }
        runCatching { engine { Engine.syncGoogleServices(context.applicationContext, slot) } }
        return stamp
    }

    // ---- 0.2.43: a slot's Google services (Google accounts, Play services / Store data) ----

    private fun jobDir(jobId: String) = File(stagingRoot(), "hz-restore/$jobId")
    private fun stagedMark(jobId: String, key: String) = File(jobDir(jobId), "$key.staged")
    private fun googleLog(jobId: String) = File(jobDir(jobId), "google-slots.txt")

    /** The staged folders of [key] are complete (extraction finished). */
    fun markStaged(jobId: String, key: String) {
        val f = stagedMark(jobId, key)
        f.parentFile?.mkdirs()
        f.writeText("1")
    }

    fun isStaged(jobId: String, key: String): Boolean = stagedMark(jobId, key).isFile

    /** What this job decided for each backed-up slot's Google services: source slot -> "S>T result". */
    fun googleResults(jobId: String): Map<Int, String> = runCatching {
        googleLog(jobId).takeIf { it.isFile }?.readLines().orEmpty().mapNotNull { l ->
            l.substringBefore('>').toIntOrNull()?.let { it to l }
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun recordGoogle(jobId: String, source: Int, target: Int?, result: String) {
        val f = googleLog(jobId)
        f.parentFile?.mkdirs()
        f.appendText("$source>${target ?: "-"} $result\n")
        googleSeen.getOrPut(jobId) { java.util.concurrent.ConcurrentHashMap() }[source] = "$source>${target ?: "-"} $result"
        Log.i(TAG, "google services of slot $source -> ${target ?: "-"}: $result")
    }

    private val googleSeen = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<Int, String>>()

    /** This process's record of job [jobId]'s Google-services results (kept after the job's folder is gone). */
    fun googleSummary(jobId: String): String =
        googleSeen[jobId]?.toSortedMap()?.values?.joinToString(";") { it.replace(' ', '_') } ?: ""

    /** Marks slot [source]'s Google services as handled without restoring them (e.g. staging failed). */
    fun skipGoogle(jobId: String, source: Int, why: String) {
        if (googleResults(jobId).containsKey(source)) return
        recordGoogle(jobId, source, null, why)
    }

    /** Whether slot [slot] holds a Google account now (an account of a type Play services signs in). */
    fun hasGoogleAccount(slot: Int): Boolean = runCatching {
        GmsPolicy.GOOGLE_PACKAGES.any { p ->
            val blob = engine { BAccountManager.get().exportAccounts(slot, p) }
            blob != null && top.niunaijun.blackbox.core.system.accounts.AccountsCodec.decode(blob).isNotEmpty()
        }
    }.getOrDefault(true) // unknown: treat as signed in, never replace

    /**
     * 0.2.43: puts the Google services of backed-up slot [source] ([services], staged for job
     * [jobId]) into slot [target], before the first restored copy of that slot starts. Runs at
     * most once per source slot per job, and gives a slot at most one backed-up slot's services.
     * Never replaces a slot that already has a Google account («kept»); Google services left in
     * [target] without an account (a fresh state) are removed first so no fresh file mixes with
     * the restored ones. Skipped when «سرویس‌های گوگل» is off or the phone has no Play services.
     * Returns the result line (also in [googleResults]).
     */
    fun restoreGoogleSlot(context: Context, services: List<BackupManifest.Entry>, source: Int, target: Int, jobId: String): String {
        googleResults(jobId)[source]?.let { return it }
        val why: String? = when {
            services.isEmpty() -> "none"
            googleResults(jobId).values.any { it.substringAfter('>').substringBefore(' ') == target.toString() } -> "slotTaken"
            !com.velora.multiclone.Settings.googleServices(context) -> "off"
            !phoneHas(context, GmsPolicy.GMS) -> "noGms"
            services.any { !isStaged(jobId, it.key) } -> "notStaged"
            hasGoogleAccount(target) -> "kept"
            else -> null
        }
        if (why != null) {
            recordGoogle(jobId, source, target, why)
            for (s in services) dropStaging(jobId, s.key)
            return "$source>$target $why"
        }
        var accounts = 0
        var files = 0L
        val restored = ArrayList<String>()
        try {
            engine {
                runCatching { BlackBoxCore.get().createUser(target) }
                for (p in GmsPolicy.GOOGLE_PACKAGES) runCatching { BlackBoxCore.get().stopPackage(p, target) }
                // a fresh Play services without a Google account: replaced by the backed-up one
                for (p in GmsPolicy.GOOGLE_PACKAGES.reversed()) {
                    if (runCatching { BlackBoxCore.get().isInstalled(p, target) }.getOrDefault(false)) {
                        runCatching { BlackBoxCore.get().uninstallPackageAsUser(p, target) }
                            .onFailure { CrashLog.record("restore google: remove fresh $p@$target", it) }
                    }
                }
            }
            val order = GmsPolicy.GOOGLE_PACKAGES
            val list = services.sortedBy { order.indexOf(it.packageName).let { i -> if (i < 0) 99 else i } }
            for (e in list) {
                if (!phoneHas(context, e.packageName)) { dropStaging(jobId, e.key); continue }
                val staged = stagingParts(jobId, e.key)
                val real = parts(e.packageName, target)
                // leftovers of the removed fresh state never mix with the restored files
                for (dir in real.values) if (dir.exists()) deleteTree(dir)
                for ((part, dir) in staged) {
                    if (part == BackupArchive.PART_KEYS) continue
                    val to = real[part] ?: continue
                    mergeMove(dir, to)
                }
                val keysDir = staged[BackupArchive.PART_KEYS]!!
                File(keysDir, BackupArchive.KEYS_FILE).takeIf { it.isFile }?.let { f ->
                    // 0.2.46: a key failure never holds back the services' files
                    runCatching { FullRestore.importPlain(target, e.packageName, f.readBytes(), "restore-$jobId") }
                        .onFailure { CrashLog.record("restore google keys ${e.key}", it) }
                    f.delete()
                }
                runCatching { FullRestore.markRestored(target, e.packageName, "restore-$jobId") }
                File(keysDir, CopyIdentity.BLOB).takeIf { it.isFile }?.let { f ->
                    restoreIdentity(target, e.packageName, f.readBytes(), e.key)
                    f.delete()
                }
                if (e.fullRestore) runCatching { FullRestore.setOn(target, e.packageName, true) }
                restored += e.packageName
            }
            engine {
                for (p in restored) {
                    if (!BlackBoxCore.get().isInstalled(p, target)) {
                        val r = BlackBoxCore.get().installPackageAsUser(p, target)
                        if (r == null || !r.success) throw IOException("install $p: " + (r?.msg ?: "failed"))
                    }
                }
            }
            for (e in list) {
                if (e.packageName !in restored) continue
                val keysDir = stagingParts(jobId, e.key)[BackupArchive.PART_KEYS]!!
                File(keysDir, BackupArchive.ACCOUNTS_FILE).takeIf { it.isFile }?.let { f ->
                    val n = runCatching { engine { BAccountManager.get().importAccounts(target, e.packageName, f.readBytes()) } }
                        .onFailure { CrashLog.record("restore google accounts ${e.key}", it) }.getOrDefault(-1)
                    if (n > 0) accounts += n
                    if (n < 0) CrashLog.note("restore google accounts ${e.key}: not restored")
                    f.delete()
                }
                files += parts(e.packageName, target).values.sumOf { countFiles(it) }
                dropStaging(jobId, e.key)
            }
            runCatching { engine { Engine.syncGoogleServices(context.applicationContext, target) } }
            engine { for (p in GmsPolicy.GOOGLE_PACKAGES) runCatching { BlackBoxCore.get().stopPackage(p, target) } }
        } catch (t: Throwable) {
            CrashLog.record("restore google services $source -> $target", t)
            val r = "failed:" + (t.message ?: t.javaClass.simpleName).replace(' ', '_').take(80)
            recordGoogle(jobId, source, target, r)
            for (s in services) dropStaging(jobId, s.key)
            return "$source>$target $r"
        }
        val r = "ok pkgs=${restored.joinToString("+") { it.substringAfterLast('.') }} acct=$accounts files=$files"
        recordGoogle(jobId, source, target, r)
        return "$source>$target $r"
    }

    /** 0.2.42: writes the copy's own ANDROID_ID from its backup blob; a bad blob is noted, never fatal. */
    private fun restoreIdentity(slot: Int, pkg: String, blob: ByteArray, key: String) {
        val id = CopyIdentity.decode(blob)
        if (id == null) { CrashLog.note("restore identity $key: unreadable"); return }
        runCatching { CopyIdentity.write(slot, pkg, id) }
            .onSuccess { Log.i(TAG, "restore identity $key -> slot $slot") }
            .onFailure { CrashLog.record("restore identity $key", it) }
    }

    /** Regular files under [root] (links not followed), as the backup counts them. */
    fun countFiles(root: File): Long {
        if (!root.isDirectory || java.nio.file.Files.isSymbolicLink(root.toPath())) return 0
        var n = 0L
        for (k in root.listFiles() ?: emptyArray()) {
            if (java.nio.file.Files.isSymbolicLink(k.toPath())) continue
            if (k.isDirectory) { if (k.name !in BackupArchive.NOT_CARRIED_TOP) n += countFiles(k) }
            else if (k.isFile) n++
        }
        return n
    }

    /**
     * 0.2.41 (owner: the copies must come back in the old Hamzad's layout): the look (color, pin),
     * favorites and home place of EVERY copy this job restored so far, applied together. Before,
     * each copy was placed when it was committed, so the grid and the pins followed the restore's
     * order instead of the backup's. [steps] in any order; the backup's order decides.
     */
    fun restorePresentation(context: Context, manifest: BackupManifest, steps: List<BackupPlanner.Step>) {
        if (steps.isEmpty()) return
        restoreLook(steps)
        runCatching {
            val stars = steps.filter { it.entry.favorite == true }.map { it.entry.packageName }.toSet()
            if (stars.isNotEmpty()) com.velora.multiclone.FavoriteStore.addAll(context, stars)
        }.onFailure { CrashLog.record("restore favorites", it) }
        restoreHomeLayout(context, manifest, steps)
    }

    /** Slots of [pkg] that hold a copy now (live list + copies on disk the engine did not load). */
    fun installedSlots(context: Context, pkg: String): Set<Int> =
        listClones(context).filter { it.packageName == pkg }.mapTo(HashSet()) { it.slot }

    /** blackbox/data (holds data/user and data/user_de: one filesystem, so staged folders are renamed in). */
    private fun stagingRoot(): File = BEnvironment.getUserDir(0).parentFile!!.parentFile!!

    /**
     * 0.2.23 «مدیریت کلون‌ها»: the restored copies get their place and folders from the backup
     * ([HomeLayouts.restore]: the phone's own order and folders never move; a backup without them,
     * from an older version, leaves the restored copies on the main grid). Never fails a restore.
     */
    private fun restoreHomeLayout(context: Context, manifest: BackupManifest, steps: List<BackupPlanner.Step>) {
        if (steps.isEmpty()) return
        runCatching {
            val map = steps.associate { it.entry.key to CloneStyles.key(it.entry.packageName, it.targetSlot) }
            val after = HomeLayoutStore.update(context) { HomeLayouts.restoreAgain(it, manifest.homeLayout, map) }
            Log.i(TAG, "restore home layout: inBackup=${manifest.homeLayout != null} folders=${after.folders.size}")
        }.onFailure { CrashLog.record("restore home layout", it) }
    }

    /**
     * 0.2.11 (owner): the restored copies get back their color and pin («سنجاق») from the backup
     * ([LookRestore]); the phone's other copies keep theirs. Presentation only, never fails a restore.
     */
    private fun restoreLook(steps: List<BackupPlanner.Step>) {
        if (steps.isEmpty()) return
        runCatching {
            val targets = steps.map { LookRestore.Target(it.entry.packageName, it.targetSlot, it.entry.color, it.entry.pinSeq) }
            val plan = LookRestore.plan(CloneStyles.pins(), targets)
            for (t in targets) CloneLook.resetFor(t.packageName, t.slot)
            if (plan.colors.isNotEmpty()) CloneStyles.putAll(plan.colors)
            for (t in targets) plan.pins[t.key]?.let { CloneStyles.setPin(t.packageName, t.slot, it) }
            CloneLook.invalidate()
            Log.i(TAG, "restore look: colors=${plan.colors.size} pinned=${targets.count { it.key in plan.pins }}")
        }.onFailure { CrashLog.record("restore look", it) }
    }

    /**
     * REPLACE: the copy's current data goes to restore-safety/<time>/<pkg>@<slot>/<part> (the
     * external part under the external virtual root) and its software keys to
     * keystore/removed/<slot>/<pkg>.restore-<time>; renamed, never deleted, all or nothing.
     */
    private fun moveAside(pkg: String, slot: Int, stamp: String) {
        try {
            RestoreSafety.moveAside(safetyRoots(), pkg, slot, safetyTarget(pkg, slot), stamp, customName = CloneLabels.get(pkg, slot) ?: "")
        } catch (e: IOException) {
            throw IOException("could not move the current data of $pkg@$slot aside: ${e.message}", e)
        }
    }

    // ---- full restore for every copy (0.2.9 final) ----

    /**
     * Copies with full restore on that still keep a key in the phone's hardware keystore (made
     * before the option was on, or one software cannot stand in for: attestation, fingerprint /
     * screen-lock bound). Such a key cannot be backed up, so that app signs in once after a
     * restore. Reads the host's key list only (aliases); never changes or deletes a key.
     */
    fun copiesWithHardwareKeys(clones: List<Clone>): List<Clone> {
        val aliases = runCatching {
            val ks = java.security.KeyStore.getInstance("AndroidKeyStore")
            ks.load(null)
            ks.aliases().toList()
        }.onFailure { Log.w(TAG, "keystore aliases", it) }.getOrDefault(emptyList())
        val keys = aliases.mapNotNull { FullBackupCheck.realKey(KeystoreNamespace.owner(it)) }
        val on = clones.filter { FullRestore.isOn(it.slot, it.packageName) }
        val hit = FullBackupCheck.copiesWithHardwareKeys(keys, on.map { it.packageName to it.slot }) { k ->
            runCatching {
                File(FullRestore.dir(k.slot, k.packageName), SoftKeyStore.FILE).isFile &&
                    FullRestore.store(k.slot, k.packageName).isHiddenReal(k.alias)
            }.getOrDefault(false)
        }.toSet()
        return on.filter { (it.packageName to it.slot) in hit }
    }

    private const val PREFS_MIGRATION = "multiclone_full_restore"
    private const val KEY_DEFAULT_ON = "default_on_v1"

    /**
     * One-time switch to «بازگردانی کامل حساب» for every existing copy (owner decision
     * 2026-12-22): writes "1" into each copy's flag file. Only the flag: no key, hardware or
     * software, is moved, changed or deleted; keys already in hardware keep working.
     */
    fun migrateFullRestoreDefault(context: Context) {
        val p = context.getSharedPreferences(PREFS_MIGRATION, Context.MODE_PRIVATE)
        if (p.getBoolean(KEY_DEFAULT_ON, false)) return
        var failed = 0
        for (c in Engine.listClonesFromDisk(context)) {
            if (FullRestore.isOn(c.slot, c.packageName) && java.io.File(FullRestore.dir(c.slot, c.packageName), top.niunaijun.blackbox.core.softks.FullRestoreFlag.FILE).isFile) continue
            runCatching { FullRestore.setOn(c.slot, c.packageName, true) }
                .onFailure { failed++; CrashLog.record("full restore default ${c.packageName}@${c.slot}", it) }
        }
        if (failed == 0) p.edit().putBoolean(KEY_DEFAULT_ON, true).apply()
        Log.i(TAG, "full restore on for every copy (migration), failed=$failed")
    }

    // ---- «نسخه‌های کنار گذاشته‌شده» (restore-safety) ----

    fun safetyRoots(): RestoreSafety.Roots =
        RestoreSafety.Roots(BEnvironment.getVirtualRoot(), BEnvironment.getExternalVirtualRoot(), FullRestore.root())

    private fun safetyTarget(pkg: String, slot: Int) = RestoreSafety.Target(parts(pkg, slot), FullRestore.dir(slot, pkg))

    /** Everything a REPLACE restore (or an undo) moved aside, newest first. Reads files only. */
    fun listSafety(): List<RestoreSafety.Stamp> = RestoreSafety.list(safetyRoots())

    data class UndoOutcome(val entry: RestoreSafety.Entry, val result: RestoreSafety.UndoResult, val reinstalled: Boolean)

    /**
     * «برگرداندن»: puts [entry] back as the data of its copy. The copy is closed first (and made
     * again in its slot when it was removed since); its current data, i.e. the restored backup,
     * is moved aside under a new stamp, so nothing is lost and this can be undone the same way.
     * All or nothing (RestoreSafety.undo rolls back a failed rename).
     */
    fun undoRestore(context: Context, entry: RestoreSafety.Entry): UndoOutcome {
        // 0.2.48 (audit): not while a restore or backup runs (it renames the same folders a commit or a
        // backup is reading); under the backup/restore lock
        if (SafeRestoreRunner.busy(context)) throw UserMessage(Msg.BUSY_RESTORE)
        return SafeBackupService.exclusive { undoRestoreLocked(context, entry) }
    }

    /**
     * 0.2.48 (audit) «پاک کردن» in «نسخه‌های کنار گذاشته‌شده», after the user confirmed: frees the space of
     * one moved-aside entry (until 0.2.47 it was kept forever with no way to remove it).
     */
    fun discardSafety(context: Context, entry: RestoreSafety.Entry): Long {
        if (SafeRestoreRunner.busy(context)) throw UserMessage(Msg.BUSY_RESTORE)
        return SafeBackupService.exclusive { RestoreSafety.discard(safetyRoots(), entry) }
            .also { Log.i(TAG, "discarded aside ${entry.key} ${entry.stamp}: $it bytes") }
    }

    private fun undoRestoreLocked(context: Context, entry: RestoreSafety.Entry): UndoOutcome {
        val pkg = entry.packageName
        val slot = entry.slot
        if (!phoneHas(context, pkg)) throw UserMessage(Msg.UNDO_APP_MISSING)
        if (entry.parts.any { it.name == BackupArchive.PART_EXT || it.name in BackupArchive.FORMAT4_PARTS } && BEnvironment.getExternalVirtualRoot() == null) {
            throw UserMessage(Msg.UNDO_NO_EXTERNAL)
        }
        var reinstalled = false
        engine {
            runCatching { BlackBoxCore.get().createUser(slot) }
            if (!BlackBoxCore.get().isInstalled(pkg, slot)) {
                val r = BlackBoxCore.get().installPackageAsUser(pkg, slot)
                if (r == null || !r.success) throw UserMessage(Msg.UNDO_INSTALL_FAILED + (r?.msg?.let { " ($it)" } ?: ""))
                CloneLabels.clear(pkg, slot)
                reinstalled = true
            }
            runCatching { BlackBoxCore.get().stopPackage(pkg, slot) }
        }
        val currentName = CloneLabels.get(pkg, slot) ?: ""
        val result = try {
            RestoreSafety.undo(safetyRoots(), entry, safetyTarget(pkg, slot), System.currentTimeMillis(), currentName)
        } catch (f: RestoreSafety.UndoFailed) {
            CrashLog.record("undo restore ${entry.key} ${entry.stamp}", f)
            throw UserMessage(if (f.rolledBack) Msg.UNDO_FAILED_SAFE + "\n" + f.message else Msg.UNDO_FAILED_STUCK + "\n" + f.message)
        }
        entry.customName?.let { CloneLabels.set(pkg, slot, it.ifEmpty { null }) }
        runCatching { engine { Engine.syncGoogleServices(context.applicationContext, slot) } }
        Log.i(TAG, "undo restore ${entry.key} from ${entry.stamp}: back=${result.partsBack} keys=${result.keysBack} current-aside=${result.newStamp} reinstalled=$reinstalled")
        return UndoOutcome(entry, result, reinstalled)
    }

    /**
     * Debug/smoke (restorematch): a fingerprint of the copy's local data (every carried file: path,
     * size, content) and the file count; what a restore must bring back whatever happens to keys.
     */
    fun dataFingerprint(pkg: String, slot: Int): Pair<Long, String> {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        var n = 0L
        fun walk(root: File, rel: String, top: Boolean) {
            if (java.nio.file.Files.isSymbolicLink(root.toPath())) return
            val kids = root.listFiles()?.sortedBy { it.name } ?: return
            for (k in kids) {
                if (java.nio.file.Files.isSymbolicLink(k.toPath())) continue
                if (k.isDirectory) { if (!(top && k.name in BackupArchive.NOT_CARRIED_TOP)) walk(k, "$rel/${k.name}", false) }
                else if (k.isFile) {
                    n++
                    md.update("$rel/${k.name}\u0000${k.length()}\u0000".toByteArray())
                    k.inputStream().use { i -> val b = ByteArray(64 * 1024); while (true) { val r = i.read(b); if (r <= 0) break; md.update(b, 0, r) } }
                }
            }
        }
        for ((part, dir) in parts(pkg, slot)) if (dir.isDirectory) walk(dir, part, true)
        return n to md.digest().joinToString("") { "%02x".format(it) }.take(16)
    }

    // ---- 0.2.47 automatic duplicate clean-up after a restore ----

    /**
     * 0.2.47 (owner 1 Jan 2027: the restore also removes duplicates by itself, no button): after a restore
     * filled copies already on the phone, the other copies of those apps that an EARLIER restore made
     * as duplicates of them ([com.velora.multiclone.core.backup.AutoDedupe]: shared source id, same
     * ANDROID_ID or same name) go to «کلون‌های حذف‌شده» (30 days, restorable; never hard-deleted).
     * A copy the user made, or one that shares nothing with what was restored, is kept.
     * Returns «pkg@slot:why» for each copy removed.
     */
    fun autoDedupe(context: Context, jobId: String, filled: Map<String, Set<Int>>, touched: Map<String, Set<Int>>): List<String> {
        if (filled.values.all { it.isEmpty() }) return emptyList()
        val clones = listClones(context).filter { it.packageName in filled.keys }
        val info = clones.map { c ->
            val o = CloneOrigin.read(c.slot, c.packageName)
            val mark = CloneOrigin.restoreMark(c.slot, c.packageName)
            // the restore mark is the earliest proof a restore made it; origin.txt the 0.2.46+ one
            val at = mark?.first ?: if (o.restoredAt > 0) o.restoredAt else 0L
            val job = mark?.second?.takeIf { it.isNotBlank() } ?: o.job
            // a copy this job restored into counts as this job's (mark stamp «restore-<job>»)
            val mine = job == jobId || job == "restore-$jobId" || o.job == jobId
            c to com.velora.multiclone.core.backup.AutoDedupe.Copy(c.packageName, c.slot, c.customName,
                o.sources.toSet() + listOfNotNull(o.id?.let { "c:$it" }), at,
                if (mine) jobId else job,
                runCatching { CopyIdentity.read(c.slot, c.packageName) }.getOrNull())
        }
        val byKey = info.associate { (c, d) -> "${d.packageName}@${d.slot}" to c }
        val plan = com.velora.multiclone.core.backup.AutoDedupe.plan(jobId, filled, touched, info.map { it.second })
        val out = ArrayList<String>()
        for (r in plan) {
            val c = byKey["${r.copy.packageName}@${r.copy.slot}"] ?: continue
            runCatching {
                engine {
                    runCatching { BlackBoxCore.get().stopPackage(c.packageName, c.slot) }
                    Engine.delete(context.applicationContext, c)
                }
            }.onSuccess {
                out += "${c.packageName}@${c.slot}:${r.why}"
                Log.i(TAG, "auto dedupe: ${c.packageName}@${c.slot} is a duplicate of @${r.duplicateOf} (${r.why}) -> trash")
            }.onFailure { CrashLog.record("auto dedupe ${c.packageName}@${c.slot}", it) }
        }
        return out
    }

    // ---- 0.2.46 «ادغام نسخه‌های تکراری» ----

    /** A pair the screen shows: the copies and whether it is sure («قطعی») or a guess («احتمالی»). */
    data class DupPair(val original: Clone, val duplicate: Clone, val sure: Boolean, val originalAt: Long, val duplicateAt: Long)

    /** Copies restored twice (original + duplicate). Reads files only (plus the copy list). */
    fun findDuplicates(context: Context): List<DupPair> {
        val clones = listClones(context)
        val info = clones.map { c ->
            val o = CloneOrigin.read(c.slot, c.packageName)
            val mark = CloneOrigin.restoreMark(c.slot, c.packageName)
            val at = if (o.restoredAt > 0) o.restoredAt else mark?.first ?: 0L
            val job = if (o.restoredAt > 0) o.job else mark?.second
            c to com.velora.multiclone.core.backup.DuplicateFinder.Copy(c.packageName, c.slot, c.customName,
                o.id?.let { "c:$it" }, o.sources.toSet(), at, job, runCatching { CopyIdentity.read(c.slot, c.packageName) }.getOrNull())
        }
        val byKey = info.associate { (c, d) -> "${d.packageName}@${d.slot}" to c }
        return com.velora.multiclone.core.backup.DuplicateFinder.find(info.map { it.second }).mapNotNull { p ->
            val o = byKey["${p.original.packageName}@${p.original.slot}"] ?: return@mapNotNull null
            val d = byKey["${p.duplicate.packageName}@${p.duplicate.slot}"] ?: return@mapNotNull null
            DupPair(o, d, p.sure, p.original.restoredAt, p.duplicate.restoredAt)
        }
    }

    /**
     * «نگه‌داشتن اطلاعات بازیابی‌شده»: the duplicate's data (the newer restore), keys, recorded chip
     * operations (merged with the original's), identity and accounts go INTO the original copy; the
     * original's own data is moved aside first («نسخه‌های کنار گذاشته‌شده», never deleted); then
     * the duplicate goes into «کلون‌های حذف‌شده» (30 days). The original keeps its place, name and look.
     */
    fun mergeDuplicate(context: Context, original: Clone, duplicate: Clone): String {
        require(original.packageName == duplicate.packageName && original.slot != duplicate.slot) { "not a pair" }
        val pkg = original.packageName
        engine {
            runCatching { BlackBoxCore.get().stopPackage(pkg, original.slot) }
            runCatching { BlackBoxCore.get().stopPackage(pkg, duplicate.slot) }
        }
        val keys = runCatching { FullRestore.exportPlain(duplicate.slot, pkg) }.onFailure { CrashLog.record("merge keys export", it) }.getOrNull()
        val accounts = runCatching { engine { BAccountManager.get().exportAccounts(duplicate.slot, pkg) } }.getOrNull()
        val identity = runCatching { CopyIdentity.read(duplicate.slot, pkg) }.getOrNull()
        val ops = top.niunaijun.blackbox.core.softks.HwOpCache.mergePlain(
            runCatching { top.niunaijun.blackbox.core.softks.HwOpCache.exportPlain(original.slot, pkg) }.getOrNull(),
            runCatching { top.niunaijun.blackbox.core.softks.HwOpCache.exportPlain(duplicate.slot, pkg) }.getOrNull())
        val full = runCatching { FullRestore.isOn(duplicate.slot, pkg) }.getOrDefault(false)
        val oO = CloneOrigin.read(original.slot, pkg)
        val dO = CloneOrigin.read(duplicate.slot, pkg)
        val stamp = RestoreSafety.newStamp(safetyRoots(), System.currentTimeMillis())
        moveAside(pkg, original.slot, stamp)
        val from = parts(pkg, duplicate.slot)
        val to = parts(pkg, original.slot)
        for ((part, dir) in from) { val t = to[part] ?: continue; if (dir.exists()) mergeMove(dir, t) }
        val issues = ArrayList<String>()
        if (keys != null) runCatching { FullRestore.importPlain(original.slot, pkg, keys, "merge-$stamp") }.onFailure { issues += "keys"; CrashLog.record("merge keys", it) }
        if (ops != null) runCatching { top.niunaijun.blackbox.core.softks.HwOpCache.importPlain(original.slot, pkg, ops) }.onFailure { issues += "hwops"; CrashLog.record("merge hwops", it) }
        if (identity != null) runCatching { CopyIdentity.write(original.slot, pkg, identity) }.onFailure { issues += "identity" }
        if (full) runCatching { FullRestore.setOn(original.slot, pkg, true) }
        if (accounts != null && accounts.isNotEmpty()) {
            val n = runCatching { engine { BAccountManager.get().importAccounts(original.slot, pkg, accounts) } }.getOrDefault(-1)
            if (n < 0) issues += "accounts"
        }
        runCatching { FullRestore.markRestored(original.slot, pkg, "merge-$stamp") }
        if (!CloneOrigin.debugLikeOld) CloneOrigin.recordRestore(original.slot, pkg,
            (dO.sources + listOfNotNull(dO.id?.let { "c:$it" })), "merge-$stamp", "merge", keep = oO)
        engine {
            Engine.delete(context.applicationContext, duplicate)
            runCatching { BlackBoxCore.get().stopPackage(pkg, original.slot) }
        }
        val r = "merged ${duplicate.packageName}@${duplicate.slot} into @${original.slot} aside=$stamp ops=${ops != null} issues=${issues.joinToString("+").ifEmpty { "none" }}"
        Log.i(TAG, r)
        return r
    }

    /** «فقط حذف نسخهٔ تکراری»: the duplicate goes into «کلون‌های حذف‌شده» (30 days); the original is untouched. */
    fun deleteDuplicate(context: Context, duplicate: Clone) {
        engine { Engine.delete(context.applicationContext, duplicate) }
        Log.i(TAG, "duplicate ${duplicate.packageName}@${duplicate.slot} deleted (trash)")
    }

    // ---- local file (SAF) ----

    fun exportTo(context: Context, out: OutputStream, spec: BackupCrypto.KeySpec, progress: ProgressListener = NO_PROGRESS): BackupManifest {
        val clones = listClones(context)
        if (clones.isEmpty()) throw UserMessage(Msg.NOTHING_TO_BACK_UP)
        return writeBackup(context, out, spec, BackupManifest.KIND_MANUAL, clones, stopClones = true, progress = progress)
    }

    /** Copies a picked file into our temp folder (SAF streams cannot be read twice reliably). */
    fun importCopy(context: Context, input: InputStream): File {
        val tmp = File(tempDir(context), "import-${System.currentTimeMillis()}$EXT")
        try {
            FileOutputStream(tmp).use { input.copyTo(it, 256 * 1024) }
        } catch (t: Throwable) {
            tmp.delete(); throw t
        }
        return tmp
    }

    /** Removes temporary files left by an interrupted run (our own cache files only). */
    fun cleanTemp(context: Context) {
        File(context.cacheDir, "backup-tmp").listFiles()?.forEach { it.delete() }
    }

    fun suggestedExportName(): String = fileName(System.currentTimeMillis())
}

/** User-facing messages that the service layer throws (Persian, matching strings.xml tone). */
object Msg {
    const val PASSPHRASE_NEEDED = "برای این پشتیبان رمز اضافه لازم است."
    const val PASSPHRASE_WRONG = "رمز اضافه درست نبود."
    const val NO_SPACE = "فضای خالی گوشی برای ساخت یا دریافت پشتیبان کافی نیست."
    const val NOTHING_TO_BACK_UP = "هنوز نسخه‌ای برای پشتیبان‌گیری نیست."
    const val NEWER_FORMAT = "این پشتیبان با نسخه‌ی جدیدتر همزاد ساخته شده؛ اول برنامه را به‌روز کنید."
    const val WRONG_KEY = "این پشتیبان با حساب یا رمز دیگری ساخته شده و باز نشد."
    const val DAMAGED = "فایل پشتیبان خراب یا ناقص است."
    const val NEEDS_SETUP = "پشتیبان خودکار منتظر شماست: یک بار «پشتیبان‌گیری کامل» را بزنید تا کلید امن پشتیبان‌ها ساخته شود."
    const val NEEDS_CODE = "برای باز کردن پشتیبان‌های این حساب روی این گوشی، کد بازیابی لازم است."
    const val CODE_WRONG = "کد بازیابی درست نبود. کد ۲۴ نویسه‌ای را همان‌طور که ذخیره کرده‌اید وارد کنید."
    const val CODE_NOT_SAVED = "بدون ذخیره‌ی کد بازیابی، پشتیبان ساخته نشد. دوباره امتحان کنید و کد را جایی امن نگه دارید."
    const val KEYS_NOT_ON_PHONE = "کلید پشتیبان‌های این حساب روی این گوشی نیست. اگر گوشی را با «بازگردانی گوگل» راه نینداخته‌اید و کد بازیابی هم نساخته‌اید، این پشتیبان‌ها باز نمی‌شوند."
    const val UNDO_APP_MISSING = "برنامه‌ی این نسخه روی گوشی نصب نیست؛ اول آن را از فروشگاه نصب کنید."
    const val UNDO_NO_EXTERNAL = "حافظه‌ی Android/data همزاد در دسترس نیست؛ برگرداندن انجام نشد و چیزی جابه‌جا نشد."
    const val BUSY_RESTORE = "یک بازیابی یا پشتیبان‌گیری در حال انجام است؛ بعد از تمام شدنش دوباره بزنید."
    const val UNDO_INSTALL_FAILED = "ساخت دوباره‌ی نسخه انجام نشد"
    const val UNDO_FAILED_SAFE = "برگرداندن انجام نشد. همه‌چیز سر جای قبلی‌اش ماند و چیزی پاک نشد."
    const val UNDO_FAILED_STUCK = "برگرداندن نیمه‌کاره ماند و بعضی پوشه‌ها برنگشتند. چیزی پاک نشده؛ جای فعلی آن‌ها:"
}
