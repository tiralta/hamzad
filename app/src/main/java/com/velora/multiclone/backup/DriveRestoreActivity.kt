package com.velora.multiclone.backup

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.velora.multiclone.BuildConfig
import com.velora.multiclone.CrashLog
import com.velora.multiclone.GoldEdgeDrawable
import com.velora.multiclone.HzGold
import com.velora.multiclone.R
import com.velora.multiclone.core.PersianDigits
import com.velora.multiclone.core.backup.DriveRestore
import com.velora.multiclone.core.backup.Keyring
import com.velora.multiclone.core.backup.TransferText
import com.velora.multiclone.forceRtl
import java.util.concurrent.CountDownLatch

/**
 * 0.2.39 (owner 2026-12-30) «بازیابی از Google Drive». Works in guest mode and signed in: Drive is
 * reached with Google's drive.appdata authorization only (account picker / consent when needed),
 * the same appDataFolder the old app (com.velora.multiclone, same Cloud project) wrote to.
 *
 * Lists every Hamzad backup of the account ([DriveRestore.listAll]: «پشتیبان رمزدار» and the older
 * automatic Google-account backups), newest first and preselected. Then:
 *  - «پشتیبان رمزدار»: the backup password, nothing else;
 *  - automatic account backup: no password; the account's key comes from the key file's Drive
 *    escrow (0.2.10+). Only a key file made before 0.2.10 that never got an escrow asks for the
 *    24-character recovery code (Block Store keys belong to the old app's package and cannot help).
 * The download and the restore itself are the 0.2.38 background job ([SafeRestoreRunner],
 * [SafeRestoreActivity]): copy by copy, resumable, not tied to this screen.
 */
class DriveRestoreActivity : AppCompatActivity() {
    private lateinit var box: LinearLayout
    private var busy: AlertDialog? = null
    private var email: String? = null
    private var token: String? = null
    private var backups: List<DriveRestore.Backup>? = null
    private var chosen = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        forceRtl()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        setTitle(R.string.drive_restore_title)
        box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(box)
        })
        // a restore already prepared or running is shown, never started again
        SafeRestoreRunner.job(this)?.let { j ->
            if (j.phase != com.velora.multiclone.core.backup.RestoreJob.Phase.FINISHED) {
                startActivity(Intent(this, SafeRestoreActivity::class.java)); finish(); return
            }
        }
        if (BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_DEMO, false)) { demo(); return }
        email = intent.getStringExtra(EXTRA_EMAIL) ?: SafePrefs.driveAccount(this) ?: BackupPrefs.account(this)
        if (savedInstanceState == null) connect(email) else showConnecting()
    }

    override fun onDestroy() {
        busy?.dismiss()
        super.onDestroy()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    // ---- Google Drive ----

    private fun showConnecting(text: String = getString(R.string.drive_restore_connecting)) {
        box.removeAllViews()
        header(null)
        val card = card()
        card.addView(this.text(text, 14.5f, Color.WHITE, bold = true))
        card.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(getColor(R.color.hz_gold))
        }, LinearLayout.LayoutParams(-1, dp(6)).apply { topMargin = dp(10) })
        box.addView(card, lp(12))
    }

    /** [who] null: Google shows its account picker. */
    private fun connect(who: String?) {
        showConnecting()
        GoogleAuth.authorizeDrive(this, who) { r ->
            r.onSuccess { a ->
                when (a) {
                    is GoogleAuth.DriveAuthz.Token -> connected(a.accessToken, a.email ?: who)
                    is GoogleAuth.DriveAuthz.NeedsConsent -> runCatching {
                        @Suppress("DEPRECATION")
                        startIntentSenderForResult(a.pendingIntent.intentSender, REQ_CONSENT, null, 0, 0, 0, null)
                    }.onFailure { failed(it) }
                }
            }.onFailure { failed(it) }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CONSENT) return
        if (resultCode != RESULT_OK) { showProblem(getString(R.string.drive_restore_cancelled)); return }
        GoogleAuth.driveResultFromIntent(this, data)
            .onSuccess { connected(it.accessToken, it.email ?: email) }
            .onFailure { failed(it) }
    }

    private fun connected(accessToken: String, who: String?) {
        token = accessToken
        showConnecting(getString(R.string.drive_restore_listing))
        work(null, {
            val account = who ?: SafeDrive.emailOf(accessToken) ?: throw IllegalStateException("no account email")
            account to DriveRestore.listAll(drive(account).restoreApi())
        }) { r ->
            r.onSuccess { (account, list) ->
                email = account
                backups = list
                chosen = 0
                android.util.Log.i(TAG, "drive list account=${account.take(3)}… found=${list.size} kinds=${list.joinToString(",") { it.kind.name }}")
                showList()
            }.onFailure { failed(it) }
        }
    }

    private fun drive(account: String): DriveClient {
        val c = applicationContext
        return DriveClient(token ?: GoogleAuth.tokenBlocking(c, account) ?: throw IllegalStateException("no token")) { old ->
            GoogleAuth.clearTokenBlocking(c, old); GoogleAuth.tokenBlocking(c, account)?.also { token = it }
        }
    }

    private fun failed(t: Throwable) {
        CrashLog.record("drive restore", t)
        showProblem(getString(R.string.drive_restore_failed, t.message ?: t.javaClass.simpleName))
    }

    private fun showProblem(msg: String) {
        if (isFinishing || isDestroyed) return
        box.removeAllViews()
        header(email)
        val card = card()
        card.addView(text(msg, 14f, Color.WHITE))
        box.addView(card, lp(12))
        actions(retry = true)
    }

    // ---- the list ----

    private fun header(account: String?) {
        val t = text(getString(R.string.drive_restore_title), 17f, getColor(R.color.hz_gold), bold = true)
        box.addView(t); HzGold.goldText(t)
        if (account != null) box.addView(text(getString(R.string.drive_restore_account, account), 13f, getColor(R.color.hz_gold_light)), lp(4))
    }

    private fun showList() {
        if (isFinishing || isDestroyed) return
        val list = backups ?: return
        box.removeAllViews()
        header(email)
        if (list.isEmpty()) {
            val card = card()
            card.addView(text(getString(R.string.drive_restore_none), 14f, Color.WHITE))
            box.addView(card, lp(12))
            actions(retry = false)
            return
        }
        box.addView(text(getString(R.string.drive_restore_found, PersianDigits.toPersian(list.size)), 13f, getColor(R.color.hz_text_dim)), lp(6))
        val radios = ArrayList<RadioButton>()
        list.forEachIndexed { i, b ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                minimumHeight = dp(64)
                background = GoldEdgeDrawable(radiusDp = 14f, strokeDp = if (i == chosen) 1.6f else 0.8f)
                isClickable = true; isFocusable = true
            }
            val radio = RadioButton(this).apply {
                buttonTintList = ColorStateList.valueOf(getColor(R.color.hz_gold))
                isChecked = i == chosen
                isClickable = false; isFocusable = false
            }
            radios += radio
            row.addView(radio)
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val title = formatDate(b.createdAt) + if (i == 0) "  ·  " + getString(R.string.drive_restore_newest) else ""
            col.addView(text(title, 14.5f, Color.WHITE, bold = true))
            val kind = getString(if (b.kind == DriveRestore.Kind.SAFE) R.string.drive_kind_safe else R.string.drive_kind_account)
            col.addView(text(listOfNotNull(kind,
                b.cloneCount?.let { getString(R.string.drive_restore_copies, PersianDigits.toPersian(it)) },
                if (b.size > 0) TransferText.size(b.size) else null).joinToString(" · "), 12.5f, getColor(R.color.hz_text_dim)))
            col.addView(text(getString(if (b.needsPassword) R.string.drive_key_password else R.string.drive_key_account), 12f, getColor(R.color.hz_gold_light)))
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            row.contentDescription = "$title، $kind"
            row.setOnClickListener { chosen = i; showList() }
            box.addView(row, lp(8))
        }
        val go = pill(getString(R.string.drive_restore_continue), gold = true) { continueWith(list[chosen]) }
        go.id = R.id.drive_restore_continue
        box.addView(go, lp(16))
        actions(retry = false)
    }

    /** «حساب دیگر» and «از فایل روی گوشی» under the list / problem. */
    private fun actions(retry: Boolean) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        if (retry) row.addView(pill(getString(R.string.drive_restore_retry), gold = true) { connect(email) })
        row.addView(pill(getString(R.string.drive_restore_other_account), gold = false) { email = null; token = null; connect(null) },
            LinearLayout.LayoutParams(-2, -2).apply { if (retry) marginStart = dp(8) })
        box.addView(row, lp(12))
        box.addView(pill(getString(R.string.restore_from_phone), gold = false) {
            startActivity(Intent(this, SafeBackupActivity::class.java).putExtra(SafeBackupActivity.EXTRA_RESTORE_PHONE, true))
            finish()
        }, lp(8))
    }

    // ---- open the chosen backup ----

    private fun continueWith(b: DriveRestore.Backup) {
        val account = email ?: return
        if (b.needsPassword) askPassword(b, account, wrong = false) else openAccountBackup(b, account)
    }

    private fun askPassword(b: DriveRestore.Backup, account: String, wrong: Boolean) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        col.addView(text(getString(if (wrong) R.string.safe_wrong_password else R.string.safe_enter_password), 13f, getColor(R.color.hz_text_dim)))
        val f = EditText(this).apply {
            setHint(R.string.safe_pw_hint_field)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textDirection = View.TEXT_DIRECTION_ANY_RTL
            isSingleLine = true
        }
        col.addView(f)
        AlertDialog.Builder(this)
            .setTitle(R.string.safe_pw_title)
            .setView(col)
            .setCancelable(false)
            .setPositiveButton(R.string.ok) { _, _ ->
                val pw = f.text.toString().toCharArray()
                f.text.clear()
                work(getString(R.string.drive_restore_opening), {
                    try {
                        SafeRestoreRunner.createDriveDraft(applicationContext, drive(account).restoreApi(), account, b, pw, null)
                    } finally { pw.fill('\u0000') }
                }) { r ->
                    r.onSuccess { opened() }.onFailure {
                        if (it is SafeBackupService.WrongPassword) askPassword(b, account, wrong = true) else failedOpen(it)
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openAccountBackup(b: DriveRestore.Backup, account: String) {
        work(getString(R.string.drive_restore_opening), {
            val d = drive(account)
            // Drive escrow (Google account alone); recovery code only for an old key file without it
            val ring: Keyring = BackupService.accountKeyring(applicationContext, d, account, recoveryUi, passphrase)
            SafeRestoreRunner.createDriveDraft(applicationContext, d.restoreApi(), account, b, null, ring)
        }) { r -> r.onSuccess { opened() }.onFailure { failedOpen(it) } }
    }

    private fun opened() {
        startActivity(Intent(this, SafeRestoreActivity::class.java))
        finish()
    }

    private fun failedOpen(t: Throwable) {
        val msg = when (t) {
            is BackupService.UserMessage -> t.message ?: ""
            else -> getString(R.string.drive_restore_failed, t.message ?: t.javaClass.simpleName)
        }
        if (t !is BackupService.UserMessage) CrashLog.record("drive restore open", t)
        AlertDialog.Builder(this).setMessage(msg).setPositiveButton(R.string.ok, null).show()
    }

    /** Blocks the work thread on a dialog (recovery code / old passphrase), like the sign-in screen. */
    private fun ask(title: Int, message: String, hintRes: Int, password: Boolean): CharArray? {
        val latch = CountDownLatch(1)
        var out: CharArray? = null
        runOnUiThread {
            if (isFinishing || isDestroyed) { latch.countDown(); return@runOnUiThread }
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
            val e = EditText(this).apply {
                setHint(hintRes)
                inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                if (!password) { layoutDirection = View.LAYOUT_DIRECTION_LTR; textDirection = View.TEXT_DIRECTION_LTR }
                isSingleLine = true
            }
            col.addView(e)
            var answered = false
            AlertDialog.Builder(this).setTitle(title).setMessage(message).setView(col).setCancelable(false)
                .setPositiveButton(R.string.ok) { _, _ -> answered = true; out = e.text.toString().takeIf { it.isNotBlank() }?.toCharArray(); latch.countDown() }
                .setNegativeButton(R.string.cancel) { _, _ -> answered = true; latch.countDown() }
                .setOnDismissListener { if (!answered) latch.countDown() }
                .show()
        }
        latch.await()
        return out
    }

    private val recoveryUi = object : BackupService.RecoveryUi {
        override fun showNewCode(code: String): Boolean = false // a restore never makes a new code
        override fun askCode(wrongBefore: Boolean): CharArray? =
            ask(R.string.code_title, getString(if (wrongBefore) R.string.code_wrong_again else R.string.drive_code_needed), R.string.code_hint, password = false)
    }

    private val passphrase = BackupService.PassphraseProvider { wrong ->
        ask(R.string.passphrase_title, getString(if (wrong) R.string.drive_passphrase_wrong else R.string.drive_passphrase_needed), R.string.passphrase_hint, password = true)
    }

    // ---- debug: smoke screenshot «drive-restore-list» (no Google account on the emulator) ----

    private fun demo() {
        val now = System.currentTimeMillis()
        val h = 3600_000L
        email = "owner@gmail.com"
        backups = DriveRestore.sortNewest(listOf(
            DriveRestore.Backup("d1", "hz-p-1.bin", 3_400L shl 20, now - 2 * h, DriveRestore.Kind.SAFE, 6, "a1b2c3d4"),
            DriveRestore.Backup("d2", "hz-b-2.bin", 2_900L shl 20, now - 26 * h, DriveRestore.Kind.ACCOUNT, 5, "a1b2c3d4"),
            DriveRestore.Backup("d3", "hz-p-3.bin", 1_100L shl 20, now - 9 * 24 * h, DriveRestore.Kind.SAFE, 3, "99887766"),
        ))
        showList()
    }

    // ---- helpers ----

    private fun <T> work(label: String?, task: () -> T, done: (Result<T>) -> Unit) {
        busy?.dismiss()
        busy = if (label != null) AlertDialog.Builder(this).setMessage(label).setCancelable(false).show() else null
        Thread({
            val r = runCatching(task)
            runOnUiThread {
                busy?.dismiss(); busy = null
                if (!isFinishing && !isDestroyed) done(r)
            }
        }, "hamzad-drive-restore").start()
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GoldEdgeDrawable(radiusDp = 16f)
    }

    private fun pill(label: String, gold: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 15f
        gravity = Gravity.CENTER
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(22), dp(10), dp(22), dp(10))
        minHeight = dp(46)
        setTextColor(if (gold) getColor(R.color.hz_on_gold) else getColor(R.color.hz_gold))
        background = if (gold) com.velora.multiclone.GoldPillDrawable() else GoldEdgeDrawable(radiusDp = 23f, strokeDp = 1f)
        isClickable = true; isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun formatDate(at: Long): String = runCatching {
        val loc = android.icu.util.ULocale("fa_IR@calendar=persian")
        android.icu.text.DateFormat.getDateTimeInstance(android.icu.text.DateFormat.MEDIUM, android.icu.text.DateFormat.SHORT, loc)
            .format(java.util.Date(at))
    }.getOrElse { PersianDigits.toPersian(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(at))) }

    private fun text(s: CharSequence, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = sp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        textDirection = View.TEXT_DIRECTION_ANY_RTL
        setLineSpacing(0f, 1.2f)
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "HamzadDriveRestore"
        const val EXTRA_EMAIL = "drive_email"
        const val EXTRA_DEMO = "drive_demo"
        private const val REQ_CONSENT = 7201

        fun open(c: Context, email: String? = null) {
            c.startActivity(Intent(c, DriveRestoreActivity::class.java).apply {
                if (email != null) putExtra(EXTRA_EMAIL, email)
                if (c !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }
    }
}
