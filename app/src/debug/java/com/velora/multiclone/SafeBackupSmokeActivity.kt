package com.velora.multiclone

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.velora.multiclone.backup.BackupService
import com.velora.multiclone.backup.SafeBackupService
import com.velora.multiclone.backup.SafeBackupWorker
import com.velora.multiclone.backup.SafePrefs
import com.velora.multiclone.backup.SafeRestoreOffer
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
 *   --es step auto                                  : runs SafeBackupWorker now (WorkManager, no
 *                                                     delay) with the key remembered on this phone
 *   --es step state                                 : password set? live copies of <pkg>
 * bridge 0.2.36d (keys in the phone's chip, .github/bridge-rekey.sh):
 *   --es step mklegacy --es alias A                 : a pre-0.2.9-style shared key A (AES-256/GCM, no
 *                                                     namespace) made by Hamzad's own process
 *   --es step hwkeys                                : per copy of <pkg>: own chip keys, shared keys used,
 *                                                     recorded operations, capture on; the phone's aliases
 *   --es step capture --ei slot N --ez on B         : «ضبط کلید» on/off for <pkg>@N (KeyMove.setCapture)
 *   --es step rekey --ei slot N                     : «ساخت دوباره‌ی کلیدهای ورود» for <pkg>@N (KeyMove.rekey)
 * bridge 0.2.36e (automatic «ضبط کلید», .github/bridge-auto.sh):
 *   --es step press                                 : opens «پشتیبان‌گیری و بازیابی» and runs the
 *                                                     «پشتیبان‌گیری الان» handler (no toggles before)
 *   --es step autocap [--es action continue|skip|cancel|open] : the run's state; an action is what the
 *                                                     screen's «ادامه» / «رد کردن این نسخه» / «لغو» /
 *                                                     «باز کردن نسخه» do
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
                        val o = SafeBackupService.backupNow(app, BackupManifest.KIND_MANUAL)
                        "copies=${o.manifest.clones.size} written=${o.sync.written.joinToString(",")} errors=${o.placeErrors.keys.joinToString(",")} " +
                            "accounts=${o.manifest.clones.count { it.accounts }} files=${files(app)}"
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
                            "${it.key}:acct=${it.accounts}:types=${it.accountTypes.joinToString("+")}:hw=${it.hardwareKeys}:hwops=${it.hwOps}:why=${it.hardwareKeyReasons.joinToString("+").replace(' ', '_')}"
                        }
                        o.discard()
                        out
                    }
                    "probe" -> {
                        val hasCopies = BackupService.listClones(app).isNotEmpty()
                        val found = SafeRestoreOffer.probe(activity)
                        "found=$found hasCopies=$hasCopies offer=${SafeBackup.offerRestore(found, hasCopies, SafePrefs.hasPassword(app), false)}"
                    }
                    "restore" -> {
                        val s = SafeBackupService.list(app).first.first()
                        val f = SafeBackupService.fetch(app, s)
                        val pw = intent.getStringExtra("password")!!.toCharArray()
                        val opened = try {
                            SafeBackupService.open(f, pw)
                        } catch (e: SafeBackupService.WrongPassword) {
                            f.delete()
                            return@runCatching "wrong=true restored=0 live=${live(pkg)} hasPassword=${SafePrefs.hasPassword(app)}"
                        }
                        val only = intent.getStringExtra("only")
                        val chosen = opened.manifest.clones.map { it.key }.filter { only == null || it == only }.toSet()
                        val r = try { SafeBackupService.restore(app, opened, chosen, pw) } finally { opened.discard() }
                        "wrong=false restored=${r.restored.size} slots=${r.slots.entries.joinToString(",") { "${it.key}>${it.value}" }}" +
                            " failed=${r.failed.size} missing=${r.missingApps.size} noSlot=${r.noSlot.size} live=${live(pkg)} hasPassword=${SafePrefs.hasPassword(app)}"
                    }
                    "mklegacy" -> {
                        val alias = intent.getStringExtra("alias")!!
                        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                        if (!ks.containsAlias(alias)) {
                            val g = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                            g.init(android.security.keystore.KeyGenParameterSpec.Builder(alias,
                                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                                .setKeySize(256).build())
                            g.generateKey()
                        }
                        "alias=$alias exists=${ks.apply { load(null) }.containsAlias(alias)}"
                    }
                    "hwkeys" -> {
                        val clones = BackupService.listClones(app).filter { it.packageName == pkg }.sortedBy { it.slot }
                        val st = com.velora.multiclone.backup.KeyMove.status(clones)
                        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                        val aliases = ks.aliases().toList().sorted()
                        "copies=" + st.joinToString(",", "[", "]") {
                            "${it.clone.slot}:own=${it.own}:legacy=${it.legacy.joinToString("+").ifEmpty { "-" }}:maybe=${it.maybeLegacy}:recorded=${it.recorded}:capturing=${it.capturing}:chip=${it.hasChipKeys}"
                        } + " aliases=" + aliases.joinToString(",").replace(' ', '_')
                    }
                    "capture" -> {
                        val slot = intent.getIntExtra("slot", 0)
                        val on = intent.getBooleanExtra("on", true)
                        val c = BackupService.listClones(app).first { it.packageName == pkg && it.slot == slot }
                        com.velora.multiclone.backup.KeyMove.setCapture(c, on)
                        "slot=$slot capturing=${top.niunaijun.blackbox.core.softks.HwOpCache.captureOn(slot, pkg)}"
                    }
                    "rekey" -> {
                        val slot = intent.getIntExtra("slot", 0)
                        val c = BackupService.listClones(app).first { it.packageName == pkg && it.slot == slot }
                        val r = com.velora.multiclone.backup.KeyMove.rekey(c)
                        "slot=$slot deleted=${r.deleted} hidden=${r.hidden} failed=${r.failed} fullRestore=${top.niunaijun.blackbox.core.softks.FullRestore.isOn(slot, pkg)}"
                    }
                    "press" -> {
                        startActivity(android.content.Intent(app, com.velora.multiclone.backup.SafeBackupActivity::class.java)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            .putExtra(com.velora.multiclone.backup.SafeBackupActivity.EXTRA_PRESS, "safe_now"))
                        "pressed=true"
                    }
                    "autocap" -> {
                        when (intent.getStringExtra("action")) {
                            "continue" -> com.velora.multiclone.backup.AutoCapture.act(com.velora.multiclone.backup.AutoCapture.Action.CONTINUE)
                            "skip" -> com.velora.multiclone.backup.AutoCapture.act(com.velora.multiclone.backup.AutoCapture.Action.SKIP)
                            "cancel" -> com.velora.multiclone.backup.AutoCapture.act(com.velora.multiclone.backup.AutoCapture.Action.CANCEL)
                            "open" -> com.velora.multiclone.backup.AutoCapture.openForSignIn(app)
                        }
                        val st = com.velora.multiclone.backup.AutoCapture.state
                        "phase=${st.phase} index=${st.index + 1} of=${st.items.size} copy=${st.current?.let { "${it.clone.packageName}@${it.clone.slot}" } ?: "-"}"
                    }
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

    private fun live(pkg: String) = runCatching {
        BackupService.listClones(applicationContext).filter { it.packageName == pkg }.map { it.slot }.sorted().toString().replace(" ", "")
    }.getOrDefault("ERR")

    private fun files(app: android.content.Context) =
        SafePrefs.testDir(app)?.let { File(it).list()?.filter { n -> n.startsWith(SafeBackup.FILE_PREFIX) }?.size } ?: -1

    private companion object { const val TAG = "MCSMOKE" }
}
