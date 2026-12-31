package com.velora.multiclone.backup

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.velora.multiclone.CrashLog
import com.velora.multiclone.GoldEdgeDrawable
import com.velora.multiclone.HzGold
import com.velora.multiclone.R
import com.velora.multiclone.SettingsMenu
import com.velora.multiclone.core.PersianDigits
import com.velora.multiclone.core.SignInScreen
import com.velora.multiclone.core.backup.PasswordKey
import com.velora.multiclone.core.backup.SafeBackup
import com.velora.multiclone.forceRtl
import java.io.File

/**
 * ⚙ تنظیمات → «پشتیبان‌گیری و بازیابی» (0.2.22, owner 2026-12-25): «تنظیم رمز پشتیبان»,
 * «پوشهٔ پشتیبان روی گوشی», «اتصال Google Drive», «پشتیبان‌گیری الان», «بازیابی از پشتیبان»
 * (and «حساب گوگل» when this build has the Google sign-in). Same look as «کلون‌های حذف‌شده».
 */
class SafeBackupActivity : AppCompatActivity() {
    private lateinit var box: LinearLayout
    private var busy: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        forceRtl()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(box)
        })
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_RESTORE_PHONE, false)) box.post { startRestorePhone() }
        else if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_RESTORE, false)) box.post { startRestore() }
    }

    private var jobCard: TextView? = null
    private var jobBar: android.widget.ProgressBar? = null
    private var shownState: String? = null
    private val listener: () -> Unit = { if (!isFinishing && !isDestroyed) jobChanged() }

    override fun onResume() {
        super.onResume()
        SafeRestoreRunner.addListener(listener)
        SafeRestoreRunner.resumeIfNeeded(this)
        show()
        backupResult()
    }

    override fun onPause() {
        SafeRestoreRunner.removeListener(listener)
        super.onPause()
    }

    /** 0.2.38: what the background job is doing, as one word, to rebuild the screen when it changes. */
    private fun jobState(): String {
        val j = SafeRestoreRunner.job(this)
        val b = SafeRestoreRunner.backup
        return "${j?.phase}|${b != null && !b.finished}"
    }

    private fun jobChanged() {
        if (jobState() != shownState) { show(); backupResult(); return }
        updateJobCard()
    }

    /** The live card at the top: a restore or a backup going on in the background. */
    private fun addJobCard() {
        jobCard = null; jobBar = null
        val j = SafeRestoreRunner.job(this)
        val b = SafeRestoreRunner.backup
        val restoreCard = j != null
        val backupCard = b != null && !b.finished
        if (!restoreCard && !backupCard) return
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GoldEdgeDrawable(radiusDp = 16f)
            isClickable = true; isFocusable = true
            if (restoreCard) setOnClickListener { startActivity(Intent(this@SafeBackupActivity, SafeRestoreActivity::class.java)) }
        }
        jobCard = text("", 14.5f, Color.WHITE, bold = true).also { card.addView(it) }
        if (backupCard || j?.phase == com.velora.multiclone.core.backup.RestoreJob.Phase.RUNNING) {
            jobBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progressTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.hz_gold))
            }
            card.addView(jobBar, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(8) })
        }
        box.addView(card, lp(12))
        updateJobCard()
    }

    private fun updateJobCard() {
        val card = jobCard ?: return
        val j = SafeRestoreRunner.job(this)
        val b = SafeRestoreRunner.backup
        if (b != null && !b.finished) {
            val p = b.rate.permille(b.done, b.total)
            card.text = getString(R.string.job_card_backup, SafeJobService.backupLine(this, b, p))
            jobBar?.isIndeterminate = b.total <= 0 || b.stage == BackupService.Stage.UPLOADING
            jobBar?.progress = p
            return
        }
        if (j == null) return
        when (j.phase) {
            com.velora.multiclone.core.backup.RestoreJob.Phase.DRAFT -> card.text = getString(R.string.job_card_draft)
            com.velora.multiclone.core.backup.RestoreJob.Phase.FINISHED -> card.text = getString(R.string.job_card_restore_done)
            com.velora.multiclone.core.backup.RestoreJob.Phase.RUNNING -> {
                val p = SafeRestoreRunner.rate.permille(j.doneBytes, j.totalBytes)
                card.text = getString(R.string.job_card_restore, SafeJobService.restoreLine(this, j, p))
                jobBar?.progress = p
            }
        }
    }

    /** A manual backup that finished (maybe while this screen was closed): its result once. */
    private fun backupResult() {
        val run = SafeRestoreRunner.backup ?: return
        if (!run.finished || run.seen) return
        SafeRestoreRunner.backupSeen()
        runCatching { (getSystemService(android.app.NotificationManager::class.java)).cancel(SafeJobService.DONE_ID) }
        run.outcome?.let { o ->
            val where = o.sync.written.joinToString("، ") { whereName(it) }
            var msg = getString(R.string.safe_backup_done, PersianDigits.toPersian(o.manifest.clones.size), where)
            for ((w, t) in o.placeErrors) msg += "\n" + getString(R.string.safe_backup_partial, whereName(w), reason(t))
            message(msg)
        }
        run.error?.let { message(reason(it).let { m -> if (it is SafeBackupService.NotReady) m else getString(R.string.safe_backup_failed, m) }) }
    }

    override fun onDestroy() {
        busy?.dismiss()
        super.onDestroy()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish(); return true
    }

    // ---- main screen ----

    private fun show() {
        box.removeAllViews()
        val title = text(getString(R.string.safe_title), 17f, getColor(R.color.hz_gold), bold = true)
        box.addView(title)
        HzGold.goldText(title)
        box.addView(text(getString(R.string.safe_note), 13f, getColor(R.color.hz_text_dim)), lp(6))
        box.addView(text(status(), 13f, getColor(R.color.hz_gold_light)), lp(10))
        shownState = jobState()
        addJobCard()

        val folder = SafePrefs.folder(this)
        val folderHeld = folder != null && contentResolver.persistedUriPermissions.any { it.uri == folder && it.isWritePermission }
        row(getString(R.string.safe_password),
            getString(if (SafePrefs.hasPassword(this)) R.string.safe_password_set else R.string.safe_password_unset)) { chooseKeyKind() }
        row(getString(R.string.safe_folder), when {
            folder == null -> if (AutoFolderPlace.supported()) getString(R.string.safe_folder_unset) else getString(R.string.safe_folder_unset_old)
            !folderHeld -> getString(R.string.safe_folder_lost)
            else -> SafePrefs.folderName(this) ?: folder.toString()
        }) { pickFolder(REQ_FOLDER) }
        row(getString(R.string.safe_drive), SafePrefs.driveAccount(this)?.let { getString(R.string.safe_drive_on, it) }
            ?: getString(R.string.safe_drive_unset)) { driveTapped() }
        row(getString(R.string.safe_now), null) { backupNow() }
        row(getString(R.string.safe_restore), null) { startRestore() }
        if (SettingsMenu.accountEntry(this, null) != SignInScreen.Entry.NONE) {
            row(getString(R.string.safe_account), null) { startActivity(Intent(this, BackupActivity::class.java)) }
        }
        box.addView(text(getString(R.string.safe_hw_note), 12.5f, getColor(R.color.hz_text_dim)), lp(16))
    }

    private fun status(): String {
        val lines = ArrayList<String>()
        val at = SafePrefs.lastBackupAt(this)
        lines += if (at > 0) getString(R.string.safe_last, formatDate(at)) else getString(R.string.safe_last_never)
        lines += getString(if (SafeBackupWorker.ready(this)) R.string.safe_auto_on else R.string.safe_auto_off)
        SafePrefs.lastError(this)?.let { e ->
            lines += if (e == SafeBackupWorker.NEEDS_CONSENT) getString(R.string.safe_err_consent) else getString(R.string.safe_last_error, e)
        }
        return lines.joinToString("\n")
    }

    private fun row(title: String, sub: String?, onClick: () -> Unit) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            minimumHeight = dp(56)
            gravity = Gravity.CENTER_VERTICAL
            background = GoldEdgeDrawable(radiusDp = 16f)
            isClickable = true; isFocusable = true
            contentDescription = if (sub != null) "$title، $sub" else title
            setOnClickListener { onClick() }
        }
        card.addView(text(title, 15f, Color.WHITE, bold = true))
        if (sub != null) card.addView(text(sub, 12.5f, getColor(R.color.hz_text_dim)))
        box.addView(card, lp(12))
    }

    // ---- password ----

    private fun field(hint: Int, password: Boolean) = EditText(this).apply {
        setHint(hint)
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT
        textDirection = View.TEXT_DIRECTION_ANY_RTL
        isSingleLine = true
    }

    // ---- 0.2.44: «کلید پشتیبان» made by Hamzad (default), own passphrase as the advanced option ----

    private fun chooseKeyKind() {
        AlertDialog.Builder(this)
            .setTitle(R.string.key_choose_title)
            .setItems(arrayOf(getString(R.string.key_choose_generated), getString(R.string.key_choose_own))) { _, w ->
                if (w == 0) showNewKey(com.velora.multiclone.core.backup.BackupKey.generate()) else askNewPassword()
            }
            .setNegativeButton(R.string.cancel, null)
            .show().window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    private fun keyView(key: String) = TextView(this).apply {
        text = key
        textSize = 19f
        typeface = android.graphics.Typeface.MONOSPACE
        textDirection = View.TEXT_DIRECTION_LTR
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        gravity = Gravity.CENTER
        setTextColor(getColor(R.color.hz_gold_light))
        setTextIsSelectable(true)
        setPadding(0, dp(12), 0, dp(12))
        contentDescription = key.toCharArray().joinToString(" ")
    }

    private fun showNewKey(key: String) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        col.addView(text(getString(R.string.key_new_text), 13f, getColor(R.color.hz_text_dim)))
        col.addView(keyView(key))
        col.addView(text(getString(R.string.key_lose_warning), 12.5f, getColor(R.color.hz_gold)))
        // optional: save in the password manager (Google Password Manager or the user's own)
        col.addView(text(getString(R.string.key_vault_save), 14f, getColor(R.color.hz_gold_light), bold = true).apply {
            setPadding(0, dp(12), 0, dp(2))
            isClickable = true
            setOnClickListener {
                KeyVault.save(this@SafeBackupActivity, key) { ok, _ -> toast(getString(if (ok) R.string.key_vault_saved else R.string.key_vault_failed)) }
            }
        })
        col.addView(text(getString(R.string.key_vault_note), 11.5f, getColor(R.color.hz_text_dim)))
        val d = AlertDialog.Builder(this)
            .setTitle(R.string.key_new_title)
            .setView(col)
            .setCancelable(false)
            .setPositiveButton(R.string.key_saved_it, null)
            .setNeutralButton(R.string.key_copy, null)
            .setNegativeButton(R.string.cancel) { _, _ -> SensitiveClip.clearIfOurs(applicationContext, key) }
            .show()
        d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            SensitiveClip.copy(applicationContext, key)
            toast(getString(R.string.key_copied))
        }
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { d.dismiss(); confirmNewKey(key, wrong = false) }
    }

    /** Before the first backup: the user shows the key was saved (its last 5 characters, or the whole key pasted). */
    private fun confirmNewKey(key: String, wrong: Boolean) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        col.addView(text(getString(if (wrong) R.string.key_confirm_wrong else R.string.key_confirm_text), 13f, getColor(R.color.hz_text_dim)))
        val f = field(R.string.key_confirm_field, false).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            // lets a password manager offer to save it (Autofill)
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                setAutofillHints(View.AUTOFILL_HINT_PASSWORD)
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            }
        }
        col.addView(f)
        AlertDialog.Builder(this)
            .setTitle(R.string.key_confirm_title)
            .setView(col)
            .setCancelable(false)
            .setPositiveButton(R.string.ok) { _, _ ->
                val typed = f.text.toString().toCharArray()
                f.text.clear()
                if (!com.velora.multiclone.core.backup.BackupKey.confirms(key, typed)) { confirmNewKey(key, wrong = true); return@setPositiveButton }
                runCatching { if (android.os.Build.VERSION.SDK_INT >= 26) getSystemService(android.view.autofill.AutofillManager::class.java)?.commit() }
                val norm = com.velora.multiclone.core.backup.BackupKey.normalize(key.toCharArray())!!.toCharArray()
                work(getString(R.string.safe_pw_working), {
                    SafePrefs.setDerived(applicationContext, PasswordKey.derive(norm, params = com.velora.multiclone.core.backup.BackupKey.PARAMS), null)
                    norm.fill('\u0000')
                    SafeBackupWorker.sync(applicationContext)
                }) { r ->
                    r.onSuccess { toast(getString(R.string.key_ready)) }
                        .onFailure { message(getString(R.string.safe_backup_failed, it.message ?: it.javaClass.simpleName)) }
                    show()
                }
            }
            .setNegativeButton(R.string.key_show_again) { _, _ -> showNewKey(key) }
            .show()
    }

    private fun askNewPassword() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val msg = getString(R.string.safe_pw_text) +
            (if (SafePrefs.hasPassword(this)) "\n" + getString(R.string.safe_pw_change_text) else "")
        col.addView(text(msg, 13f, getColor(R.color.hz_text_dim)))
        val a = field(R.string.safe_pw_hint_field, true)
        val b = field(R.string.safe_pw_repeat_field, true)
        val h = field(R.string.safe_pw_hint_label, false)
        // 0.2.44: live hint: length out of 24 and the first repeated character
        val live = text(getString(R.string.safe_pw_live, PersianDigits.toPersian(0)), 12.5f, getColor(R.color.hz_text_dim))
        a.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, af: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, bf: Int, c: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                val chars = CharArray(e?.length ?: 0).also { if (e != null) e.getChars(0, e.length, it, 0) }
                val l = PasswordKey.live(chars)
                chars.fill('\u0000')
                val n = PersianDigits.toPersian(l.length)
                live.text = when {
                    l.repeat != null -> getString(R.string.safe_pw_live_repeat, n, l.repeat)
                    l.enough -> getString(R.string.safe_pw_live_ok, n)
                    else -> getString(R.string.safe_pw_live, n)
                }
                live.setTextColor(getColor(if (l.repeat != null) R.color.hz_gold else if (l.enough) R.color.hz_gold_light else R.color.hz_text_dim))
            }
        })
        col.addView(a); col.addView(live); col.addView(b); col.addView(h)
        val d = AlertDialog.Builder(this)
            .setTitle(R.string.safe_pw_title)
            .setView(col)
            .setPositiveButton(R.string.ok, null)
            .setNegativeButton(R.string.cancel, null)
            .show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pw = a.text.toString().toCharArray()
            val rep = b.text.toString().toCharArray()
            val hint = h.text.toString().trim().ifEmpty { null }
            val problem = PasswordKey.validate(pw, rep, hint)
            if (problem == PasswordKey.Problem.REPEATED) {
                toast(getString(R.string.safe_pw_repeated, PasswordKey.firstRepeat(pw) ?: ""))
                return@setOnClickListener
            }
            if (problem != null) {
                toast(getString(when (problem) {
                    PasswordKey.Problem.TOO_SHORT -> R.string.safe_pw_short
                    PasswordKey.Problem.TOO_LONG -> R.string.safe_pw_long
                    PasswordKey.Problem.MISMATCH -> R.string.safe_pw_mismatch
                    PasswordKey.Problem.HINT_IS_PASSWORD -> R.string.safe_pw_hint_bad
                    PasswordKey.Problem.WEAK -> R.string.safe_pw_weak
                    PasswordKey.Problem.REPEATED -> R.string.safe_pw_repeated
                }))
                return@setOnClickListener
            }
            d.dismiss()
            a.text.clear(); b.text.clear()
            work(getString(R.string.safe_pw_working), {
                SafePrefs.setDerived(applicationContext, PasswordKey.derive(pw), hint)
                pw.fill('\u0000'); rep.fill('\u0000')
                SafeBackupWorker.sync(applicationContext)
            }) { r ->
                r.onSuccess { toast(getString(R.string.safe_pw_saved)) }
                    .onFailure { message(getString(R.string.safe_backup_failed, it.message ?: it.javaClass.simpleName)) }
                show()
            }
        }
    }

    // ---- folder ----

    private fun pickFolder(req: Int) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
        runCatching {
            i.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                // 0.2.44: straight at Hamzad's own folder (Documents/Hamzad), one tap «استفاده از این پوشه»
                if (AutoFolderPlace.folderExists()) AutoFolderPlace.initialUri()
                else DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Documents"))
        }
        runCatching { @Suppress("DEPRECATION") startActivityForResult(i, req) }
            .onFailure { message(getString(R.string.safe_backup_failed, it.message ?: "")) }
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        runCatching { @Suppress("DEPRECATION") startActivityForResult(i, REQ_FILE) }
            .onFailure { message(getString(R.string.safe_restore_error, it.message ?: "")) }
    }

    private fun keepFolder(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        contentResolver.takePersistableUriPermission(uri, flags)
        // an older folder's permission is released (only one folder is used)
        SafePrefs.folder(this)?.takeIf { it != uri }?.let { old -> runCatching { contentResolver.releasePersistableUriPermission(old, flags) } }
        SafePrefs.setFolder(this, uri, SafFolderPlace.displayName(uri))
        SafeBackupWorker.sync(applicationContext)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_FOLDER, REQ_FOLDER_RESTORE -> {
                val uri = data?.data ?: return
                if (resultCode != RESULT_OK) return
                runCatching { keepFolder(uri) }.onFailure { CrashLog.record("safe folder", it); message(getString(R.string.safe_backup_failed, it.message ?: "")) }
                show()
                if (requestCode == REQ_FOLDER_RESTORE) startRestorePhone()
            }
            REQ_FILE -> {
                val uri = data?.data ?: return
                if (resultCode != RESULT_OK) return
                fetchThenAsk { SafeBackupService.fetchUri(applicationContext, uri) }
            }
            REQ_DRIVE -> {
                if (resultCode != RESULT_OK) { show(); return }
                GoogleAuth.driveResultFromIntent(this, data)
                    .onSuccess { finishDrive(it.accessToken, it.email) }
                    .onFailure { message(getString(R.string.safe_drive_failed, it.message ?: it.javaClass.simpleName)) }
            }
        }
    }

    // ---- Google Drive ----

    private fun driveTapped() {
        val current = SafePrefs.driveAccount(this)
        if (current == null) { connectDrive(null); return }
        AlertDialog.Builder(this)
            .setTitle(R.string.safe_drive_disconnect_title)
            .setMessage(R.string.safe_drive_disconnect_text)
            .setPositiveButton(R.string.safe_drive_disconnect) { _, _ ->
                SafePrefs.setDriveAccount(this, null); SafePrefs.recordError(this, null)
                SafeBackupWorker.sync(applicationContext); show()
            }
            .setNeutralButton(R.string.safe_drive_reconnect) { _, _ -> connectDrive(current) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun connectDrive(email: String?) {
        // the Google sign-in account (if any) first, so the same account is used
        val account = email ?: BackupPrefs.account(this)
        toast(getString(R.string.safe_drive_connecting))
        GoogleAuth.authorizeDrive(this, account) { r ->
            r.onSuccess { a ->
                when (a) {
                    is GoogleAuth.DriveAuthz.Token -> finishDrive(a.accessToken, a.email)
                    is GoogleAuth.DriveAuthz.NeedsConsent -> runCatching {
                        @Suppress("DEPRECATION")
                        startIntentSenderForResult(a.pendingIntent.intentSender, REQ_DRIVE, null, 0, 0, 0, null)
                    }.onFailure { message(getString(R.string.safe_drive_failed, it.message ?: "")) }
                }
            }.onFailure { message(getString(R.string.safe_drive_failed, it.message ?: it.javaClass.simpleName)) }
        }
    }

    private fun finishDrive(token: String, email: String?) {
        work(getString(R.string.safe_drive_connecting), {
            val who = email ?: SafeDrive.emailOf(token) ?: throw IllegalStateException("no account email")
            DriveClient(token).list(SafeBackup.DRIVE_PREFIX) // proves the folder is reachable
            who
        }) { r ->
            r.onSuccess { who ->
                SafePrefs.setDriveAccount(applicationContext, who)
                SafePrefs.recordError(applicationContext, null)
                SafeBackupWorker.sync(applicationContext)
                toast(getString(R.string.safe_drive_done))
            }.onFailure { message(getString(R.string.safe_drive_failed, it.message ?: it.javaClass.simpleName)) }
            show()
        }
    }

    // ---- backup now ----

    private fun backupNow() {
        if (!SafePrefs.hasPassword(this)) { message(getString(R.string.safe_need_password)); return }
        // 0.2.38: in the background (SafeRestoreRunner + SafeJobService); this screen only shows it
        if (!SafeRestoreRunner.startBackup(this)) { message(getString(R.string.job_busy)); return }
        show()
    }

    private fun whereName(w: SafeBackup.Where) = getString(if (w == SafeBackup.Where.PHONE) R.string.safe_where_phone else R.string.safe_where_drive)

    private fun reason(t: Throwable): String = when (t) {
        is SafeBackupService.NotReady -> getString(when (t.reason) {
            SafeBackupService.Reason.NO_PASSWORD -> R.string.safe_need_password
            SafeBackupService.Reason.NO_PLACE -> R.string.safe_need_place
            SafeBackupService.Reason.NO_COPIES -> R.string.safe_no_copies
        })
        is SafeBackupService.NeedsConsent -> getString(R.string.safe_err_consent)
        is SecurityException -> getString(R.string.safe_folder_lost)
        is BackupService.UserMessage -> t.message ?: ""
        else -> t.message ?: t.javaClass.simpleName
    }

    // ---- restore ----

    /**
     * 0.2.39 (owner): «بازیابی از پشتیبان» asks where from: «از Google Drive» first (guest or
     * signed in: DriveRestoreActivity), «از فایل روی گوشی» second (the phone folder / a picked file).
     */
    private fun startRestore() {
        SafeRestoreRunner.job(this)?.let { j ->
            if (j.phase != com.velora.multiclone.core.backup.RestoreJob.Phase.FINISHED) {
                startActivity(Intent(this, SafeRestoreActivity::class.java)); return
            }
        }
        if (SafeRestoreRunner.busy(this)) { message(getString(R.string.job_busy)); return }
        AlertDialog.Builder(this)
            .setTitle(R.string.restore_choose_title)
            .setItems(arrayOf(getString(R.string.restore_from_drive), getString(R.string.restore_from_phone))) { _, w ->
                if (w == 0) DriveRestoreActivity.open(this) else startRestorePhone()
            }
            .setNegativeButton(R.string.cancel, null)
            .show().window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    private fun startRestorePhone() {
        // 0.2.38: a restore already prepared or going on is shown, never started again
        SafeRestoreRunner.job(this)?.let { j ->
            if (j.phase != com.velora.multiclone.core.backup.RestoreJob.Phase.FINISHED) {
                startActivity(Intent(this, SafeRestoreActivity::class.java)); return
            }
            SafeRestoreRunner.dismiss(this)
        }
        if (SafeRestoreRunner.busy(this)) { message(getString(R.string.job_busy)); return }
        work(getString(R.string.safe_loading), { SafeBackupService.list(applicationContext) }) { r ->
            val (all, _) = r.getOrElse { emptyList<SafeBackup.Stored>() to emptyMap() }
            if (all.isEmpty()) {
                AlertDialog.Builder(this)
                    .setMessage(R.string.safe_none_found)
                    .setPositiveButton(R.string.safe_open_folder) { _, _ -> pickFolder(REQ_FOLDER_RESTORE) }
                    .setNeutralButton(R.string.safe_pick_file) { _, _ -> pickFile() }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                return@work
            }
            val labels = all.map { s ->
                val where = whereName(s.where)
                if (s.cloneCount != null) getString(R.string.safe_item_count, formatDate(s.createdAt), where, PersianDigits.toPersian(s.cloneCount!!))
                else getString(R.string.safe_item, formatDate(s.createdAt), where)
            }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(R.string.safe_pick_backup)
                .setItems(labels) { _, i -> fetchThenAsk { SafeBackupService.fetch(applicationContext, all[i]) } }
                .setNeutralButton(R.string.safe_pick_file) { _, _ -> pickFile() }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun fetchThenAsk(fetch: () -> File) {
        work(getString(R.string.safe_fetching), { val f = fetch(); f to SafeBackupService.hintOf(f) }) { r ->
            r.onSuccess { (f, hint) -> askPassword(f, hint, wrong = false) }
                .onFailure { message(getString(R.string.safe_restore_error, reason(it))) }
        }
    }

    private fun askPassword(file: File, hint: String?, wrong: Boolean) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        var msg = getString(if (wrong) R.string.safe_wrong_password else R.string.safe_enter_password)
        if (hint != null) msg += "\n" + getString(R.string.safe_hint_is, hint)
        col.addView(text(msg, 13f, getColor(R.color.hz_text_dim)))
        val f = field(R.string.safe_pw_hint_field, true)
        col.addView(f)
        // 0.2.44: fill the key from the password manager (when the user saved it there)
        col.addView(text(getString(R.string.key_vault_fill), 13.5f, getColor(R.color.hz_gold_light), bold = true).apply {
            setPadding(0, dp(10), 0, 0)
            isClickable = true
            setOnClickListener { KeyVault.fill(this@SafeBackupActivity) { k -> if (k != null) f.setText(k) else toast(getString(R.string.key_vault_none)) } }
        })
        AlertDialog.Builder(this)
            .setTitle(R.string.safe_pw_title)
            .setView(col)
            .setCancelable(false)
            .setPositiveButton(R.string.ok) { _, _ ->
                val pw = f.text.toString().toCharArray()
                f.text.clear()
                work(getString(R.string.safe_opening), {
                    val (opened, derived) = SafeBackupService.openForJob(file, pw)
                    pw.fill('\u0000')
                    SafeRestoreRunner.createDraft(applicationContext, file, opened.manifest, derived)
                }) { r ->
                    r.onSuccess { startActivity(Intent(this, SafeRestoreActivity::class.java)); show() }
                        .onFailure {
                            pw.fill('\u0000')
                            if (it is SafeBackupService.WrongPassword) askPassword(file, hint, wrong = true)
                            else { file.delete(); message(getString(R.string.safe_restore_error, reason(it))) }
                        }
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> file.delete() }
            .show()
    }

    // ---- helpers ----

    /** Runs [task] off the UI thread with a small «…» dialog, then [done] on the UI thread. */
    private fun <T> work(label: String, task: () -> T, done: (Result<T>) -> Unit) {
        busy?.dismiss()
        busy = AlertDialog.Builder(this).setMessage(label).setCancelable(false).show()
        Thread({
            val r = runCatching(task)
            r.exceptionOrNull()?.let { if (it !is SafeBackupService.WrongPassword && it !is SafeBackupService.NotReady) CrashLog.record("safe backup ui", it) }
            runOnUiThread {
                busy?.dismiss(); busy = null
                if (!isFinishing && !isDestroyed) done(r)
            }
        }, "hamzad-safe-backup").start()
    }

    private fun formatDate(at: Long): String = runCatching {
        val loc = android.icu.util.ULocale("fa_IR@calendar=persian")
        android.icu.text.DateFormat.getDateTimeInstance(
            android.icu.text.DateFormat.MEDIUM, android.icu.text.DateFormat.SHORT, loc
        ).format(java.util.Date(at))
    }.getOrElse { PersianDigits.toPersian(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(at))) }

    private fun lp(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun message(text: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this).setMessage(text).setPositiveButton(R.string.ok, null).show()
    }

    private fun text(s: CharSequence, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = sp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        textDirection = View.TEXT_DIRECTION_ANY_RTL
        setLineSpacing(0f, 1.2f)
    }

    companion object {
        const val EXTRA_RESTORE = "safe_restore"
        /** 0.2.39: straight to «از فایل روی گوشی» (from the Drive screen). */
        const val EXTRA_RESTORE_PHONE = "safe_restore_phone"
        private const val REQ_FOLDER = 7101
        private const val REQ_FOLDER_RESTORE = 7102
        private const val REQ_FILE = 7103
        private const val REQ_DRIVE = 7104
    }
}
