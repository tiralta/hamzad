package com.velora.multiclone

import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.velora.multiclone.backup.BackupService
import com.velora.multiclone.core.PersianDigits
import com.velora.multiclone.core.backup.RestoreSafety
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 0.2.46 «ادغام نسخه‌های تکراری» (owner, 1 Jan 2027: a restore into 0.2.45 made a second copy of every
 * copy that was already there). Lists each pair (original + duplicate of the same backed-up copy):
 * «قطعی» when both carry the same source id (0.2.46+), «احتمالی» when guessed from app, restore time
 * and the copy's own ANDROID_ID (0.2.45 restores). Per pair:
 *  - «نگه‌داشتن اطلاعات بازیابی‌شده»: the duplicate's data, keys, recorded chip operations (merged),
 *    identity and accounts go into the original; the original's own data is moved aside; the
 *    duplicate goes to «کلون‌های حذف‌شده».
 *  - «فقط حذف نسخهٔ تکراری»: the duplicate goes to «کلون‌های حذف‌شده»; the original is untouched.
 * Both only after a Persian confirm. Below: «نسخه‌های کنار گذاشته‌شده» with «برگرداندن» (the data a
 * merge or a «جایگزینی» restore moved aside).
 */
class DuplicatesActivity : HzScreen() {
    // 0.2.47 (owner): only «نسخه‌های کنار گذاشته‌شده» with «برگرداندن»; the pair list / merge tool is not shown
    override val titleRes = R.string.safety_title
    @Volatile private var busy = false

    override fun build() {
        val wait = panel(12).also { it.addView(text(getString(R.string.dup_loading), 14f, color = dim)) }
        Thread({
            val r = runCatching { emptyList<BackupService.DupPair>() to BackupService.listSafety() }
            r.exceptionOrNull()?.let { CrashLog.record("duplicates list", it) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                content.removeView(wait)
                r.onSuccess { (pairs, aside) -> show(pairs, aside) }
                    .onFailure { panel(12).addView(text(getString(R.string.dup_failed, it.message ?: it.javaClass.simpleName), 14f, color = dim)) }
            }
        }, "hamzad-duplicates").start()
    }

    private fun when_(at: Long): String =
        if (at <= 0) "—" else PersianDigits.toPersian(SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.US).format(Date(at)))

    private fun show(pairs: List<BackupService.DupPair>, aside: List<RestoreSafety.Stamp>) {
        for (p in pairs) {
            val box = panel(12)
            val tag = getString(if (p.sure) R.string.dup_sure else R.string.dup_guess)
            row(box, appIcon(p.original.packageName), p.original.appLabel, tag)
            box.addView(text(getString(R.string.dup_original, p.original.displayName) + "  ·  " + getString(R.string.dup_restored_at, when_(p.originalAt)), 13.5f))
            box.addView(text(getString(R.string.dup_duplicate, p.duplicate.displayName) + "  ·  " + getString(R.string.dup_restored_at, when_(p.duplicateAt)), 13.5f),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            val actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            actions.addView(pill(getString(R.string.dup_keep)) { confirmKeep(p) }, LinearLayout.LayoutParams(-1, -2))
            actions.addView(pill(getString(R.string.dup_delete)) { confirmDelete(p) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            box.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }
        // what a merge or a «جایگزینی» restore moved aside (never deleted), with «برگرداندن»
        note(getString(R.string.safety_hint))
        val list = aside.flatMap { s -> s.entries.map { s to it } }
        if (list.isEmpty()) { note(getString(R.string.safety_empty)); return }
        val box = panel(10)
        for ((s, e) in list) {
            val label = e.customName?.takeIf { it.isNotBlank() } ?: (runCatching {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(e.packageName, 0)).toString()
            }.getOrDefault(e.packageName) + " " + PersianDigits.toPersian(e.slot + 1))
            row(box, appIcon(e.packageName), label, getString(R.string.safety_stamp, when_(s.at ?: 0)), trailing = pill(getString(R.string.safety_undo)) {
                confirm(getString(R.string.safety_undo_confirm_title, label) + "\n\n" + getString(R.string.safety_undo_confirm_message, when_(s.at ?: 0)), getString(R.string.safety_undo)) {
                    work({ BackupService.undoRestore(applicationContext, e); getString(R.string.safety_undo_done, label) })
                }
            })
            // 0.2.48 (audit): what was moved aside can also be removed for good (it used the space of a
            // second copy forever); only after a confirm that names the copy, its date and its size
            box.addView(pill(getString(R.string.safety_discard)) {
                val size = android.text.format.Formatter.formatShortFileSize(this, e.bytes)
                confirm(getString(R.string.safety_discard_confirm, label, when_(s.at ?: 0), size), getString(R.string.safety_discard_yes)) {
                    work({ BackupService.discardSafety(applicationContext, e); getString(R.string.safety_discard_done, label) })
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun confirmKeep(p: BackupService.DupPair) =
        confirm(getString(R.string.dup_keep_confirm, p.original.displayName, p.duplicate.displayName), getString(R.string.dup_yes_keep)) {
            work({ BackupService.mergeDuplicate(applicationContext, p.original, p.duplicate); getString(R.string.dup_done_keep, p.original.displayName) })
        }

    private fun confirmDelete(p: BackupService.DupPair) =
        confirm(getString(R.string.dup_delete_confirm, p.original.displayName, p.duplicate.displayName), getString(R.string.dup_yes_delete)) {
            work({ BackupService.deleteDuplicate(applicationContext, p.duplicate); getString(R.string.dup_done_delete) })
        }

    private fun confirm(message: String, yes: String, onYes: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(yes) { _, _ -> onYes() }
            .setNegativeButton(R.string.cancel, null)
            .show().window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    private fun work(task: () -> String) {
        if (busy) return
        busy = true
        Toast.makeText(this, getString(R.string.dup_working), Toast.LENGTH_SHORT).show()
        val app = applicationContext
        Thread({
            val r = runCatching(task)
            r.exceptionOrNull()?.let { CrashLog.record("duplicates action", it) }
            runOnUiThread {
                busy = false
                Toast.makeText(app, r.getOrElse { getString(R.string.dup_failed, it.message ?: it.javaClass.simpleName) }, Toast.LENGTH_LONG).show()
                if (!isFinishing && !isDestroyed) { content.removeAllViews(); build() }
            }
        }, "hamzad-duplicates-action").start()
    }
}
