package com.velora.multiclone

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.velora.multiclone.core.AppEvent
import com.velora.multiclone.core.ErrorReport
import com.velora.multiclone.core.HomeRules

/**
 * Home screen (0.2.8, design/mockups/hamzad-home-v2.png). Everything on it is real:
 * - stats: launchable apps that can be copied, number of copies, storage used by all copies;
 * - «ساخت کلون جدید» = pick an app; «کلون‌های من» = up to four copies, «مشاهده همه» = all;
 * - card: «اجرا», «مدیریت» (copy detail), ⋮ («تغییر نام» / «میانبر» / «حذف»), long-press = rename;
 * - 0.2.23: long-press + drag reorders the grid (saved), a copy dropped on another makes a folder;
 *   long-press without moving opens the copy's sheet; folders open as a sheet;
 * - tools: تنظیمات پیشرفته, آمار و گزارش‌ها, پاکسازی و مدیریت فضا, امنیت و حریم خصوصی;
 * - bottom bar: اعلان‌ها (in-app events, unread badge), خانه, پروفایل (= درباره); crown = درباره;
 * - ☰ = drawer with the less-used tools; the bottom bar has the everyday places (0.2.29).
 * A list that could not be read shows the error + «تلاش دوباره» + «گزارش خطا», never "no copies".
 */
class MainActivity : AppCompatActivity() {
    private lateinit var list: RecyclerView
    private lateinit var empty: View
    private lateinit var loading: View
    private lateinit var listError: View
    private lateinit var drawer: DrawerLayout
    private lateinit var statInstalled: TextView
    private lateinit var statCopies: TextView
    private lateinit var statStorage: TextView
    private lateinit var badge: TextView
    private lateinit var seeAll: View
    private var drawerNotifications: View? = null
    // 0.2.23 «مدیریت کلون‌ها»: the grid keeps the user's order and folders (HomeGrid.kt)
    private val adapter by lazy { HomeGridAdapter(this, changed = { refresh() }, busy = { loading.visibility = View.VISIBLE }, tiles = true) }
    private lateinit var blob: NavBlobView
    private var refreshGen = 0
    private var asking = false
    /** 0.2.50: the messenger-style home («ظاهر صفحهٔ اصلی: تلگرامی», default) instead of the 0.2.32 grid. */
    private var tg = false
    private var tgHome: TgHome? = null
    /** The drawer's side: the old home's «بیشتر» drawer is on the left; the new home's ☰ drawer on the start side (right). */
    private val drawerSide: Int get() = if (tg) androidx.core.view.GravityCompat.START else Gravity.LEFT

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        forceRtl()
        tg = HomeStyle.isTelegram(this, intent)
        if (!tg) {
            window.setBackgroundDrawable(HomeBackdropDrawable(resources))
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.BLACK
            GlassFx.install(this)
            window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        }
        setContentView(if (tg) R.layout.activity_main_tg else R.layout.activity_main)
        // 0.2.9 final: «بازگردانی کامل حساب» on for every existing copy, once (flag files only)
        Thread({ runCatching { com.velora.multiclone.backup.BackupService.migrateFullRestoreDefault(applicationContext) } }, "hamzad-fr-default").start()
        if (savedInstanceState == null) offerBackupSignInOnce()
        // 0.2.22 «پشتیبان رمزدار»: first start after a reinstall with a backup found -> offer to restore
        if (savedInstanceState == null) runCatching { com.velora.multiclone.backup.SafeRestoreOffer.maybeOffer(this) }
            .onFailure { CrashLog.record("safe restore offer", it) }
        drawer = findViewById(R.id.main_root)
        // DrawerLayout paints the status bar itself (theme colour); the mockup shows the art there.
        drawer.setStatusBarBackgroundColor(if (tg) getColor(R.color.tg_bar) else Color.TRANSPARENT)
        drawer.setScrimColor(Color.argb(if (tg) 120 else 170, 0, 0, 0))
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        loading = findViewById(R.id.loading)
        listError = findViewById(R.id.list_error)
        statInstalled = findViewById(R.id.stat_installed)
        statCopies = findViewById(R.id.stat_copies)
        statStorage = findViewById(R.id.stat_storage)
        badge = findViewById(R.id.nav_badge)
        seeAll = findViewById(R.id.see_all)

        if (tg) {
            tgHome = TgHome(this, changed = { refresh() }, openDrawer = { drawer.openDrawer(drawerSide) }).also {
                it.setup(); it.styleWindow()
            }
        } else {
            list.layoutManager = GridLayoutManager(this, 3)
            list.adapter = adapter
            list.isNestedScrollingEnabled = false
            // long-press + drag: move a card anywhere, or onto another to make a folder (0.2.23)
            HomeDrag(adapter, findViewById(R.id.home_scroll)).attach(list)
            styleViews()
        }

        findViewById<View>(R.id.list_retry).setOnClickListener { refresh() }
        findViewById<View>(R.id.list_report).setOnClickListener { ReportDialog.open(this) }
        // 0.2.38: a fresh install has no copies; restoring a backup must be one tap away
        findViewById<View>(R.id.empty_restore).setOnClickListener {
            startActivity(Intent(this, com.velora.multiclone.backup.SafeBackupActivity::class.java)
                .putExtra(com.velora.multiclone.backup.SafeBackupActivity.EXTRA_RESTORE, true))
        }
        seeAll.setOnClickListener { open(CopiesActivity::class.java) }
        if (!tg) classicListeners()
        buildDrawer()
        if (intent?.getBooleanExtra(EXTRA_OPEN_DRAWER, false) == true) drawer.post { drawer.openDrawer(drawerSide, false) }
        scrollToCopiesIfAsked(intent)
        demoHome = BuildConfig.DEBUG && intent?.getBooleanExtra(EXTRA_DEMO_HOME, false) == true
        tgHome?.demo = demoHome
        askNotificationsOnce()
        MultiCloneApp.initError?.let { err ->
            if (savedInstanceState == null) {
                ReportDialog.showError(
                    this, getString(R.string.engine_init_title),
                    getString(R.string.engine_init_message, ErrorReport.userMessage(err.toString())),
                )
            }
        }
    }

    /** The old (0.2.32) home's header, «افزودن برنامه» and floating bottom bar. */
    private fun classicListeners() {
        findViewById<View>(R.id.add).setOnClickListener { startActivity(Intent(this, PickAppActivity::class.java)) }
        findViewById<View>(R.id.add_plus).setOnClickListener { startActivity(Intent(this, PickAppActivity::class.java)) }
        findViewById<View>(R.id.gear).setOnClickListener { open(AdvancedSettingsActivity::class.java) }
        // 0.2.32 bottom bar (owner mockup): بیشتر (drawer) · خانه · مدیریت (all copies); the gold
        // circle glides to the tapped item, then the place opens
        findViewById<View>(R.id.nav_more).setOnClickListener { navTo(NAV_MORE) { drawer.openDrawer(Gravity.LEFT) } }
        findViewById<View>(R.id.nav_copies).setOnClickListener { navTo(NAV_MANAGE) { open(CopiesActivity::class.java) } }
        findViewById<View>(R.id.nav_home).setOnClickListener {
            navTo(NAV_HOME) { findViewById<androidx.core.widget.NestedScrollView>(R.id.home_scroll).smoothScrollTo(0, 0) }
        }
        drawer.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerClosed(drawerView: View) { navTo(NAV_HOME, delay = 0L) {} }
        })
    }

    private fun styleViews() {
        // 0.2.33: the home keeps the mockup's proportions on every width (laid out for 393 dp)
        val k = HomeScale.of(resources).also { HomeScale.k = it }
        HomeScale.apply(findViewById(R.id.home_content), k)
        HomeScale.apply(findViewById(R.id.bottom_nav), k)
        findViewById<NavBlobView>(R.id.nav_blob).scale = k
        HzGold.goldText(findViewById(R.id.title))
        LiquidPress.attach(findViewById(R.id.gear))
        // 0.2.33 (mockup spec): clear dark glass with a silver rim, gold only bottom-right
        findViewById<View>(R.id.add).background = RefArtDrawable.pill(resources, k)
        findViewById<View>(R.id.add_plus).background = RefArtDrawable.plus(resources)
        // the » is part of the pill's art (mockup)
        findViewById<ImageView>(R.id.add_chevron).visibility = View.INVISIBLE
        findViewById<View>(R.id.list_retry).background = GoldPillDrawable()
        findViewById<View>(R.id.my_copies_line).background = GradientDrawable().apply {
            cornerRadius = HzGold.dp(2.35f); setColor(Color.parseColor("#FFEFC059"))
        }
        badge.background = GradientDrawable().apply { cornerRadius = HzGold.dp(9f); setColor(Color.parseColor("#FFE5383B")) }
        // floating glass bottom bar, kept above the system navigation bar / gesture line
        blob = findViewById(R.id.nav_blob)
        findViewById<View>(R.id.nav_pill).background = RefArtDrawable.bar(resources, HomeScale.k)
        val nav = findViewById<View>(R.id.bottom_nav)
        val navBaseH = (HzGold.dp(84f) * HomeScale.k).toInt()
        val content = findViewById<View>(R.id.home_content)
        val scroll = findViewById<View>(R.id.home_scroll)
        // exact replica (mockup 852 px wide, full screen): its content starts 102 px = 47 dp·k
        // below the screen top (its status bar), its capsule bottom sits 83 px = 34 dp·k (home
        // indicator) + 4.7 dp·k above the screen bottom. Ours: same distances from the real screen
        // edges, never less than the phone's own status / navigation bars.
        val refTop = HzGold.dp(47f) * k
        val refBottom = (HzGold.dp(34f) * k).toInt()
        var navInset = 0
        fun place() {
            val loc = IntArray(2)
            scroll.getLocationInWindow(loc)
            val top = loc[1]
            val padTop = kotlin.math.max(0f, refTop - top).toInt()
            val winH = window.decorView.height
            val below = if (winH > 0) kotlin.math.max(0, winH - (top + scroll.height)) else 0
            val padBottom = kotlin.math.max(navInset, refBottom - below)
            if (HzBackdrop.topInsetPx != top.toFloat()) {
                HzBackdrop.topInsetPx = top.toFloat()
                window.decorView.background?.invalidateSelf()
            }
            if (nav.paddingBottom != padBottom) {
                nav.setPadding(nav.paddingLeft, nav.paddingTop, nav.paddingRight, padBottom)
                nav.layoutParams = nav.layoutParams.apply { height = navBaseH + padBottom }
            }
            val contentBottom = navBaseH + padBottom + HzGold.dp(12f).toInt()
            if (content.paddingTop != padTop || content.paddingBottom != contentBottom) {
                content.setPadding(content.paddingLeft, padTop, content.paddingRight, contentBottom)
            }
        }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(nav) { _, insets ->
            navInset = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()).bottom
            place()
            insets
        }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scroll.post { if (!isFinishing && !isDestroyed) place() } }
        androidx.core.view.ViewCompat.requestApplyInsets(nav)
        listOf(R.id.nav_more, R.id.nav_home, R.id.nav_copies).forEach { id ->
            val cell = findViewById<View>(id)
            LiquidPress.attach(target = cell, depth = 1.2f)
        }
        paintNav(NAV_HOME)
        blob.post { blob.moveTo(NAV_HOME, animate = false) }
    }

    private var navCurrent = NAV_HOME

    /** Glides the gold circle to [index] (0 بیشتر, 1 خانه, 2 مدیریت) and runs [then] once it is on its way. */
    private fun navTo(index: Int, delay: Long = 170L, then: () -> Unit) {
        navCurrent = index
        blob.moveTo(index)
        paintNav(index)
        if (delay <= 0L || !GlassFx.animationsOn()) then() else blob.postDelayed({ if (!isFinishing && !isDestroyed) then() }, delay)
    }

    /** The item over the gold circle is drawn dark on gold, the others light on glass. */
    private fun paintNav(active: Int) {
        val items = listOf(
            Triple(R.id.nav_more_icon, R.id.nav_more_label, NAV_MORE),
            Triple(R.id.nav_home_icon, R.id.nav_home_label, NAV_HOME),
            Triple(R.id.nav_copies_icon, R.id.nav_copies_label, NAV_MANAGE),
        )
        for ((icon, label, i) in items) {
            val on = i == active
            // mockup: dark brown house and bold «خانه» on the gold disc (a little higher and larger);
            // gold bars for «بیشتر», grey grid for «مدیریت», grey labels
            val iv = findViewById<ImageView>(icon)
            iv.setColorFilter(if (on) Color.parseColor("#FF2C1A06") else if (i == NAV_MORE) Color.parseColor("#FFB58A41") else Color.parseColor("#FFA9A5A5"))
            (iv.parent as? View)?.translationY = if (on) -HzGold.dp(3.7f) * HomeScale.k else 0f
            iv.scaleX = if (on) 1.09f else 1f; iv.scaleY = iv.scaleX
            findViewById<TextView>(label).apply {
                setTextColor(if (on) Color.parseColor("#FF24170A") else Color.parseColor("#FFAAA7A6"))
                typeface = androidx.core.content.res.ResourcesCompat.getFont(this@MainActivity, if (on) R.font.vazirmatn_bold else R.font.vazirmatn_regular)
            }
        }
        findViewById<View>(R.id.nav_home).isSelected = active == NAV_HOME
    }

    private fun buildDrawer() {
        val box = findViewById<LinearLayout>(R.id.drawer_items)
        HzGold.goldText(findViewById(R.id.drawer_title))
        fun item(icon: Int, label: Int, action: () -> Unit): View {
            val row = layoutInflater.inflate(R.layout.item_drawer, box, false)
            row.findViewById<ImageView>(R.id.drawer_icon).setImageResource(icon)
            row.findViewById<TextView>(R.id.drawer_label).setText(label)
            row.setOnClickListener { drawer.closeDrawers(); action() }
            box.addView(row)
            return row
        }
        // 0.2.32: «بیشتر» = this drawer; the bottom bar has home and «مدیریت», the gear the settings
        findViewById<View>(R.id.drawer).background = GoldEdgeDrawable(radiusDp = 0f, strokeDp = 1f, fillTop = Color.argb(250, 20, 17, 12), fillBottom = Color.argb(252, 6, 6, 5), shadowDp = 0f)
        item(R.drawable.hz_ic_bell, R.string.nav_notifications) { open(NotificationsActivity::class.java) }.also { drawerNotifications = it }
        item(R.drawable.hz_ic_chart, R.string.stats_title) { open(StatsActivity::class.java) }
        item(R.drawable.hz_ic_broom, R.string.cleanup_title) { open(CleanupActivity::class.java) }
        // 0.2.50 messenger-style home: no gear and no «مدیریت» bar item, so both live in ☰
        if (tg) {
            item(R.drawable.hz_ic_manage, R.string.tg_drawer_manage) { open(CopiesActivity::class.java) }
            item(R.drawable.hz_ic_gear, R.string.tg_drawer_settings) { open(AdvancedSettingsActivity::class.java) }
        }
        // 0.2.40 (owner: one place per action): security, report and about live in «تنظیمات» (gear) only
    }

    private fun open(cls: Class<*>) = startActivity(Intent(this, cls))

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // debug (smoke): a start that asks for the other home style (or the demo rows) builds the screen again
        if (BuildConfig.DEBUG && (intent.hasExtra(HomeStyle.EXTRA) || intent.hasExtra(TgHome.EXTRA_SELECT)) &&
            (HomeStyle.isTelegram(this, intent) != tg || intent.hasExtra(TgHome.EXTRA_SELECT))) {
            setIntent(intent); recreate(); return
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_DRAWER, false)) drawer.post { drawer.openDrawer(drawerSide, false) }
        scrollToCopiesIfAsked(intent)
        if (BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_DEMO_HOME, false)) { demoHome = true; tgHome?.demo = true; refresh() }
    }

    override fun onStop() {
        super.onStop()
        // debug demo home (screenshot smoke): gone as soon as it leaves the screen
        if (BuildConfig.DEBUG && demoHome) finish()
    }

    /**
     * Debug builds only (emulator smoke «launchfg», 0.2.21): opens the home scrolled so the
     * «کلون‌های من» cards are on screen above the bottom bar (320x640 emulator: the first row sits
     * under it), so the smoke taps «اجرا» without a swipe gesture. Waits up to ~10 s for the cards.
     */
    private fun scrollToCopiesIfAsked(i: Intent?) {
        if (!BuildConfig.DEBUG || i?.getBooleanExtra(EXTRA_SCROLL_COPIES, false) != true) return
        // 0.2.50 messenger-style home: the rows start right under the top bar, nothing to scroll
        if (tg) { android.util.Log.i("MultiCloneHome", "smoke: messenger-style home, rows from the top"); return }
        val scroll = findViewById<androidx.core.widget.NestedScrollView>(R.id.home_scroll)
        var tries = 0
        fun attempt() {
            if (isFinishing || isDestroyed) return
            if ((homeCount() == 0 || list.height == 0) && tries++ < 20) { list.postDelayed({ attempt() }, 500); return }
            val r = android.graphics.Rect()
            list.getDrawingRect(r)
            scroll.offsetDescendantRectToMyCoords(list, r)
            // 0.2.32: 72 dp of room above the first row of tiles, so a drag test starting there is not
            // taken for a drag towards the top edge (HomeDrag scrolls the page within 60 dp of it)
            val y = (r.top - HzGold.dp(72f)).toInt().coerceAtLeast(0)
            scroll.scrollTo(0, y)
            android.util.Log.i("MultiCloneHome", "smoke: home scrolled to the copies (y=$y, cards=${homeCount()})")
        }
        list.post { attempt() }
    }

    /**
     * Apps inside copies post their notifications as this app, so on Android 13+ (with a
     * targetSdk that requires it) ask once for the notification permission.
     */
    private fun askNotificationsOnce() {
        if (android.os.Build.VERSION.SDK_INT < 33 || applicationInfo.targetSdkVersion < 33) return
        val perm = android.Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("multiclone_ui", MODE_PRIVATE)
        if (prefs.getBoolean("asked_notifications", false)) return
        prefs.edit().putBoolean("asked_notifications", true).apply()
        requestPermissions(arrayOf(perm), 33)
    }

    override fun onResume() {
        super.onResume()
        // «ظاهر صفحهٔ اصلی» changed in the settings: the other home at once
        if (tg != HomeStyle.isTelegram(this, intent)) { recreate(); return }
        if (AppLock.needed(this)) {
            drawer.visibility = View.INVISIBLE
            if (!asking) { asking = AppLock.ask(this); if (!asking) { AppLock.markUnlocked(); drawer.visibility = View.VISIBLE } }
            if (asking) return
        }
        drawer.visibility = View.VISIBLE
        // back from «مدیریت» / a drawer place: the gold circle glides home again
        if (!tg && navCurrent != NAV_HOME && !drawer.isDrawerOpen(Gravity.LEFT)) navTo(NAV_HOME, delay = 0L) {}
        refresh()
        bindBadge()
        // 0.2.38: a «بازیابی از پشتیبان» the system ended goes on; its copies appear here one by one
        runCatching {
            com.velora.multiclone.backup.SafeRestoreRunner.addListener(restoreListener)
            com.velora.multiclone.backup.SafeRestoreRunner.resumeIfNeeded(this)
            bindRestoreStrip()
        }.onFailure { CrashLog.record("safe restore home", it) }
        // 0.2.21: an automatic restore after sign-in that did not finish (no network, app closed) goes on
        runCatching { com.velora.multiclone.backup.AutoRestore.resumeIfPending(this) }
            .onFailure { CrashLog.record("auto restore resume", it) }
    }

    override fun onPause() {
        com.velora.multiclone.backup.SafeRestoreRunner.removeListener(restoreListener)
        super.onPause()
    }

    // ---- 0.2.38: a restore going on in the background ----

    private var restoreDone = -1
    private var restoreStripKeys: List<String> = emptyList()
    private val restoreListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) {
            val j = com.velora.multiclone.backup.SafeRestoreRunner.job(this)
            val done = j?.doneCopies ?: -1
            // a copy finished: it is on the grid now, usable at once
            if (done != restoreDone) { restoreDone = done; refresh() }
            bindRestoreStrip()
        }
    }

    /**
     * Above «کلون‌های من» while a restore runs: the overall progress, then the copies still waiting
     * as dimmed tiles («در صف بازیابی» / «در حال بازیابی ۴۵٪») that do not open. Each copy leaves the
     * strip and joins the grid the moment it is fully restored. Tap: the restore screen.
     */
    private fun bindRestoreStrip() {
        val strip = findViewById<LinearLayout>(R.id.restore_strip) ?: return
        val runner = com.velora.multiclone.backup.SafeRestoreRunner
        val j = runner.job(this)
        if (j == null || j.phase != com.velora.multiclone.core.backup.RestoreJob.Phase.RUNNING) {
            strip.visibility = View.GONE; strip.removeAllViews(); restoreStripKeys = emptyList(); return
        }
        val pending = j.items.filter { it.state.active }
        if (empty.visibility == View.VISIBLE) empty.visibility = View.GONE
        val p = runner.rate.permille(j.doneBytes, j.totalBytes)
        val keys = pending.map { it.key + ":" + it.state }
        if (keys != restoreStripKeys || strip.childCount == 0) {
            restoreStripKeys = keys
            strip.removeAllViews()
            strip.background = GoldEdgeDrawable(radiusDp = 16f, strokeDp = 1f)
            strip.setOnClickListener { startActivity(Intent(this, com.velora.multiclone.backup.SafeRestoreActivity::class.java)) }
            val title = TextView(this).apply {
                id = R.id.restore_strip_title
                textSize = 13.5f; setTextColor(getColor(R.color.hz_gold))
                textDirection = View.TEXT_DIRECTION_ANY_RTL
            }
            strip.addView(title)
            val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                id = R.id.restore_strip_bar
                max = 1000
                progressTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.hz_gold))
            }
            strip.addView(bar, LinearLayout.LayoutParams(-1, (5 * resources.displayMetrics.density).toInt()).apply { topMargin = (6 * resources.displayMetrics.density).toInt() })
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val scroll = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) }
            for (i in pending) {
                val d = resources.displayMetrics.density
                val tile = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    alpha = 0.45f
                    setPadding((6 * d).toInt(), (8 * d).toInt(), (6 * d).toInt(), 0)
                    contentDescription = i.name
                    setOnClickListener { android.widget.Toast.makeText(this@MainActivity, R.string.job_home_wait, android.widget.Toast.LENGTH_SHORT).show() }
                }
                val icon = ImageView(this).apply {
                    setImageDrawable(runCatching { packageManager.getApplicationIcon(i.packageName) }.getOrNull() ?: getDrawable(R.mipmap.ic_launcher))
                }
                tile.addView(icon, LinearLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt()))
                tile.addView(TextView(this).apply {
                    text = i.name; textSize = 11.5f; setTextColor(Color.WHITE); maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams((84 * d).toInt(), -2))
                tile.addView(TextView(this).apply {
                    tag = "state:" + i.key
                    textSize = 10.5f; setTextColor(getColor(R.color.hz_text_dim)); maxLines = 1; gravity = Gravity.CENTER
                }, LinearLayout.LayoutParams((84 * d).toInt(), -2))
                row.addView(tile)
            }
            strip.addView(scroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (4 * resources.displayMetrics.density).toInt() })
        }
        strip.visibility = View.VISIBLE
        strip.findViewById<TextView>(R.id.restore_strip_title)?.text = getString(R.string.job_home_title,
            listOfNotNull(com.velora.multiclone.core.backup.TransferText.percent(p),
                com.velora.multiclone.core.backup.TransferText.copies(j.doneCopies, j.totalCopies),
                com.velora.multiclone.core.backup.TransferText.timeLeft(runner.rate.etaSeconds())).joinToString(" · "))
        strip.findViewById<android.widget.ProgressBar>(R.id.restore_strip_bar)?.progress = p
        for (i in pending) {
            strip.findViewWithTag<TextView>("state:" + i.key)?.text = if (i.state == com.velora.multiclone.core.backup.RestoreJob.State.QUEUED)
                getString(R.string.job_home_queued)
            else getString(R.string.job_home_running, com.velora.multiclone.core.backup.TransferText.percent(
                if (i.bytes > 0) (i.doneBytes * 1000 / i.bytes).toInt() else 0))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == AppLock.REQUEST) {
            asking = false
            if (resultCode == RESULT_OK) AppLock.markUnlocked() else finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (drawer.isDrawerOpen(drawerSide)) drawer.closeDrawers()
        else if (tgHome?.onBack() == true) return
        else super.onBackPressed()
    }

    private fun bindBadge() {
        val unread = EventStore.unread(this)
        val text = HomeRules.badge(unread)
        badge.visibility = if (text == null) View.GONE else View.VISIBLE
        badge.text = text ?: ""
        // 0.2.50: the messenger-style home has no «بیشتر» bar item (the count shows in ☰ only)
        findViewById<View>(R.id.nav_more)?.contentDescription =
            if (text == null) getString(R.string.nav_more)
            else getString(R.string.nav_more) + "، " + getString(R.string.nav_notifications) + " " + getString(R.string.badge_unread, text)
        drawerNotifications?.findViewById<TextView>(R.id.drawer_label)?.text =
            if (text == null) getString(R.string.nav_notifications) else getString(R.string.drawer_notifications_count, text)
    }

    /**
     * Debug builds only (0.2.33, screenshot smoke): «hz_demo_home» shows six demo tiles (named like
     * the owner's mockup, icons from debug-only drawables hz_demo_*) instead of the real list, so
     * the home screenshot can be laid over the mockup. Never set in release (BuildConfig.DEBUG).
     */
    private var demoHome = false

    private fun demoInfos(): List<CloneInfo> = listOf(
        // mockup order, right to left: Instagram, WhatsApp, Telegram / Facebook, TikTok, YouTube
        "instagram" to "اینستاگرام", "whatsapp" to "واتساپ", "telegram" to "تلگرام",
        "facebook" to "فیسبوک", "tiktok" to "تیک‌تاک", "youtube" to "YouTube",
    ).mapIndexed { i, (k, label) ->
        CloneInfo(com.velora.multiclone.core.Clone("hz.demo.$k", if (k == "telegram") 1 else 0, label, customName = label), false, false)
    }

    private fun refresh() {
        if (BuildConfig.DEBUG && demoHome) {
            loading.visibility = View.GONE; empty.visibility = View.GONE; listError.visibility = View.GONE
            submitHome(demoInfos())
            if (intent?.getBooleanExtra(TgHome.EXTRA_SELECT, false) == true) list.post { tgHome?.selectFirst(2) }
            return
        }
        val gen = ++refreshGen
        listError.visibility = View.GONE
        loadInstalledCount(gen)
        // 0.2.5/#4/#5: show the copies saved on disk at once (no engine server needed), then
        // replace them with the live list. A busy or restarting engine server no longer empties
        // the screen (phone, 0.2.4: copies vanished minutes after start). Same cards as the live list.
        var shownFromDisk = false
        if (homeCount() == 0) loading.visibility = View.VISIBLE
        Thread({
            val disk = Engine.listClonesFromDisk(applicationContext)
            val gms = Engine.googleSlotsFromDisk()
            val infos = disk.map { CloneInfo(it, false, it.slot in gms) }
            runOnUiThread {
                if (gen != refreshGen || isFinishing || isDestroyed || infos.isEmpty()) return@runOnUiThread
                if (loading.visibility == View.VISIBLE || homeCount() == 0) {
                    shownFromDisk = true
                    loading.visibility = View.GONE
                    empty.visibility = View.GONE
                    submitHome(HomeRules.homeCopies(CloneLook.ordered(infos)))
                    seeAll.visibility = View.VISIBLE
                    statCopies.text = HomeRules.count(infos.size)
                }
            }
        }, "multiclone-disk-list").start()
        Engine.read({ MissingApps.listed(applicationContext, Engine.listClones(applicationContext)) }) { result ->
            if (gen != refreshGen || isFinishing || isDestroyed) return@read
            loading.visibility = View.GONE
            val clones = result.getOrElse {
                if (shownFromDisk || homeCount() > 0) {
                    // Keep the saved copies on screen; they can still be opened (launch
                    // recovers the engine server first).
                    empty.visibility = View.GONE
                    return@read
                }
                // The list could not be read: say so and offer a retry. Never show it as "no
                // copies" — they are still there (0.2.1 showed an empty list here).
                submitHome(emptyList())
                empty.visibility = View.GONE
                listError.visibility = View.VISIBLE
                statCopies.text = HomeRules.count(null)
                statStorage.text = HomeRules.storage(null)
                seeAll.visibility = View.INVISIBLE
                if (!listErrorLogged) { listErrorLogged = true; EventStore.add(this, AppEvent.Kind.ERROR, getString(R.string.event_list_error)); bindBadge() }
                return@read
            }
            val all = clones.map { it.clone }
            // also reported once in the notifications when a copy needs its phone app (listed «نیاز به برنامه»)
            noteHiddenCopies(clones.filter { !it.needsApp }.map { it.clone })
            submitHome(HomeRules.homeCopies(CloneLook.ordered(clones)))
            empty.visibility = if (clones.isEmpty() && !com.velora.multiclone.backup.SafeRestoreRunner.hasActiveJob(this)) View.VISIBLE else View.GONE
            seeAll.visibility = if (clones.isEmpty()) View.INVISIBLE else View.VISIBLE
            statCopies.text = HomeRules.count(clones.size)
            loadStorage(gen, all)
            // most-used copies on Hamzad's long-press menu, with their current names and colors
            Shortcuts.refreshDynamicAsync(this)
        }
    }

    /** The copies go to the home on screen: the messenger-style rows or the 0.2.32 grid. */
    private fun submitHome(infos: List<CloneInfo>) {
        val t = tgHome
        if (t != null) t.submit(infos) else adapter.submit(infos)
    }

    private fun homeCount(): Int = tgHome?.count ?: adapter.itemCount

    private fun loadInstalledCount(gen: Int) {
        Thread({
            val n = runCatching { InstalledApps.count(applicationContext) }.getOrNull()
            runOnUiThread { if (gen == refreshGen && !isDestroyed) statInstalled.text = HomeRules.count(n) }
        }, "hamzad-apps-count").start()
    }

    private fun loadStorage(gen: Int, all: List<com.velora.multiclone.core.Clone>) {
        if (all.isEmpty()) { statStorage.text = HomeRules.storage(0L); return }
        Thread({
            var total = 0L; var ok = true
            for (c in all) { val b = CloneStatus.storageBytes(c); if (b == null) ok = false else total += b }
            runOnUiThread { if (gen == refreshGen && !isDestroyed) statStorage.text = HomeRules.storage(if (ok) total else null) }
        }, "hamzad-storage-total").start()
    }

    companion object {
        /** Opens the ☰ drawer on start (used by the debug screenshot hook). */
        const val EXTRA_OPEN_DRAWER = "hz_open_drawer"

        /** Debug builds: opens the home scrolled to the copy cards (emulator smoke). */
        const val EXTRA_SCROLL_COPIES = "hz_scroll_copies"

        /** Debug builds: six demo tiles instead of the real list (screenshot smoke, 0.2.33). */
        const val EXTRA_DEMO_HOME = "hz_demo_home"

        private const val NAV_MORE = 0
        private const val NAV_HOME = 1
        private const val NAV_MANAGE = 2

        /** One «فهرست خوانده نشد» event per app start, not one per retry. */
        private var listErrorLogged = false
    }

    /**
     * First launch (owner, 2026-12-22): optional Google sign-in that turns on automatic backup of
     * every copy, with «فعلاً نه». Shown once; never again after either answer. Only when the
     * Google part is configured in this build and no account is signed in yet.
     */
    private fun offerBackupSignInOnce() {
        val prefs = com.velora.multiclone.backup.BackupPrefs
        if (!com.velora.multiclone.core.SignInScreen.offerFirstRun(prefs.googleConfigured, prefs.account(this) != null,
                prefs.firstRunPromptShown(this), prefs.guest(this))) return
        // debug (emulator smoke) builds: not on top of the screens the smoke reads, unless asked
        if (BuildConfig.DEBUG && !intent.getBooleanExtra("first_run_offer", false)) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.first_run_backup_title)
            .setMessage(R.string.first_run_backup_text)
            .setCancelable(false)
            .setPositiveButton(R.string.first_run_backup_sign_in) { _, _ ->
                prefs.setFirstRunPromptShown(this)
                startActivity(android.content.Intent(this, com.velora.multiclone.backup.BackupActivity::class.java)
                    .putExtra(com.velora.multiclone.backup.BackupActivity.EXTRA_SIGN_IN, true))
            }
            .setNegativeButton(R.string.first_run_backup_skip) { _, _ -> prefs.setFirstRunPromptShown(this) }
            .show()
    }

    /**
     * Owner 2026-12-22 ("copies suddenly vanished"): a copy saved on disk that the engine did not
     * load (its phone app uninstalled, archived by Android / Play auto-archive, or mid-update)
     * drops out of the live list although nothing of it was deleted. Each such copy is reported
     * once in the notifications with the reason, so it is not taken for lost. Files only.
     */
    private fun noteHiddenCopies(live: List<com.velora.multiclone.core.Clone>) {
        val app = applicationContext
        Thread({
            runCatching {
                val hidden = com.velora.multiclone.core.CloneList.hiddenOnDisk(live, Engine.listClonesFromDisk(app))
                val p = app.getSharedPreferences("hamzad_hidden_copies", MODE_PRIVATE)
                val noted = p.getStringSet("noted", emptySet()) ?: emptySet()
                val now = hidden.mapTo(HashSet()) { it.packageName + "@" + it.slot }
                for (c in hidden) {
                    val key = c.packageName + "@" + c.slot
                    if (key in noted) continue
                    val phoneHas = runCatching { app.packageManager.getApplicationInfo(c.packageName, 0); true }.getOrDefault(false)
                    val name = c.customName ?: c.appLabel
                    val text = if (phoneHas) getString(R.string.event_copy_hidden_engine, name, c.packageName)
                        else getString(R.string.event_copy_hidden_app_missing, name, c.packageName)
                    EventStore.add(app, AppEvent.Kind.ERROR, text)
                    android.util.Log.w("MultiCloneList", "copy on disk not loaded: $key phoneHasApp=$phoneHas")
                }
                // keep only the ones still hidden, so a copy that comes back and vanishes again is reported again
                p.edit().putStringSet("noted", now).apply()
                if (hidden.any { (it.packageName + "@" + it.slot) !in noted }) runOnUiThread { if (!isDestroyed) bindBadge() }
            }.onFailure { CrashLog.record("noteHiddenCopies", it) }
        }, "multiclone-hidden-copies").start()
    }
}
