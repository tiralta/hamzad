package com.velora.multiclone.backup

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.velora.multiclone.BuildConfig
import com.velora.multiclone.GoldEdgeDrawable
import com.velora.multiclone.HzGold
import com.velora.multiclone.R
import com.velora.multiclone.core.PersianDigits
import com.velora.multiclone.core.backup.RestoreJob
import com.velora.multiclone.core.backup.TransferText
import com.velora.multiclone.forceRtl

/**
 * 0.2.38 (owner): «بازیابی از پشتیبان», copy by copy. After the password: every copy in the backup
 * (icon, name, size), all chosen; «شروع بازیابی». Then the overall progress on top (percent of
 * bytes, size, speed, time left) and each copy's own state (در صف / در حال بازیابی ۴۵٪ / انجام شد /
 * لغو شد / خطا). Tap a waiting copy: «بازیابی بعدی» or «لغو»; the copy being restored: «لغو».
 * Only shows [SafeRestoreRunner]'s state: leaving this screen never stops or restarts anything.
 */
class SafeRestoreActivity : AppCompatActivity() {
    private lateinit var box: LinearLayout
    private lateinit var head: LinearLayout
    private lateinit var list: LinearLayout
    private var shownPhase: RestoreJob.Phase? = null
    private var shownJobId: String? = null
    private val rows = HashMap<String, Row>()
    private var demo: RestoreJob? = null
    private var demoDownload: Pair<Long, Long>? = null

    // overall
    private var bigPercent: TextView? = null
    private var bar: ProgressBar? = null
    private var line1: TextView? = null
    private var line2: TextView? = null
    private var line3: TextView? = null
    private var startButton: TextView? = null

    private class Row(val root: View, val state: TextView, val bar: ProgressBar, val check: CheckBox)

    private val listener: () -> Unit = { if (!isFinishing && !isDestroyed) render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        forceRtl()
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        setTitle(R.string.safe_restore)
        box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GoldEdgeDrawable(radiusDp = 18f)
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(head, LinearLayout.LayoutParams(-1, -2))
        box.addView(list, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(box)
        })
        if (BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_DEMO, false)) demo = demoJob()
    }

    override fun onResume() {
        super.onResume()
        SafeRestoreRunner.addListener(listener)
        SafeRestoreRunner.resumeIfNeeded(this)
        render()
    }

    override fun onPause() {
        SafeRestoreRunner.removeListener(listener)
        super.onPause()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun job(): RestoreJob? = demo ?: SafeRestoreRunner.job(this)

    private fun render() {
        val j = job()
        if (j == null) { finish(); return }
        if (j.phase != shownPhase || j.id != shownJobId) {
            shownPhase = j.phase; shownJobId = j.id
            build(j)
        }
        update(j)
    }

    // ---- build (once per phase) ----

    private fun build(j: RestoreJob) {
        head.removeAllViews(); list.removeAllViews(); rows.clear()
        bigPercent = null; bar = null; line1 = null; line2 = null; line3 = null; startButton = null
        when (j.phase) {
            RestoreJob.Phase.DRAFT -> {
                val t = text(getString(R.string.safe_choose_copies), 17f, getColor(R.color.hz_gold), bold = true)
                head.addView(t); HzGold.goldText(t)
                line1 = text("", 13.5f, getColor(R.color.hz_text_dim)).also { head.addView(it, lp(4)) }
                head.addView(text(getString(R.string.safe_choose_note), 12.5f, getColor(R.color.hz_text_dim)), lp(4))
                val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                startButton = pill(getString(R.string.job_start), gold = true) { startPressed() }.also { buttons.addView(it) }
                buttons.addView(pill(getString(R.string.cancel), gold = false) { SafeRestoreRunner.dismiss(this); finish() },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
                head.addView(buttons, lp(12))
            }
            RestoreJob.Phase.RUNNING -> {
                val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                val t = text(getString(R.string.safe_restoring), 16f, Color.WHITE, bold = true)
                top.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
                bigPercent = text("", 22f, getColor(R.color.hz_gold), bold = true).also { top.addView(it) }
                head.addView(top)
                bar = progress(8).also { head.addView(it, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(10) }) }
                line1 = text("", 13.5f, Color.WHITE).also { head.addView(it, lp(10)) }
                line2 = text("", 13f, getColor(R.color.hz_text_dim)).also { head.addView(it, lp(2)) }
                line3 = text("", 13f, getColor(R.color.hz_gold_light)).also { head.addView(it, lp(2)) }
                head.addView(text(getString(R.string.job_background_note), 12f, getColor(R.color.hz_text_dim)), lp(8))
            }
            RestoreJob.Phase.FINISHED -> {
                val failed = j.count(RestoreJob.State.FAILED)
                val t = text(getString(if (failed == 0) R.string.job_restore_done else R.string.job_restore_done_errors), 17f, getColor(R.color.hz_gold), bold = true)
                head.addView(t); HzGold.goldText(t)
                line1 = text("", 13.5f, Color.WHITE).also { head.addView(it, lp(6)) }
                if (j.doneCopies > 0) addLoginList(j)
                head.addView(pill(getString(R.string.ok), gold = true) { SafeRestoreRunner.dismiss(this); finish() }, lp(12))
            }
        }
        val sorted = if (j.phase == RestoreJob.Phase.DRAFT) j.items.sortedBy { it.archiveIndex } else {
            val order = j.queueOrder()
            j.items.sortedWith(compareBy({ rank(it.state) }, { order.indexOf(it.key).let { i -> if (i < 0) Int.MAX_VALUE else i } }, { it.archiveIndex }))
        }
        for (i in sorted) list.addView(row(j, i), lp(8))
    }

    /**
     * 0.2.44 (owner): which restored copies may ask for one sign-in, and why (keys in the old phone's
     * chip, the old shared key, a key looked for in vain after the restore); or that all came back.
     */
    private fun addLoginList(j: RestoreJob) {
        addOldAppWarning()
        addLoginList2(j)
    }

    /**
     * 0.2.44 (owner 31 Dec: every restored copy was signed out ~40 min after the restore): the old
     * Hamzad still installed runs the SAME copies (same device identity, same saved sessions).
     * When both use one session, servers that rotate sessions see it twice and sign both out.
     */
    private fun addOldAppWarning() {
        if (demo != null || !RestoreSummary.oldAppInstalled(this)) return
        head.addView(text(getString(R.string.restore_old_app_warning), 13f, getColor(R.color.hz_gold), bold = true), lp(10))
        head.addView(pill(getString(R.string.restore_old_app_remove), gold = false) {
            runCatching {
                startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", RestoreSummary.OLD_APP, null)))
            }
        }, lp(6))
    }

    private fun addLoginList2(j: RestoreJob) {
        val risks = runCatching { if (demo != null) emptyList() else RestoreSummary.loginRisks(this) }.getOrDefault(emptyList())
        val done = j.items.filter { it.state == RestoreJob.State.DONE }
        val mine = risks.mapNotNull { (key, rs) ->
            val item = done.firstOrNull { "${it.packageName}@${it.targetSlot}" == key } ?: return@mapNotNull null
            item to rs
        }
        if (mine.isEmpty()) {
            head.addView(text(getString(R.string.restore_login_none), 12.5f, getColor(R.color.hz_text_dim)), lp(6))
            return
        }
        val t = text(getString(R.string.restore_login_title), 14f, getColor(R.color.hz_gold_light), bold = true)
        head.addView(t, lp(10))
        for ((item, rs) in mine) {
            val why = rs.joinToString("؛ ") { r ->
                getString(when (r) {
                    com.velora.multiclone.core.backup.LoginRisk.Reason.CHIP, com.velora.multiclone.core.backup.LoginRisk.Reason.FULL_RESTORE_OFF -> R.string.restore_login_chip
                    com.velora.multiclone.core.backup.LoginRisk.Reason.LEGACY -> R.string.restore_login_legacy
                    com.velora.multiclone.core.backup.LoginRisk.Reason.MISSING -> R.string.restore_login_missing
                    com.velora.multiclone.core.backup.LoginRisk.Reason.DUPLICATE -> R.string.restore_login_duplicate
                })
            }
            head.addView(text("• \u2068${item.name}\u2069: $why", 12.5f, Color.WHITE), lp(4))
        }
        head.addView(text(getString(R.string.restore_login_after), 12f, getColor(R.color.hz_text_dim)), lp(6))
    }

    private fun rank(s: RestoreJob.State) = when (s) {
        RestoreJob.State.COMMITTING, RestoreJob.State.RUNNING -> 0
        RestoreJob.State.QUEUED -> 1
        RestoreJob.State.DONE -> 2
        RestoreJob.State.FAILED -> 3
        RestoreJob.State.CANCELLED -> 4
        RestoreJob.State.SKIPPED -> 5
    }

    private fun row(j: RestoreJob, i: RestoreJob.Item): View {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minimumHeight = dp(60)
            background = GoldEdgeDrawable(radiusDp = 14f, strokeDp = 0.8f)
            isClickable = true; isFocusable = true
        }
        val icon = ImageView(this).apply { setImageDrawable(iconOf(i.packageName)) }
        r.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(i.name, 14.5f, Color.WHITE, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        val state = text("", 12.5f, getColor(R.color.hz_text_dim))
        col.addView(state)
        val pb = progress(4).apply { visibility = View.GONE }
        col.addView(pb, LinearLayout.LayoutParams(-1, dp(4)).apply { topMargin = dp(5) })
        r.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
        val check = CheckBox(this).apply {
            buttonTintList = ColorStateList.valueOf(getColor(R.color.hz_gold))
            isClickable = false; isFocusable = false
            visibility = if (j.phase == RestoreJob.Phase.DRAFT) View.VISIBLE else View.GONE
        }
        r.addView(check)
        r.setOnClickListener { tapped(i.key) }
        rows[i.key] = Row(r, state, pb, check)
        return r
    }

    // ---- update (every change) ----

    private fun update(j: RestoreJob) {
        when (j.phase) {
            RestoreJob.Phase.DRAFT -> {
                val chosen = j.items.filter { it.selected && !it.appMissing }
                line1?.text = getString(R.string.job_chosen, PersianDigits.toPersian(chosen.size), TransferText.size(chosen.sumOf { it.bytes }))
                startButton?.alpha = if (chosen.isEmpty()) 0.4f else 1f
            }
            RestoreJob.Phase.RUNNING -> {
                val p = SafeRestoreRunner.rate.permille(j.doneBytes, j.totalBytes)
                bigPercent?.text = TransferText.percent(p)
                bar?.progress = p
                line1?.text = listOfNotNull(
                    if (j.totalBytes > 0) TransferText.ofTotal(j.doneBytes, j.totalBytes) else null,
                    TransferText.speed(SafeRestoreRunner.rate.bytesPerSecond),
                ).joinToString(" · ")
                line2?.text = listOfNotNull(TransferText.copies(j.doneCopies, j.totalCopies),
                    TransferText.timeLeft(SafeRestoreRunner.rate.etaSeconds())).joinToString(" · ")
                // 0.2.39: a Drive restore still downloading its file says so (the copies follow it)
                val dl = demoDownload ?: SafeRestoreRunner.driveProgress(this)
                line3?.text = listOfNotNull(
                    j.current?.let { getString(R.string.job_now, it.name) },
                    dl?.let { (d, t) -> getString(R.string.job_downloading,
                        if (t > 0) TransferText.percent((d * 1000 / t).toInt()) + " · " + TransferText.ofTotal(d, t) else TransferText.size(d)) },
                ).joinToString("\n")
            }
            RestoreJob.Phase.FINISHED -> {
                line1?.text = listOfNotNull(
                    getString(R.string.job_result_done, PersianDigits.toPersian(j.doneCopies)),
                    j.count(RestoreJob.State.CANCELLED).takeIf { it > 0 }?.let { getString(R.string.job_result_cancelled, PersianDigits.toPersian(it)) },
                    j.count(RestoreJob.State.FAILED).takeIf { it > 0 }?.let { getString(R.string.job_result_failed, PersianDigits.toPersian(it)) },
                ).joinToString("\n")
            }
        }
        for (i in j.items) {
            val r = rows[i.key] ?: continue
            r.check.isChecked = i.selected && !i.appMissing
            r.root.alpha = when {
                j.phase == RestoreJob.Phase.DRAFT && (i.appMissing || !i.selected) -> 0.5f
                i.state == RestoreJob.State.CANCELLED || i.state == RestoreJob.State.SKIPPED -> 0.5f
                else -> 1f
            }
            r.state.text = stateText(j, i)
            r.state.setTextColor(getColor(when (i.state) {
                RestoreJob.State.DONE -> if (j.phase == RestoreJob.Phase.DRAFT) R.color.hz_text_dim else R.color.hz_gold_light
                RestoreJob.State.FAILED -> R.color.hz_text_dim
                else -> R.color.hz_text_dim
            }))
            val showBar = j.phase == RestoreJob.Phase.RUNNING && (i.state == RestoreJob.State.RUNNING || i.state == RestoreJob.State.COMMITTING)
            r.bar.visibility = if (showBar) View.VISIBLE else View.GONE
            if (showBar) r.bar.progress = if (i.bytes > 0) (i.doneBytes * 1000 / i.bytes).toInt().coerceIn(0, 1000) else 0
        }
        // a copy finished or started: its row moves (running on top, then the queue)
        if (j.phase == RestoreJob.Phase.RUNNING && orderChanged(j)) build(j).also { update(j) }
    }

    private var lastOrder: List<String> = emptyList()
    private fun orderChanged(j: RestoreJob): Boolean {
        val now = j.items.sortedWith(compareBy({ rank(it.state) }, { j.queueOrder().indexOf(it.key).let { i -> if (i < 0) Int.MAX_VALUE else i } }, { it.archiveIndex })).map { it.key }
        if (now == lastOrder) return false
        val first = lastOrder.isEmpty()
        lastOrder = now
        return !first
    }

    private fun stateText(j: RestoreJob, i: RestoreJob.Item): String {
        val size = TransferText.size(i.bytes)
        if (j.phase == RestoreJob.Phase.DRAFT) return when {
            i.appMissing && i.error == "no_slot" -> size + " · " + getString(R.string.job_state_no_slot)
            i.appMissing -> size + " · " + getString(R.string.job_state_app_missing)
            i.matched && i.replace -> size + " · " + getString(R.string.job_state_into, i.name)
            i.matched -> size + " · " + getString(R.string.job_state_new_beside)
            else -> size
        }
        return when (i.state) {
            RestoreJob.State.QUEUED -> getString(R.string.job_state_queued) + " · " + size
            RestoreJob.State.RUNNING -> getString(R.string.job_state_running,
                TransferText.percent(if (i.bytes > 0) (i.doneBytes * 1000 / i.bytes).toInt() else 0)) + " · " + size
            RestoreJob.State.COMMITTING -> getString(R.string.job_state_committing)
            RestoreJob.State.DONE -> getString(R.string.job_state_done) + " · " + size
            RestoreJob.State.CANCELLED -> getString(R.string.job_state_cancelled)
            RestoreJob.State.FAILED -> getString(R.string.job_state_failed) + (i.error?.let { " · " + errorText(it) } ?: "")
            RestoreJob.State.SKIPPED -> if (i.appMissing) getString(R.string.job_state_app_missing) else getString(R.string.job_state_skipped)
        }
    }

    private fun errorText(e: String) = when (e) {
        "no_slot" -> getString(R.string.job_state_no_slot)
        "key", "open" -> getString(R.string.job_err_open)
        "drive" -> getString(R.string.job_err_drive)
        "drive_consent" -> getString(R.string.job_err_drive_consent)
        else -> e.take(80)
    }

    private fun tapped(key: String) {
        val j = job() ?: return
        val i = j.item(key) ?: return
        when (j.phase) {
            RestoreJob.Phase.DRAFT -> {
                if (i.appMissing) { toast(getString(if (i.error == "no_slot") R.string.job_state_no_slot else R.string.job_state_app_missing)); return }
                if (demo != null) { j.select(key, !i.selected); update(j) } else SafeRestoreRunner.select(this, key, !i.selected)
            }
            RestoreJob.Phase.RUNNING -> when (i.state) {
                RestoreJob.State.QUEUED -> { AlertDialog.Builder(this)
                    .setTitle(i.name)
                    .setItems(arrayOf(getString(R.string.job_restore_next), getString(R.string.job_cancel_copy))) { _, w ->
                        if (w == 0) SafeRestoreRunner.restoreNext(this, key) else SafeRestoreRunner.cancelCopy(this, key)
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show().window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL }
                RestoreJob.State.RUNNING -> { AlertDialog.Builder(this)
                    .setTitle(i.name)
                    .setMessage(R.string.job_cancel_running_text)
                    .setPositiveButton(R.string.job_cancel_copy) { _, _ -> SafeRestoreRunner.cancelCopy(this, key) }
                    .setNegativeButton(R.string.cancel, null)
                    .show().window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL }
                else -> Unit
            }
            RestoreJob.Phase.FINISHED -> Unit
        }
    }

    // ---- 0.2.46: copies already on the phone ----

    /** «شروع بازیابی»: copies that are already on the phone are asked about first, then the job starts. */
    private fun startPressed() {
        if (demo != null) return
        val j = SafeRestoreRunner.job(this) ?: return
        val pending = j.matchedSelected()
        if (pending.isEmpty()) { doStart(); return }
        Thread({
            val names = runCatching {
                BackupService.listClones(applicationContext).associate { "${it.packageName}@${it.slot}" to it.displayName }
            }.getOrDefault(emptyMap())
            runOnUiThread { if (!isFinishing && !isDestroyed) askMatch(pending.map { it.key }.toMutableList(), names) }
        }, "hamzad-restore-match").start()
    }

    private fun doStart() {
        if (!SafeRestoreRunner.start(this)) toast(getString(R.string.job_busy))
    }

    /**
     * «جایگزینی اطلاعات نسخه‌های موجود» (default) / «ساخت نسخهٔ جدید» / «رد کردن», with «برای همه»
     * (on: the choice is for every listed copy; off: for the first one, then the next is asked).
     */
    private fun askMatch(keys: MutableList<String>, names: Map<String, String>) {
        val j = SafeRestoreRunner.job(this) ?: return
        val items = keys.mapNotNull { j.item(it) }.filter { it.selected && it.matched }
        if (items.isEmpty()) { doStart(); return }
        fun phoneName(i: RestoreJob.Item) = names["${i.packageName}@${i.matchSlot}"] ?: i.name
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), dp(4)); layoutDirection = View.LAYOUT_DIRECTION_RTL }
        box.addView(text(getString(R.string.match_intro), 14f, Color.WHITE))
        for (i in items) box.addView(text(getString(R.string.match_row, i.name, phoneName(i)), 13.5f, getColor(R.color.hz_gold_light)), lp(6))
        box.addView(text(getString(R.string.match_note), 12.5f, getColor(R.color.hz_text_dim)), lp(10))
        val forWhom = text("", 12.5f, getColor(R.color.hz_gold)).apply { visibility = View.GONE }
        val all = CheckBox(this).apply {
            text = getString(R.string.match_for_all)
            isChecked = true
            setTextColor(Color.WHITE)
            buttonTintList = ColorStateList.valueOf(getColor(R.color.hz_gold))
            visibility = if (items.size > 1) View.VISIBLE else View.GONE
            setOnCheckedChangeListener { _, on ->
                forWhom.visibility = if (on) View.GONE else View.VISIBLE
                forWhom.text = getString(R.string.match_for_one, items[0].name)
            }
        }
        box.addView(all, lp(8)); box.addView(forWhom, lp(2))
        fun targets() = if (all.isChecked || items.size == 1) items else listOf(items[0])
        fun next(done: List<RestoreJob.Item>) {
            keys.removeAll(done.map { it.key }.toSet())
            askMatch(keys, names)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.match_title)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.match_replace) { _, _ ->
                val t = targets(); for (i in t) SafeRestoreRunner.setReplace(this, i.key, true); next(t)
            }
            .setNeutralButton(R.string.match_new) { _, _ ->
                val t = targets()
                val noSlot = t.filter { !SafeRestoreRunner.setReplace(this, it.key, false) }
                if (noSlot.isNotEmpty()) toast(getString(R.string.match_no_slot, noSlot.joinToString("، ") { it.name }))
                next(t - noSlot.toSet())
            }
            .setNegativeButton(R.string.match_skip) { _, _ ->
                val t = targets(); for (i in t) SafeRestoreRunner.select(this, i.key, false); next(t)
            }
            .show().window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    // ---- helpers ----

    private fun iconOf(pkg: String): Drawable? =
        runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull() ?: getDrawable(R.mipmap.ic_launcher)

    private fun progress(heightDp: Int) = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1000
        isIndeterminate = false
        progressTintList = ColorStateList.valueOf(getColor(R.color.hz_gold))
        progressBackgroundTintList = ColorStateList.valueOf(Color.argb(70, 217, 181, 102))
        minimumHeight = dp(heightDp)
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
    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show()

    /** Debug builds only (smoke screenshot «restore_progress»): a restore half-way, nothing real. */
    private fun demoJob(): RestoreJob {
        fun e(pkg: String, slot: Int, name: String, mb: Long) = RestoreJob.Companion.Entry("$pkg@$slot", pkg, name, mb shl 20, slot, false)
        val j = RestoreJob.draft("demo", 0, listOf(
            e("org.telegram.messenger", 0, "تلگرام ۱", 820), e("org.telegram.messenger", 1, "تلگرام کار", 640),
            e("com.whatsapp", 0, "واتس‌اپ ۱", 1200), e("com.instagram.android", 0, "اینستاگرام ۱", 410),
            e("com.google.android.youtube", 0, "یوتیوب ۱", 380),
        ))
        if (intent.getStringExtra(EXTRA_DEMO_PHASE) == "draft") return j
        // 0.2.39: a Drive restore half-way through its download
        if (intent.getStringExtra(EXTRA_DEMO_PHASE) == "drive") demoDownload = (1_900L shl 20) to (3_400L shl 20)
        j.start()
        val a = j.next()!!; j.markRunning(a); j.markCommitting(a, 0); j.markDone(a)
        j.restoreNext("com.whatsapp@0")
        val b = j.next()!!; j.markRunning(b); j.progress(b, 540L shl 20)
        j.cancel("com.google.android.youtube@0")
        val now = android.os.SystemClock.elapsedRealtime()
        SafeRestoreRunner.rate.reset()
        SafeRestoreRunner.rate.sample(now - 2000, j.doneBytes - (30L shl 20), j.totalBytes)
        SafeRestoreRunner.rate.sample(now, j.doneBytes, j.totalBytes)
        return j
    }

    companion object {
        /** Debug builds only: show a made-up restore (screenshots). */
        const val EXTRA_DEMO = "demo"
        const val EXTRA_DEMO_PHASE = "demo_phase"
    }
}
