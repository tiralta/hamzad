package com.velora.multiclone

import top.niunaijun.blackbox.core.CloneStyles
import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.velora.multiclone.backup.BackupService
import com.velora.multiclone.backup.SafeBackupService
import com.velora.multiclone.backup.SafeBackupWorker
import com.velora.multiclone.backup.SafePrefs
import com.velora.multiclone.backup.SafeRestoreOffer
import com.velora.multiclone.backup.SafeRestoreRunner
import com.velora.multiclone.core.backup.RestoreJob
import com.velora.multiclone.core.backup.BackupManifest
import com.velora.multiclone.core.backup.PasswordKey
import com.velora.multiclone.core.backup.SafeBackup
import java.io.File

/**
 * Debug builds only (0.2.22 «پشتیبان رمزدار» smoke, .github/offdevice.sh). The same code as the
 * settings screen (SafeBackupService), with a plain directory (--es dir, e.g.
 * /sdcard/Documents/HamzadSmoke) instead of the folder picked with the system picker. Tag MCSMOKE,
 * one line per step: "SAFESMOKE step=<step> ...".
 *   --es step setup   --es password P [--es hint H] : sets the backup password (key only) + dir
 *   --es step backup                                : «پشتیبان‌گیری الان»
 *   --es step list                                  : backups found in the dir
 *   --es step inspect --es password P               : opens the newest, prints its manifest entries
 *   --es step probe                                 : first-run check (found / offer)
 *   --es step restore --es password P [--es only pkg@slot] : «بازیابی از پشتیبان» of the newest
 *                                                     (0.2.38: through SafeRestoreRunner, waits for the end)
 *   --es step restorebg --es password P             : same, returns as soon as it started (background)
 *   --es step jobstate                              : the background restore's state (copies, phase, worker)
 *   --es step jobdismiss                            : forgets a finished restore
 *   --es step auto                                  : runs SafeBackupWorker now (WorkManager, no
 *                                                     delay) with the key remembered on this phone
 *   --es step state                                 : password set? live copies of <pkg>
 */
class SafeBackupSmokeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val step = intent.getStringExtra("step") ?: "state"
        val pkg = intent.getStringExtra("pkg") ?: "com.velora.mcsmoke"
        val app = applicationContext
        intent.getStringExtra("dir")?.let { SafePrefs.setTestDir(app, it) }
        val activity = this
        Thread({
            val line = runCatching {
                when (step) {
                    "setup" -> {
                        val pw = intent.getStringExtra("password")!!.toCharArray()
                        val hint = intent.getStringExtra("hint")
                        SafePrefs.setDerived(app, PasswordKey.derive(pw), hint)
                        SafeBackupWorker.sync(app)
                        "hasPassword=${SafePrefs.hasPassword(app)} ready=${SafeBackupWorker.ready(app)}"
                    }
                    "backup" -> {
                        // 0.2.46 restorematch: --ez legacyids true = a backup without copy ids (like the old app's)
                        BackupService.debugNoCloneIds = intent.getBooleanExtra("legacyids", false)
                        val o = try { SafeBackupService.backupNow(app, BackupManifest.KIND_MANUAL) } finally { BackupService.debugNoCloneIds = false }
                        "copies=${o.manifest.clones.size} written=${o.sync.written.joinToString(",")} errors=${o.placeErrors.keys.joinToString(",")} " +
                            "hw=${o.manifest.clones.joinToString(",", "[", "]") { "${it.key}:${it.hardwareKeys}:${it.hardwareKeyReasons.joinToString("|").replace(' ', '_')}" }} " +
                            "accounts=${o.manifest.clones.count { it.accounts }} files=${files(app)} " +
                            "services=${o.manifest.services.joinToString(",", "[", "]") { "${it.key}:acct=${it.accounts}:id=${it.identity}" }} format=${o.manifest.formatVersion}" +
                            " ids=${o.manifest.clones.joinToString(",", "[", "]") { "${it.key}:${it.cloneId ?: "-"}:hwops=${it.hwOps}" }} file=${SafeBackup.fileName(o.manifest.createdAt, com.velora.multiclone.backup.BackupPrefs.installId(app))}" +
                            " fp=${o.manifest.clones.filter { it.packageName == pkg }.joinToString(",", "[", "]") { e -> BackupService.dataFingerprint(e.packageName, e.slot).let { "${e.slot}:${it.first}:${it.second}" } }}"
                    }
                    // 0.2.44: Hamzad's own «کلید پشتیبان» (generated), as the settings screen does it
                    "genkey" -> {
                        val key = com.velora.multiclone.core.backup.BackupKey.generate()
                        val norm = com.velora.multiclone.core.backup.BackupKey.normalize(key.toCharArray())!!.toCharArray()
                        SafePrefs.setDerived(app, PasswordKey.derive(norm, params = com.velora.multiclone.core.backup.BackupKey.PARAMS), null)
                        SafeBackupWorker.sync(app)
                        val q = java.util.concurrent.ArrayBlockingQueue<String>(1)
                        activity.runOnUiThread {
                            q.offer(runCatching {
                                com.velora.multiclone.backup.SensitiveClip.copy(app, key)
                                val cm = app.getSystemService(android.content.ClipboardManager::class.java)
                                val clip = cm.primaryClip
                                val same = clip?.getItemAt(0)?.text?.toString() == key
                                val sens = clip?.description?.extras?.let { it.getBoolean("android.content.extra.IS_SENSITIVE", false) } ?: false
                                "clip=${if (same) "ok" else "no"} sensitive=$sens"
                            }.getOrElse { "clip=ERR:${it.javaClass.simpleName}" })
                        }
                        val clip = q.poll(10, java.util.concurrent.TimeUnit.SECONDS) ?: "clip=timeout"
                        "key=$key $clip bits=${com.velora.multiclone.core.backup.BackupKey.BITS.toInt()} confirmLast=${com.velora.multiclone.core.backup.BackupKey.confirms(key, com.velora.multiclone.core.backup.BackupKey.lastGroup(key).lowercase().toCharArray())} ready=${SafeBackupWorker.ready(app)}"
                    }
                    // 0.2.44: no test folder: backups go to Documents/Hamzad by themselves (MediaStore)
                    "autoplace" -> {
                        SafePrefs.setTestDir(app, null)
                        val p = SafeBackupService.folderPlace(app)
                        "place=${p?.javaClass?.simpleName} folderExists=${com.velora.multiclone.backup.AutoFolderPlace.folderExists()} ready=${SafeBackupWorker.ready(app)}"
                    }
                    // 0.2.44: the last restore's summary and each copy's key state (one line)
                    "keystate" -> {
                        "risks=" + com.velora.multiclone.backup.RestoreSummary.loginRisks(app).joinToString(",") { "${it.first}:${it.second.joinToString("+")}" } +
                            " state=" + com.velora.multiclone.backup.RestoreSummary.reportText(app).replace('\n', '|').replace(' ', '_').take(3000)
                    }
                    "list" -> {
                        val (all, errors) = SafeBackupService.list(app)
                        "found=${all.size} errors=${errors.keys.joinToString(",")} names=${all.joinToString(",") { it.name }}"
                    }
                    "inspect" -> {
                        val s = SafeBackupService.list(app).first.first()
                        val f = SafeBackupService.fetch(app, s)
                        val hint = SafeBackupService.hintOf(f)
                        val o = SafeBackupService.open(f, intent.getStringExtra("password")!!.toCharArray())
                        val out = "hint=${hint?.replace(' ', '_')} entries=" + o.manifest.clones.joinToString(",", "[", "]") {
                            "${it.key}:acct=${it.accounts}:types=${it.accountTypes.joinToString("+")}:id=${it.identity}:soft=${it.softKeys}:hw=${it.hardwareKeys}:hwops=${it.hwOps}:files=${it.files}:bytes=${it.bytes}"
                        } + " services=" + o.manifest.services.joinToString(",", "[", "]") {
                            "${it.key}:acct=${it.accounts}:types=${it.accountTypes.joinToString("+")}:id=${it.identity}:files=${it.files}"
                        } + " format=${o.manifest.formatVersion} app=${o.manifest.appVersionName}(${o.manifest.appVersionCode})"
                        o.discard()
                        out
                    }
                    "probe" -> {
                        val hasCopies = BackupService.listClones(app).isNotEmpty()
                        val found = SafeRestoreOffer.probe(activity)
                        "found=$found hasCopies=$hasCopies offer=${SafeBackup.offerRestore(found, hasCopies, SafePrefs.hasPassword(app), false)}"
                    }
                    "restore", "restorebg" -> {
                        // 0.2.38: the same path as the screen: draft, start, background runner
                        SafeRestoreRunner.job(app)?.let { if (it.phase != RestoreJob.Phase.RUNNING) SafeRestoreRunner.dismiss(app) }
                        // 0.2.46 restorematch: --es file <name in dir> = that file (a kept copy: the automatic backup
                        // writes newer backups and prunes older ones)
                        val pinned = intent.getStringExtra("file")
                        val f = if (pinned != null) File(app.cacheDir, "pinned-${System.currentTimeMillis()}.hmzb").also { File(SafePrefs.testDir(app)!!, pinned).copyTo(it, overwrite = true) }
                            else SafeBackupService.fetch(app, SafeBackupService.list(app).first.first())
                        val pw = intent.getStringExtra("password")!!.toCharArray()
                        val (opened, derived) = try {
                            SafeBackupService.openForJob(f, pw)
                        } catch (e: SafeBackupService.WrongPassword) {
                            f.delete()
                            return@runCatching "wrong=true restored=0 live=${live(pkg)} hasPassword=${SafePrefs.hasPassword(app)}"
                        }
                        // 0.2.46 restorematch: --ez like045 true = no copy ids written (0.2.45 restores);
                        // --ez failkeys true = every software-key import fails (the data must still come back)
                        com.velora.multiclone.backup.CloneOrigin.debugLikeOld = intent.getBooleanExtra("like045", false)
                        BackupService.debugFailKeyImport = intent.getBooleanExtra("failkeys", false)
                        // 0.2.48 restorematch F: --ez failcommit true = every «جایگزینی» commit fails after the files went in
                        BackupService.debugFailCommit = intent.getBooleanExtra("failcommit", false)
                        BackupService.lastKeyIssues.clear()
                        val job = SafeRestoreRunner.createDraft(app, f, opened.manifest, derived)
                        val only = intent.getStringExtra("only")
                        if (only != null) for (i in job.items) SafeRestoreRunner.select(app, i.key, i.key == only)
                        // 0.2.46: the dialog's choice for copies already on the phone. new (default here: what the
                        // older smoke cases F/H/Z/D expect, = 0.2.45) | replace | skip | default (the app's default)
                        val matchedBefore = job.items.filter { it.matched }.joinToString(",", "[", "]") { "${it.key}>${it.matchSlot}:${it.matchHow?.replace('+', '_')}" }
                        when (intent.getStringExtra("onmatch") ?: "new") {
                            "new" -> for (i in job.items) if (i.matched) SafeRestoreRunner.setReplace(app, i.key, false)
                            "replace" -> for (i in job.items) if (i.matched) SafeRestoreRunner.setReplace(app, i.key, true)
                            "skip" -> for (i in job.items) if (i.matched) SafeRestoreRunner.select(app, i.key, false)
                            else -> Unit
                        }
                        if (intent.getBooleanExtra("draftonly", false)) return@runCatching "wrong=false draft=true matched=$matchedBefore total=${job.items.size}"
                        val missing = job.items.count { it.appMissing && it.error != "no_slot" }
                        val noSlot = job.items.count { it.error == "no_slot" && (only == null || it.key == only) }
                        SafeRestoreRunner.debugSlowMs = intent.getLongExtra("slow", 0L)
                        val started = SafeRestoreRunner.start(app)
                        if (step == "restorebg") return@runCatching "wrong=false started=$started total=${job.totalCopies} bytes=${job.totalBytes}"
                        for (i in 0 until 900) {
                            if (SafeRestoreRunner.job(app)?.phase == RestoreJob.Phase.FINISHED || !started) break
                            Thread.sleep(1000)
                        }
                        val j = SafeRestoreRunner.job(app)!!
                        com.velora.multiclone.backup.CloneOrigin.debugLikeOld = false
                        BackupService.debugFailKeyImport = false
                        BackupService.debugFailCommit = false
                        val line = "wrong=false restored=${j.doneCopies} matched=$matchedBefore replaced=${j.items.filter { it.state == RestoreJob.State.DONE && it.replace }.joinToString(",", "[", "]") { "${it.key}>${it.targetSlot}" }}" +
                            " keyIssues=${BackupService.lastKeyIssues.entries.joinToString(",", "[", "]") { "${it.key}:${it.value}" }}" +
                            " slots=${j.items.filter { it.state == RestoreJob.State.DONE }.joinToString(",") { "${it.key}>${it.targetSlot}" }}" +
                            " failed=${j.count(RestoreJob.State.FAILED)} missing=$missing noSlot=$noSlot phase=${j.phase} live=${live(pkg)} hasPassword=${SafePrefs.hasPassword(app)} google=[${BackupService.googleSummary(j.id)}]" +
                            " dups=${(j.dupsRemoved ?: emptyList()).joinToString(",", "[", "]")}" +
                            " errors=${j.items.mapNotNull { it.error?.replace(' ', '_')?.take(40) }.distinct().joinToString(",", "[", "]")}"
                        SafeRestoreRunner.dismiss(app)
                        line
                    }
                    // 0.2.39 (offdevice D): «بازیابی از Google Drive» job path with a local stand-in for Drive
                    // (LocalDriveApi, ranged + slow): head download + password, then the download inside the job
                    "driverestore", "driverestorebg" -> {
                        SafeRestoreRunner.job(app)?.let { if (it.phase != RestoreJob.Phase.RUNNING) SafeRestoreRunner.dismiss(app) }
                        val s = SafeBackupService.list(app).first.first()
                        val file = File(SafePrefs.testDir(app)!!, s.id)
                        val b = com.velora.multiclone.core.backup.DriveRestore.Backup(file.absolutePath, file.name, file.length(), s.createdAt,
                            com.velora.multiclone.core.backup.DriveRestore.Kind.SAFE, null, null)
                        SafeRestoreRunner.debugDriveRate = intent.getLongExtra("throttle", 512L * 1024)
                        val pw = intent.getStringExtra("password")!!.toCharArray()
                        val job = try {
                            SafeRestoreRunner.createDriveDraft(app, com.velora.multiclone.backup.LocalDriveApi(SafeRestoreRunner.debugDriveRate),
                                SafeRestoreRunner.DEBUG_DRIVE_ACCOUNT, b, pw, null)
                        } catch (e: SafeBackupService.WrongPassword) {
                            return@runCatching "wrong=true restored=0 live=${live(pkg)} hasPassword=${SafePrefs.hasPassword(app)} head=${SafeRestoreRunner.backupFile(app).length()}"
                        }
                        val head = SafeRestoreRunner.backupFile(app).length()
                        // 0.2.46: copies already on the phone: as in "restore" (default here: new copies, as offdevice D expects)
                        when (intent.getStringExtra("onmatch") ?: "new") {
                            "new" -> for (i in job.items) if (i.matched) SafeRestoreRunner.setReplace(app, i.key, false)
                            "replace" -> for (i in job.items) if (i.matched) SafeRestoreRunner.setReplace(app, i.key, true)
                            "skip" -> for (i in job.items) if (i.matched) SafeRestoreRunner.select(app, i.key, false)
                            else -> Unit
                        }
                        SafeRestoreRunner.debugSlowMs = intent.getLongExtra("slow", 0L)
                        val started = SafeRestoreRunner.start(app)
                        if (step == "driverestorebg") return@runCatching "wrong=false started=$started total=${job.totalCopies} size=${b.size} head=$head drive=${job.fromDrive}"
                        for (i in 0 until 900) {
                            if (SafeRestoreRunner.job(app)?.phase == RestoreJob.Phase.FINISHED || !started) break
                            Thread.sleep(1000)
                        }
                        val j = SafeRestoreRunner.job(app)!!
                        val line = "wrong=false restored=${j.doneCopies} failed=${j.count(RestoreJob.State.FAILED)} phase=${j.phase} size=${b.size} head=$head live=${live(pkg)}"
                        SafeRestoreRunner.dismiss(app)
                        line
                    }
                    "jobstate" -> {
                        val j = SafeRestoreRunner.job(app)
                        if (j == null) "phase=NONE live=${live(pkg)}" else
                        "phase=${j.phase} done=${j.doneCopies} total=${j.totalCopies} queued=${j.count(RestoreJob.State.QUEUED)} running=${j.count(RestoreJob.State.RUNNING)}" +
                            " committing=${j.count(RestoreJob.State.COMMITTING)} failed=${j.count(RestoreJob.State.FAILED)} cancelled=${j.count(RestoreJob.State.CANCELLED)}" +
                            " permille=${j.permille} slots=${j.items.filter { it.state == RestoreJob.State.DONE }.joinToString(",") { "${it.key}>${it.targetSlot}" }}" +
                            " worker=${SafeRestoreRunner.workerAlive()} live=${live(pkg)} drive=${j.fromDrive} file=${SafeRestoreRunner.backupFile(app).length()}/${j.driveSize}" +
                            " replaced=${j.items.filter { it.state == RestoreJob.State.DONE && it.replace }.joinToString(",", "[", "]") { "${it.key}>${it.targetSlot}" }}" +
                            " matched=${j.items.filter { it.matched }.joinToString(",", "[", "]") { "${it.key}>${it.matchSlot}:${it.matchHow?.replace('+', '_')}" }}" +
                            " dups=${(j.dupsRemoved ?: emptyList()).joinToString(",", "[", "]")}"
                    }
                    // 0.2.47 restorematch: the copy's Android/media and Android/obb folders (carried since 0.2.44; 0.2.46
                    // fixed moving them aside on the external root). mediawrite puts a file with --es tag in both;
                    // mediastate reports both files, whether the newest kept-aside entry of <pkg>@slot holds them,
                    // and with --ez undo true puts that entry back first (like «برگرداندن»).
                    "mediawrite" -> {
                        val slot = intent.getIntExtra("slot", 0); val tag = intent.getStringExtra("tag") ?: "x"
                        val dirs = mediaDirs(pkg, slot)
                        for (d in dirs) { d.mkdirs(); File(d, "hz-aside.txt").writeText(tag) }
                        "slot=$slot wrote=" + dirs.joinToString(",", "[", "]") { "${it.name}:${File(it, "hz-aside.txt").isFile}" }
                    }
                    "mediastate" -> {
                        val slot = intent.getIntExtra("slot", 0)
                        val entry = BackupService.listSafety().flatMap { it.entries }.firstOrNull { it.packageName == pkg && it.slot == slot }
                        var undo = "-"
                        if (intent.getBooleanExtra("undo", false)) undo = if (entry == null) "none" else runCatching {
                            BackupService.undoRestore(app, entry).result.toString().take(40).replace(' ', '_')
                        }.getOrElse { "fail:" + (it.message ?: it.javaClass.simpleName).replace(' ', '_').take(120) }
                        val now = mediaDirs(pkg, slot).map { File(it, "hz-aside.txt").let { f -> if (f.isFile) f.readText() else "-" } }
                        val aside = entry?.parts?.filter { it.name == com.velora.multiclone.core.backup.BackupArchive.PART_MEDIA || it.name == com.velora.multiclone.core.backup.BackupArchive.PART_OBB }
                            ?.joinToString(",", "[", "]") { p -> "${p.name}:" + (File(p.dir, "hz-aside.txt").takeIf { it.isFile }?.readText() ?: "-") } ?: "[]"
                        "slot=$slot media=${now.getOrNull(0)} obb=${now.getOrNull(1)} aside=$aside stamp=${entry?.stamp ?: "-"} undo=$undo live=${live(pkg)}"
                    }
                    // 0.2.47 restorematch: --ei slot N --es name X (empty = no name) renames a copy like «تغییر نام»
                    "rename" -> {
                        val slot = intent.getIntExtra("slot", 0)
                        val n = intent.getStringExtra("name")?.takeIf { it.isNotBlank() }
                        if (n == null) top.niunaijun.blackbox.core.CloneLabels.clear(pkg, slot) else top.niunaijun.blackbox.core.CloneLabels.set(pkg, slot, n)
                        "slot=$slot name=${BackupService.listClones(app).firstOrNull { it.packageName == pkg && it.slot == slot }?.customName?.replace(' ', '_') ?: "-"} live=${live(pkg)}"
                    }
                    // ---- 0.2.46 restorematch ----
                    "fp" -> BackupService.listClones(app).filter { it.packageName == pkg }.sortedBy { it.slot }
                        .joinToString(",", "fp=[", "]") { c -> BackupService.dataFingerprint(pkg, c.slot).let { "${c.slot}:${it.first}:${it.second}" } } + " live=${live(pkg)}"
                    // a recorded chip operation (stand-in for «ضبط کلید»): tag -> "out-<tag>"
                    "hwrec" -> {
                        val slot = intent.getIntExtra("slot", 0); val tag = intent.getStringExtra("tag")!!
                        val r = top.niunaijun.blackbox.core.softks.HwOpCache.toRecord("hzsmoke", top.niunaijun.blackbox.core.softks.Km.PURPOSE_DECRYPT,
                            emptyList(), null, null, tag.toByteArray(), null, "out-$tag".toByteArray(), System.currentTimeMillis())
                        top.niunaijun.blackbox.core.softks.HwOpCache.record(slot, pkg, null, r)
                        "slot=$slot count=${top.niunaijun.blackbox.core.softks.HwOpCache.count(slot, pkg)}"
                    }
                    "hwstate" -> {
                        val slot = intent.getIntExtra("slot", 0)
                        val st = top.niunaijun.blackbox.core.softks.HwOpCache.load(slot, pkg)
                        val c = top.niunaijun.blackbox.core.softks.HwOpCache.canon(emptyList())
                        "slot=$slot count=${st?.count() ?: 0} tags=" + (intent.getStringExtra("tags") ?: "").split(',').filter { it.isNotBlank() }.joinToString(",", "[", "]") { t ->
                            val hit = top.niunaijun.blackbox.core.softks.HwOpCache.lookup(st, "hzsmoke", top.niunaijun.blackbox.core.softks.Km.PURPOSE_DECRYPT, c, ByteArray(0), t.toByteArray(), null)
                            "$t:" + (if (hit != null && String(hit) == "out-$t") "ok" else "miss")
                        }
                    }
                    "origin" -> {
                        val slot = intent.getIntExtra("slot", 0)
                        val o = com.velora.multiclone.backup.CloneOrigin.read(slot, pkg)
                        "slot=$slot id=${o.id ?: "-"} src=${o.sources.size} how=${o.how ?: "-"} mark=${com.velora.multiclone.backup.CloneOrigin.restoreMark(slot, pkg)?.second ?: "-"}"
                    }
                    "dups" -> "pairs=" + BackupService.findDuplicates(app).filter { it.original.packageName == pkg }
                        .joinToString(",", "[", "]") { "${it.original.slot}>${it.duplicate.slot}:${if (it.sure) "sure" else "guess"}" } + " live=${live(pkg)}"
                    "merge" -> {
                        val all = BackupService.listClones(app)
                        val o = all.first { it.packageName == pkg && it.slot == intent.getIntExtra("orig", -1) }
                        val d = all.first { it.packageName == pkg && it.slot == intent.getIntExtra("dup", -1) }
                        val r = if (intent.getStringExtra("action") == "delete") { BackupService.deleteDuplicate(app, d); "deleted" } else BackupService.mergeDuplicate(app, o, d)
                        "result=${r.replace(' ', '_')} live=${live(pkg)}"
                    }
                    "opendups" -> { startActivity(android.content.Intent(app, DuplicatesActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); "opened=true" }
                    "openrestore" -> { startActivity(android.content.Intent(app, com.velora.multiclone.backup.SafeRestoreActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); "opened=true" }
                    "jobdismiss" -> { SafeRestoreRunner.dismiss(app); "phase=${SafeRestoreRunner.job(app)?.phase ?: "NONE"}" }
                    // 0.2.41 (owner: restored copies in the old layout): a test arrangement of <pkg>'s copies:
                    // grid order --es order "1,0" (slots), copy --es pin <slot> pinned, the app starred,
                    // copy --es folder <slot> in a folder named «HZ». "lookstate" prints it back.
                    "look" -> {
                        val order = intent.getStringExtra("order")!!.split(',').map { "$pkg@${it.trim()}" }
                        val folderSlot = intent.getStringExtra("folder")?.toIntOrNull()
                        val pinSlot = intent.getStringExtra("pin")?.toIntOrNull()
                        com.velora.multiclone.HomeLayoutStore.update(app) {
                            val folderKey = folderSlot?.let { "$pkg@$it" }
                            val top = order.filter { it != folderKey }.toMutableList()
                            val folders = ArrayList<com.velora.multiclone.core.HomeFolder>()
                            if (folderKey != null) { folders += com.velora.multiclone.core.HomeFolder("f1", "HZ", listOf(folderKey)); top += com.velora.multiclone.core.HomeLayouts.folderRef("f1") }
                            com.velora.multiclone.core.HomeLayout(top, folders)
                        }
                        CloneStyles.pins().keys.filter { it.startsWith("$pkg@") }.forEach { k ->
                            CloneStyles.setPin(pkg, k.substringAfter('@').toInt(), null)
                        }
                        pinSlot?.let { CloneStyles.setPin(pkg, it, 1L) }
                        if (!FavoriteStore.isFavorite(pkg, app)) FavoriteStore.toggle(app, pkg)
                        lookState(pkg)
                    }
                    "lookstate" -> lookState(pkg)
                    "auto" -> {
                        val before = SafePrefs.lastBackupAt(app)
                        val req = androidx.work.OneTimeWorkRequestBuilder<SafeBackupWorker>().build()
                        val wm = androidx.work.WorkManager.getInstance(app)
                        wm.enqueue(req)
                        var info: androidx.work.WorkInfo? = null
                        for (i in 0 until 90) {
                            info = wm.getWorkInfoById(req.id).get()
                            if (info != null && info.state.isFinished) break
                            Thread.sleep(1000)
                        }
                        "work=${info?.state} newBackup=${SafePrefs.lastBackupAt(app) > before} error=${SafePrefs.lastError(app)?.replace(' ', '_')} " +
                            "hasPassword=${SafePrefs.hasPassword(app)} ready=${SafeBackupWorker.ready(app)} files=${files(app)}"
                    }
                    else -> "hasPassword=${SafePrefs.hasPassword(app)} ready=${SafeBackupWorker.ready(app)} live=${live(pkg)} files=${files(app)}"
                }
            }.getOrElse { e -> "error=${e.javaClass.simpleName}:${e.message?.replace(' ', '_')?.take(300)}" }
            Log.i(TAG, "SAFESMOKE step=$step $line")
            runOnUiThread { finish() }
        }, "hamzad-safe-smoke").start()
    }

    private fun lookState(pkg: String): String {
        val l = com.velora.multiclone.core.HomeLayouts.normalize(com.velora.multiclone.HomeLayoutStore.get(applicationContext))
        val top = l.top.joinToString(",") { e -> com.velora.multiclone.core.HomeLayouts.folderIdOf(e)?.let { id -> "folder:" + (l.folder(id)?.name ?: "?") } ?: e }
        val folders = l.folders.joinToString(";") { it.name + "=" + it.members.joinToString("+") }
        val pins = CloneStyles.pins().filterKeys { it.startsWith("$pkg@") }.entries.sortedBy { it.value }.joinToString(",") { it.key }
        return "top=[$top] folders=[$folders] pins=[$pins] favorite=${FavoriteStore.isFavorite(pkg, applicationContext)}"
    }

    private fun mediaDirs(pkg: String, slot: Int): List<File> = listOf(
        File(top.niunaijun.blackbox.core.env.BEnvironment.getExternalUserDir(slot), "Android/media/$pkg"),
        top.niunaijun.blackbox.core.env.BEnvironment.getExternalObbDir(pkg, slot))

    private fun live(pkg: String) = runCatching {
        BackupService.listClones(applicationContext).filter { it.packageName == pkg }.map { it.slot }.sorted().toString().replace(" ", "")
    }.getOrDefault("ERR")

    private fun files(app: android.content.Context) =
        SafePrefs.testDir(app)?.let { File(it).list()?.filter { n -> n.startsWith(SafeBackup.FILE_PREFIX) }?.size } ?: -1

    private companion object { const val TAG = "MCSMOKE" }
}
