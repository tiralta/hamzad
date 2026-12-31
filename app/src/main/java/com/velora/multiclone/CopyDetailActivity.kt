package com.velora.multiclone

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import com.velora.multiclone.core.Clone
import com.velora.multiclone.core.CloneIdentity
import com.velora.multiclone.core.PersianDigits
import com.velora.multiclone.core.StorageSize
import top.niunaijun.blackbox.core.softks.FullRestore

/**
 * «جزئیات همزاد» (0.2.4, design/mockups/ui-detail-dark.png): one copy — its icon and number, its
 * name («تغییر نام»), «اجرا», and «تنظیمات نسخه»: Google services (the app-wide setting of
 * 0.2.3, applied to every copy from its next start), notifications (Hamzad's own Android
 * notification setting: every copy posts as Hamzad), «بازگردانی کامل حساب» (per copy, off by
 * default: the copy's keys in Hamzad's software keystore and in the backup), home-screen shortcut, storage used,
 * «حذف نسخه». Bottom bar: همزاد (back to the list) · تنظیمات (settings menu) · راهنما (About).
 */
class CopyDetailActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_PKG = "pkg"
        const val EXTRA_SLOT = "slot"
    }

    private var clone: Clone? = null
    private lateinit var name: TextView
    private lateinit var google: HzSwitch
    private lateinit var notifications: HzSwitch
    private lateinit var fullRestore: HzSwitch
    private lateinit var capture: HzSwitch
    private lateinit var vpnOnly: HzSwitch
    private lateinit var storage: TextView
    private var binding = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        forceRtl()
        window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        setContentView(R.layout.activity_copy_detail)
        glassLook()
        val pkg = intent.getStringExtra(EXTRA_PKG)
        val slot = intent.getIntExtra(EXTRA_SLOT, -1)
        if (pkg.isNullOrEmpty() || slot < 0) { finish(); return }
        // Shown at once from what the phone knows; the engine's copy (its name) follows.
        clone = Clone(pkg, slot, Engine.appLabel(this, pkg))

        findViewById<View>(R.id.detail_glow).background = RadialGlowDrawable(Color.argb(150, 170, 128, 48))
        name = findViewById(R.id.detail_name)
        google = findViewById(R.id.detail_google)
        notifications = findViewById(R.id.detail_notifications)
        fullRestore = findViewById(R.id.detail_full_restore)
        vpnOnly = findViewById(R.id.detail_vpn_only)
        storage = findViewById(R.id.detail_storage)

        findViewById<ImageView>(R.id.detail_icon).setImageDrawable(
            runCatching { packageManager.getApplicationIcon(pkg) }.getOrElse { getDrawable(R.mipmap.ic_launcher) }
        )
        findViewById<TextView>(R.id.detail_badge).apply {
            text = PersianDigits.toPersian(slot + 1)
            contentDescription = getString(R.string.badge_content, PersianDigits.toPersian(slot + 1))
        }
        bindName()
        bindColor()
        bindPin()

        findViewById<View>(R.id.detail_name_row).setOnClickListener {
            clone?.let { c -> CloneActions.rename(this, c) { renamed -> if (renamed != null) { clone = renamed; bindName() } } }
        }
        findViewById<View>(R.id.detail_pin_row).setOnClickListener {
            clone?.let { c -> CloneActions.togglePin(this, c) { bindPin() } }
        }
        findViewById<View>(R.id.detail_color_row).setOnClickListener {
            clone?.let { c -> CloneActions.pickColor(this, c) { bindColor() } }
        }
        findViewById<View>(R.id.detail_run).setOnClickListener { clone?.let { CloneActions.launch(this, it) } }
        findViewById<View>(R.id.detail_google_row).setOnClickListener { google.toggle() }
        google.setOnCheckedChangeListener { _, checked ->
            if (!binding && checked != Settings.googleServices(this)) SettingsMenu.toggleGoogle(this)
        }
        findViewById<View>(R.id.detail_notifications_row).setOnClickListener { openNotificationSettings() }
        notifications.setOnCheckedChangeListener { _, _ ->
            if (!binding) { openNotificationSettings(); bindSwitches() }
        }
        val frRow = findViewById<View>(R.id.detail_full_restore_row)
        val moveRows = listOf(findViewById<View>(R.id.detail_capture_row), findViewById<View>(R.id.detail_rekey_row))
        val advanced = findViewById<TextView>(R.id.detail_advanced)
        fun bindAdvanced() {
            advanced.text = getString(R.string.detail_advanced) + if (frRow.visibility == View.VISIBLE) "  ▴" else "  ▾"
        }
        bindAdvanced()
        findViewById<View>(R.id.detail_advanced_row).setOnClickListener {
            frRow.visibility = if (frRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            moveRows.forEach { it.visibility = frRow.visibility }
            if (frRow.visibility == View.VISIBLE) bindKeys()
            bindAdvanced()
        }
        // 0.2.21 (owner): a guest sees no backup setting («بازگردانی کامل حساب» is about backups)
        val bp = com.velora.multiclone.backup.BackupPrefs
        if (!com.velora.multiclone.core.SignInScreen.copyBackupSettings(bp.guest(this), bp.account(this) != null)) {
            findViewById<View>(R.id.detail_advanced_row).visibility = View.GONE
            frRow.visibility = View.GONE
        }
        frRow.setOnClickListener { fullRestore.toggle() }
        // bridge 0.2.36d: keys in the phone's chip, before the move to Tiralta Hamzad
        capture = findViewById(R.id.detail_capture)
        findViewById<View>(R.id.detail_capture_row).setOnClickListener { capture.toggle() }
        capture.setOnCheckedChangeListener { _, checked -> if (!binding) onCapture(checked) }
        findViewById<View>(R.id.detail_rekey_row).setOnClickListener { confirmRekey() }
        // 0.2.30: «فقط با VPN» is its own page; the switch here only shows the state
        vpnOnly.isClickable = false
        vpnOnly.isFocusable = false
        vpnOnly.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        findViewById<View>(R.id.detail_vpn_only_row).apply {
            contentDescription = getString(R.string.vpn_rule_open)
            setOnClickListener {
                startActivity(
                    Intent(this@CopyDetailActivity, VpnRuleActivity::class.java)
                        .putExtra(VpnRuleActivity.EXTRA_PKG, pkg)
                        .putExtra(VpnRuleActivity.EXTRA_SLOT, slot)
                        .putExtra(VpnRuleActivity.EXTRA_LABEL, clone?.displayName ?: pkg)
                )
            }
        }
        fullRestore.setOnCheckedChangeListener { _, checked -> if (!binding) onFullRestore(pkg, slot, checked) }
        findViewById<View>(R.id.detail_shortcut).setOnClickListener { clone?.let { CloneActions.addShortcut(this, it) } }
        findViewById<View>(R.id.detail_delete).setOnClickListener {
            clone?.let { c -> CloneActions.confirmDelete(this, c) { deleted -> if (deleted) finish() } }
        }
        findViewById<View>(R.id.nav_home).setOnClickListener { finish() }
        findViewById<View>(R.id.nav_settings).setOnClickListener { v -> SettingsMenu.show(this, v) { bindSwitches() } }
        findViewById<View>(R.id.nav_help).setOnClickListener { startActivity(Intent(this, AboutActivity::class.java)) }
        loadCopy(pkg, slot)
    }

    override fun onResume() {
        super.onResume()
        bindSwitches()
    }

    /**
     * 0.2.32 glass look (owner mockup): the gold art behind, every row a glass panel, «اجرا» the
     * metallic gold pill, the bottom bar a floating glass pill; presses are liquid (GlassFx).
     */
    private fun glassLook() {
        window.setBackgroundDrawable(HomeBackdropDrawable(resources).also { it.dim = 20 })
        window.statusBarColor = Color.TRANSPARENT
        GlassFx.install(this)
        HzGold.goldText(findViewById(R.id.detail_title))
        listOf(R.id.detail_name_row, R.id.detail_color_row, R.id.detail_pin_row, R.id.detail_google_row,
            R.id.detail_notifications_row, R.id.detail_vpn_only_row, R.id.detail_advanced_row, R.id.detail_full_restore_row, R.id.detail_capture_row, R.id.detail_rekey_row,
            R.id.detail_shortcut, R.id.detail_storage_row, R.id.detail_delete).forEach { id ->
            findViewById<View>(id)?.background = GoldEdgeDrawable(radiusDp = 20f, strokeDp = 1f, edgeAlpha = 210, shadowDp = 0f)
        }
        findViewById<View>(R.id.detail_run).background = GoldPillDrawable()
        findViewById<View>(R.id.detail_nav).apply {
            background = GoldEdgeDrawable(radiusDp = 32f, strokeDp = 1.2f, fillTop = Color.argb(235, 30, 27, 21), fillBottom = Color.argb(245, 10, 9, 8), shadowDp = 0f)
            (layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.setMargins(HzGold.dp(16f).toInt(), HzGold.dp(4f).toInt(), HzGold.dp(16f).toInt(), HzGold.dp(10f).toInt())
                lp.height = HzGold.dp(66f).toInt()
                layoutParams = lp
            }
        }
        (findViewById<android.view.ViewGroup>(R.id.nav_home).getChildAt(0) as? android.widget.FrameLayout)?.let { pill ->
            pill.background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#FFFBE7A8"), Color.parseColor("#FFE2B65A"), Color.parseColor("#FFB57A22"))).apply { cornerRadius = HzGold.dp(15f) }
            (pill.getChildAt(0) as? ImageView)?.setColorFilter(getColor(R.color.hz_on_gold))
        }
        listOf(R.id.nav_home, R.id.nav_settings, R.id.nav_help).forEach { LiquidPress.attach(findViewById(it), depth = 1.1f) }
    }

    private fun bindName() {
        name.text = clone?.displayName ?: ""
    }

    /** «سنجاق» row: pin or unpin, the icon dimmed when not pinned. */
    private fun bindPin() {
        val c = clone ?: return
        val pinned = CloneLook.isPinned(c)
        findViewById<TextView>(R.id.detail_pin_text).setText(if (pinned) R.string.unpin_detail else R.string.pin_detail)
        findViewById<View>(R.id.detail_pin_icon).alpha = if (pinned) 1f else 0.45f
    }

    /** Clone identity: the number badge and the «رنگ نسخه» swatch in the copy's accent color. */
    private fun bindColor() {
        val c = clone ?: return
        val color = CloneLook.color(c)
        findViewById<TextView>(R.id.detail_badge).apply {
            background = background.mutate().also { it.setTint(color) }
            setTextColor(CloneIdentity.ON_ACCENT)
        }
        findViewById<View>(R.id.detail_color_swatch).apply {
            background = background.mutate().also { it.setTint(color) }
        }
    }

    private fun bindSwitches() {
        binding = true
        google.isChecked = Settings.googleServices(this)
        notifications.isChecked = NotificationManagerCompat.from(this).areNotificationsEnabled()
        clone?.let { fullRestore.isChecked = FullRestore.isOn(it.slot, it.packageName) }
        clone?.let { c ->
            val src = top.niunaijun.blackbox.core.VpnOnly.source(c.slot, c.packageName)
            val on = src != top.niunaijun.blackbox.core.VpnOnly.SRC_NONE
            vpnOnly.isChecked = on
            val rule = findViewById<TextView>(R.id.detail_vpn_rule)
            if (on) {
                val sum = VpnRuleActivity.summary(this, top.niunaijun.blackbox.core.VpnOnly.effectiveText(c.slot, c.packageName))
                rule.text = if (src == top.niunaijun.blackbox.core.VpnOnly.SRC_PKG) getString(R.string.vpn_rule_from_all, sum) else sum
                rule.visibility = View.VISIBLE
            } else if (top.niunaijun.blackbox.core.VpnOnly.isOptedOut(c.slot, c.packageName) && top.niunaijun.blackbox.core.VpnOnly.isPkgOn(c.packageName)) {
                rule.text = getString(R.string.vpn_only_excluded_short)
                rule.visibility = View.VISIBLE
            } else {
                rule.visibility = View.GONE
            }
            findViewById<View>(R.id.detail_vpn_only_row).contentDescription =
                getString(R.string.vpn_rule_open) + "، " + (if (on) rule.text else getString(R.string.vpn_rule_off_state))
        }
        binding = false
    }

    /** bridge 0.2.36d: this copy's chip-key state under «ساخت دوباره‌ی کلیدهای ورود», and the «ضبط کلید» switch. */
    private fun bindKeys() {
        val c = clone ?: return
        Thread({
            val st = runCatching { com.velora.multiclone.backup.KeyMove.status(listOf(c)).first() }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed || st == null) return@runOnUiThread
                binding = true
                capture.isChecked = st.capturing
                binding = false
                findViewById<TextView>(R.id.detail_rekey_desc).text =
                    keyStatusText(this, st) + "\n" + getString(R.string.detail_rekey_desc)
            }
        }, "hamzad-keys").start()
    }

    private fun onCapture(on: Boolean) {
        val c = clone ?: return
        Thread({
            val ok = runCatching { com.velora.multiclone.backup.KeyMove.setCapture(c, on) }
                .onFailure { CrashLog.record("capture ${c.packageName}@${c.slot}=$on", it) }.isSuccess
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(this, when {
                    !ok -> getString(R.string.full_restore_failed)
                    on -> getString(R.string.capture_on, c.displayName)
                    else -> getString(R.string.capture_off)
                }, Toast.LENGTH_LONG).show()
                bindSwitches()
                bindKeys()
            }
        }, "hamzad-capture").start()
    }

    private fun confirmRekey() {
        val c = clone ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.rekey_confirm_title)
            .setMessage(getString(R.string.rekey_confirm_message, c.displayName))
            .setPositiveButton(R.string.rekey_do) { _, _ ->
                Thread({
                    val ok = runCatching { com.velora.multiclone.backup.KeyMove.rekey(c) }
                        .onFailure { CrashLog.record("rekey ${c.packageName}@${c.slot}", it) }.isSuccess
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this, if (ok) getString(R.string.rekey_done, c.displayName) else getString(R.string.rekey_failed), Toast.LENGTH_LONG).show()
                        bindSwitches()
                        bindKeys()
                    }
                }, "hamzad-rekey").start()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** «بازگردانی کامل حساب» (on by default): turning it off for this copy asks first; on again does not. */
    private fun onFullRestore(pkg: String, slot: Int, on: Boolean) {
        val label = clone?.displayName ?: pkg
        if (on) {
            saveFullRestore(pkg, slot, true) { ok ->
                Toast.makeText(
                    this, if (ok) getString(R.string.full_restore_on, label) else getString(R.string.full_restore_failed),
                    Toast.LENGTH_LONG,
                ).show()
            }
            return
        }
        var confirmed = false
        AlertDialog.Builder(this)
            .setTitle(R.string.full_restore_off_confirm_title)
            .setMessage(getString(R.string.full_restore_off_confirm_message, label))
            .setPositiveButton(R.string.full_restore_turn_off) { _, _ ->
                confirmed = true
                saveFullRestore(pkg, slot, false) { ok ->
                    Toast.makeText(this, if (ok) R.string.full_restore_off else R.string.full_restore_failed, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { if (!confirmed) bindSwitches() }
            .show()
    }

    private fun saveFullRestore(pkg: String, slot: Int, on: Boolean, done: (Boolean) -> Unit) {
        Thread({
            val ok = runCatching { FullRestore.setOn(slot, pkg, on) }
                .onFailure { CrashLog.record("full restore $pkg@$slot=$on", it) }.isSuccess
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                bindSwitches()
                done(ok)
            }
        }, "hamzad-full-restore").start()
    }

    /** The copy as the engine lists it (its custom name); gone = say so and close. */
    private fun loadCopy(pkg: String, slot: Int) {
        Engine.read({ Engine.listClones(applicationContext).firstOrNull { it.packageName == pkg && it.slot == slot } }) { result ->
            if (isFinishing || isDestroyed) return@read
            result.onSuccess { found ->
                if (found == null) {
                    Toast.makeText(this, R.string.clone_missing, Toast.LENGTH_LONG).show(); finish(); return@read
                }
                clone = found
                bindName()
                bindColor()
                loadStorage(found)
            }
            // A list error leaves the default name; actions still go through the engine's checks.
        }
    }

    private fun loadStorage(c: Clone) {
        Thread({
            val bytes = CloneStatus.storageBytes(c)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                storage.text = if (bytes == null) getString(R.string.detail_storage_loading)
                else getString(R.string.detail_storage, StorageSize.format(bytes))
            }
        }, "hamzad-storage").start()
    }

    /** Copies post notifications as Hamzad, so this is Hamzad's own Android notification page. */
    private fun openNotificationSettings() {
        Toast.makeText(this, R.string.notifications_hint, Toast.LENGTH_LONG).show()
        val intent = if (Build.VERSION.SDK_INT >= 26) {
            Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(AndroidSettings.EXTRA_APP_PACKAGE, packageName)
        } else {
            Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", packageName, null))
        }
        runCatching { startActivity(intent) }
    }
}

/** bridge 0.2.36d: one line about a copy's keys in the phone's chip («ضبط کلید» / «ساخت دوباره‌ی کلیدهای ورود»). */
fun keyStatusText(ctx: android.content.Context, st: com.velora.multiclone.backup.KeyMove.Status): String {
    val parts = ArrayList<String>()
    if (st.own > 0) parts += ctx.getString(R.string.hw_own, PersianDigits.toPersian(st.own))
    if (st.legacy.isNotEmpty()) parts += ctx.getString(R.string.hw_legacy)
    else if (st.maybeLegacy) parts += ctx.getString(R.string.hw_maybe)
    if (parts.isEmpty()) parts += ctx.getString(R.string.hw_none)
    if (st.capturing) parts += ctx.getString(R.string.hw_capturing)
    if (st.recorded > 0) parts += ctx.getString(R.string.hw_recorded, PersianDigits.toPersian(st.recorded))
    return parts.joinToString("، ")
}
