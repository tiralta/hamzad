package com.velora.multiclone

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas

import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.util.Log
import android.util.LruCache
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.velora.multiclone.core.Clone
import com.velora.multiclone.core.HomeFolder
import com.velora.multiclone.core.HomeLayout
import com.velora.multiclone.core.HomeLayouts
import com.velora.multiclone.core.PersianDigits
import com.velora.multiclone.core.RelativeTime
import com.velora.multiclone.core.TgHomeRules
import java.util.TimeZone

/** 0.2.50 «ظاهر صفحهٔ اصلی»: which home MainActivity shows (messenger-style by default). */
object HomeStyle {
    private const val PREFS = "multiclone_ui"
    private const val KEY = "home_style"

    /** Debug builds only (emulator smoke): «telegram» / «classic» for this start, not saved. */
    const val EXTRA = "hz_home_style"

    fun get(c: android.content.Context): String =
        TgHomeRules.style(c.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getString(KEY, null))

    fun set(c: android.content.Context, style: String) {
        c.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().putString(KEY, TgHomeRules.style(style)).apply()
    }

    fun isTelegram(c: android.content.Context, intent: Intent?): Boolean {
        if (BuildConfig.DEBUG) intent?.getStringExtra(EXTRA)?.let { return TgHomeRules.style(it) == TgHomeRules.STYLE_TELEGRAM }
        return get(c) == TgHomeRules.STYLE_TELEGRAM
    }
}

/**
 * 0.2.50 messenger-style home (owner 2027-01-02: «صفحهٔ اصلی مثل تلگرام»), the default; the old
 * home stays one setting away. Behaves like Telegram Android's chat list (studied for behaviour and
 * metrics only, no Telegram code or asset): tap a row = open the copy; long-press = selection with
 * its own top bar (سنجاق · حذف · انتقال به پوشه · بیشتر); swipe a row toward the start side =
 * «توقف» when the copy runs, else «باز کردن»; ☰ = the drawer; search filters by name or package;
 * folder tabs = «همه» + the user's folders (0.2.23 «مدیریت کلون‌ها»); the round pencil button =
 * «نسخهٔ جدید». Same-app copies stay separate rows. Data: the same list MainActivity reads.
 */
class TgHome(
    private val a: MainActivity,
    /** Reloads the list (after a rename, delete, pin, …). */
    private val changed: () -> Unit,
    private val openDrawer: () -> Unit,
) {
    private val list: RecyclerView = a.findViewById(R.id.list)
    private val tabsView: TgTabsView = a.findViewById(R.id.tg_tabs)
    private val note: TextView = a.findViewById(R.id.tg_list_note)
    private val barNormal: View = a.findViewById(R.id.tg_bar_normal)
    private val barSearch: View = a.findViewById(R.id.tg_bar_search)
    private val barSelect: View = a.findViewById(R.id.tg_bar_select)
    private val field: EditText = a.findViewById(R.id.tg_search_field)
    private val fab: View = a.findViewById(R.id.tg_fab)
    private val adapter = RowAdapter()
    private var all: List<CloneInfo> = emptyList()
    private var rows: List<CloneInfo> = emptyList()
    private var tabFolder: String? = null
    private var query: String? = null
    private val selected = LinkedHashSet<String>()

    /** Debug builds only: the demo rows (screenshot smoke) with two made-up folders, nothing saved. */
    var demo = false

    val count: Int get() = all.size

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, a.resources.displayMetrics)
    private fun key(i: CloneInfo) = HomeLayoutStore.key(i)
    private fun color(id: Int) = ContextCompat.getColor(a, id)
    private fun fa(n: Int) = PersianDigits.toPersian(n)

    fun setup() {
        list.layoutManager = LinearLayoutManager(a)
        list.adapter = adapter
        list.itemAnimator = null
        ItemTouchHelper(Swipe()).attachToRecyclerView(list)
        a.findViewById<View>(R.id.tg_menu).setOnClickListener { openDrawer() }
        a.findViewById<View>(R.id.tg_search).setOnClickListener { openSearch() }
        a.findViewById<View>(R.id.tg_search_back).setOnClickListener { closeSearch() }
        a.findViewById<View>(R.id.tg_search_clear).setOnClickListener { field.setText("") }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, af: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()
                a.findViewById<View>(R.id.tg_search_clear).visibility = if (query.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
                rebuild()
            }
        })
        fab.setOnClickListener { a.startActivity(Intent(a, PickAppActivity::class.java)) }
        tabsView.onSelect = { i -> tabFolder = currentTabs().getOrNull(i)?.folderId; rebuild(); list.scrollToPosition(0) }
        a.findViewById<View>(R.id.tg_select_close).setOnClickListener { endSelection() }
        a.findViewById<View>(R.id.tg_act_pin).setOnClickListener { pinSelected() }
        a.findViewById<View>(R.id.tg_act_delete).setOnClickListener { deleteSelected() }
        a.findViewById<View>(R.id.tg_act_folder).setOnClickListener { moveSelected() }
        a.findViewById<View>(R.id.tg_act_more).setOnClickListener { moreMenu(it) }
        barSelect.setOnClickListener { } // the bar itself takes no touch through to the list
    }

    /** Window colours of this home: the bar colour under the status bar, light icons in light mode. */
    fun styleWindow() {
        val w = a.window
        w.statusBarColor = color(R.color.tg_bar)
        w.navigationBarColor = color(R.color.tg_bg)
        w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(color(R.color.tg_bg)))
        val night = (a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val c = androidx.core.view.WindowInsetsControllerCompat(w, w.decorView)
        c.isAppearanceLightStatusBars = !night
        c.isAppearanceLightNavigationBars = !night
    }

    // ---- data ----

    fun submit(infos: List<CloneInfo>) {
        all = infos
        val keys = all.mapTo(HashSet()) { key(it) }
        if (selected.retainAll(keys) && selected.isEmpty()) endSelection()
        rebuild()
    }

    private val demoFolders = listOf(
        HomeFolder("demo1", "پیام‌رسان‌ها", listOf("hz.demo.whatsapp@0", "hz.demo.telegram@1")),
        HomeFolder("demo2", "شبکه‌های اجتماعی", listOf("hz.demo.instagram@0", "hz.demo.facebook@0")),
    )

    private fun layout(): HomeLayout = if (demo) HomeLayout(folders = demoFolders) else HomeLayoutStore.get(a)
    private fun live() = all.map { key(it) }
    private fun pinnedKeys(): List<String> = if (demo) listOfNotNull(all.getOrNull(1)?.let { key(it) }) else CloneLook.pinnedKeys()
    private fun currentTabs() = if (all.isEmpty()) emptyList() else TgHomeRules.tabs(layout(), live(), a.getString(R.string.tg_tab_all))

    private fun rebuild() {
        val l = layout()
        val live = live()
        val byKey = all.associateBy { key(it) }
        val tabs = currentTabs()
        if (tabFolder != null && tabs.none { it.folderId == tabFolder }) tabFolder = null
        val searching = !query.isNullOrBlank()
        rows = if (searching) {
            val ordered = TgHomeRules.rows(l, live, pinnedKeys(), null).mapNotNull { byKey[it] }
            TgHomeRules.filter(ordered, query, { it.clone.displayName }, { it.clone.packageName })
        } else TgHomeRules.rows(l, live, pinnedKeys(), tabFolder).mapNotNull { byKey[it] }
        tabsView.visibility = if (tabs.isEmpty() || searching) View.GONE else View.VISIBLE
        if (tabs.isNotEmpty()) tabsView.setTabs(tabs, tabs.indexOfFirst { it.folderId == tabFolder }.coerceAtLeast(0))
        val noteText = when {
            all.isEmpty() -> null
            rows.isEmpty() && searching -> a.getString(R.string.tg_search_empty)
            rows.isEmpty() -> a.getString(R.string.tg_folder_empty)
            else -> null
        }
        note.visibility = if (noteText == null) View.GONE else View.VISIBLE
        note.text = noteText ?: ""
        adapter.notifyDataSetChanged()
        if (selected.isNotEmpty()) bindSelectionBar()
    }

    // ---- search ----

    private fun openSearch() {
        endSelection()
        barNormal.visibility = View.GONE
        barSearch.visibility = View.VISIBLE
        field.requestFocus()
        (a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(field, 0)
    }

    private fun closeSearch() {
        (a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(field.windowToken, 0)
        field.setText("")
        query = null
        barSearch.visibility = View.GONE
        barNormal.visibility = View.VISIBLE
        rebuild()
    }

    /** BACK: leaves the selection, then the search; false when there is nothing to leave. */
    fun onBack(): Boolean {
        if (selected.isNotEmpty()) { endSelection(); return true }
        if (barSearch.visibility == View.VISIBLE) { closeSearch(); return true }
        return false
    }

    // ---- selection ----

    private fun toggle(info: CloneInfo) {
        val k = key(info)
        if (!selected.remove(k)) selected.add(k)
        if (selected.isEmpty()) endSelection() else { bindSelectionBar(); adapter.notifyDataSetChanged() }
    }

    /** Debug (screenshot smoke): the first [n] rows selected. */
    fun selectFirst(n: Int) {
        rows.take(n).forEach { selected.add(key(it)) }
        if (selected.isNotEmpty()) { bindSelectionBar(); adapter.notifyDataSetChanged() }
    }

    private fun bindSelectionBar() {
        barNormal.visibility = View.GONE
        barSearch.visibility = View.GONE
        barSelect.visibility = View.VISIBLE
        fab.visibility = View.GONE
        a.findViewById<TextView>(R.id.tg_select_count).text = fa(selected.size)
        val pin = TgHomeRules.pinAll(selected, pinnedKeys())
        a.findViewById<View>(R.id.tg_act_pin).contentDescription = a.getString(if (pin) R.string.tg_act_pin else R.string.tg_act_unpin)
    }

    private fun endSelection() {
        val had = selected.isNotEmpty() || barSelect.visibility == View.VISIBLE
        selected.clear()
        barSelect.visibility = View.GONE
        if (query.isNullOrEmpty() && barSearch.visibility != View.VISIBLE) barNormal.visibility = View.VISIBLE
        fab.visibility = View.VISIBLE
        if (had) adapter.notifyDataSetChanged()
    }

    private fun selectedInfos(): List<CloneInfo> = selected.mapNotNull { k -> all.firstOrNull { key(it) == k } }

    private fun toast(s: String) = Toast.makeText(a.applicationContext, s, Toast.LENGTH_SHORT).show()

    private fun pinSelected() {
        val infos = selectedInfos().filter { !it.needsApp }
        if (infos.isEmpty() || demo) { endSelection(); return }
        val pin = TgHomeRules.pinAll(infos.map { key(it) }, pinnedKeys())
        var n = 0
        for (i in infos) {
            if (CloneLook.isPinned(i.clone) == pin) continue
            if (CloneLook.setPinned(i.clone, pin)) n++
            if (pin) HomeLayoutStore.update(a) { l -> HomeLayouts.bringToFront(l, emptyList(), key(i)) { it in CloneLook.pins() } }
        }
        Shortcuts.refreshDynamicAsync(a.applicationContext)
        toast(a.getString(if (pin) R.string.tg_pinned_n else R.string.tg_unpinned_n, fa(n)))
        Log.i(TAG, "pin=$pin n=$n")
        endSelection(); changed()
    }

    private fun deleteSelected() {
        val infos = selectedInfos().filter { !it.needsApp }
        if (infos.isEmpty() || demo) { endSelection(); return }
        if (infos.size == 1) {
            CloneActions.confirmDelete(a, infos[0].clone) { changed() }
            endSelection(); return
        }
        AlertDialog.Builder(a)
            .setTitle(a.getString(R.string.tg_delete_title, fa(infos.size)))
            .setMessage(R.string.delete_message)
            .setPositiveButton(R.string.delete) { _, _ ->
                a.findViewById<View>(R.id.loading)?.visibility = View.VISIBLE
                deleteNext(infos.map { it.clone }, 0)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
        endSelection()
    }

    private fun deleteNext(clones: List<Clone>, i: Int) {
        if (i >= clones.size || a.isDestroyed) { changed(); return }
        CloneActions.delete(a, clones[i]) { deleteNext(clones, i + 1) }
    }

    /** «انتقال به پوشه»: the folders (and «+ پوشهٔ جدید», «بیرون آوردن از پوشه» when one is in a folder). */
    private fun moveSelected() {
        val infos = selectedInfos()
        if (infos.isEmpty() || demo) { endSelection(); return }
        val l = HomeLayoutStore.get(a)
        val keys = infos.map { key(it) }
        val anyIn = keys.any { HomeLayouts.folderOf(l, it) != null }
        val folders = l.folders
        val names = ArrayList<String>()
        folders.forEach { names.add(it.name) }
        names.add(a.getString(R.string.folder_choose_new))
        if (anyIn) names.add(a.getString(R.string.tg_more_out_folder))
        val d = AlertDialog.Builder(a)
            .setTitle(R.string.tg_act_folder)
            .setItems(names.toTypedArray()) { _, which ->
                when {
                    which < folders.size -> moveTo(keys, folders[which].id)
                    which == folders.size -> askFolderName { name -> newFolderWith(keys, name) }
                    else -> moveOut(keys)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        d.window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
        endSelection()
    }

    private fun moveTo(keys: List<String>, folderId: String) {
        val live = live()
        val after = HomeLayoutStore.update(a) { l -> keys.fold(l) { acc, k -> HomeLayouts.moveToFolder(acc, live, k, folderId) } }
        val name = after.folder(folderId)?.name ?: ""
        Log.i(TAG, "moveToFolder ${keys.joinToString(",")} -> $folderId")
        toast(a.getString(R.string.tg_moved_n, fa(keys.size), name))
        changed()
    }

    private fun newFolderWith(keys: List<String>, name: String) {
        val live = live()
        var made: String? = null
        HomeLayoutStore.update(a) { l ->
            val (n, id) = HomeLayouts.newFolder(l, live, keys.first(), name)
            made = id
            if (id == null) n else keys.drop(1).fold(n) { acc, k -> HomeLayouts.moveToFolder(acc, live, k, id) }
        }
        made?.let { id -> toast(a.getString(R.string.tg_moved_n, fa(keys.size), HomeLayoutStore.get(a).folder(id)?.name ?: name)) }
        changed()
    }

    private fun moveOut(keys: List<String>) {
        val live = live()
        HomeLayoutStore.update(a) { l -> keys.fold(l) { acc, k -> HomeLayouts.moveOut(acc, live, k) } }
        toast(a.getString(R.string.tg_out_n, fa(keys.size)))
        changed()
    }

    private fun askFolderName(done: (String) -> Unit) {
        val prefill = HomeLayouts.nextFolderName(HomeLayoutStore.get(a))
        val view = a.layoutInflater.inflate(R.layout.dialog_rename, null)
        val f = view.findViewById<TextInputEditText>(R.id.name)
        view.findViewById<TextInputLayout>(R.id.name_layout).apply {
            helperText = a.getString(R.string.folder_name_hint)
            placeholderText = prefill
        }
        f.filters = arrayOf<InputFilter>(InputFilter.LengthFilter(HomeLayouts.NAME_MAX))
        f.setText(prefill)
        f.setSelection(f.text?.length ?: 0)
        AlertDialog.Builder(a)
            .setTitle(R.string.folder_name_title)
            .setView(view)
            .setPositiveButton(R.string.folder_create) { _, _ -> done(HomeLayouts.cleanName(f.text?.toString()) ?: prefill) }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
    }

    private fun moreMenu(anchor: View) {
        val infos = selectedInfos()
        if (infos.isEmpty()) { endSelection(); return }
        val one = infos.singleOrNull()?.takeIf { !it.needsApp }
        val m = PopupMenu(a, anchor)
        if (one != null) {
            m.menu.add(0, 1, 1, R.string.tg_more_rename)
            m.menu.add(0, 2, 2, R.string.tg_more_settings)
            m.menu.add(0, 3, 3, R.string.tg_more_shortcut)
        }
        if (infos.any { it.running }) m.menu.add(0, 4, 4, R.string.tg_more_stop)
        if (selected.size < rows.size) m.menu.add(0, 5, 5, R.string.tg_more_select_all)
        m.setOnMenuItemClickListener { item ->
            if (demo && item.itemId != 5) { endSelection(); return@setOnMenuItemClickListener true }
            when (item.itemId) {
                1 -> { endSelection(); CloneActions.rename(a, one!!.clone) { changed() } }
                2 -> { endSelection(); CloneCardAdapter.openDetail(a, one!!.clone) }
                3 -> { endSelection(); CloneActions.addShortcut(a, one!!.clone) }
                4 -> { stopAll(infos.filter { it.running }.map { it.clone }); endSelection() }
                5 -> { rows.forEach { selected.add(key(it)) }; bindSelectionBar(); adapter.notifyDataSetChanged() }
            }
            true
        }
        m.show()
    }

    private fun stopAll(clones: List<Clone>) {
        if (clones.isEmpty()) return
        val app = a.applicationContext
        Engine.run({ clones.forEach { Engine.stop(it) } }) { r ->
            if (r.isSuccess) toast(app.getString(R.string.tg_stopped_n, fa(clones.size)))
            else Toast.makeText(app, app.getString(R.string.sheet_stop_failed, clones.first().displayName), Toast.LENGTH_LONG).show()
            changed()
        }
    }

    private fun open(info: CloneInfo) {
        if (demo) return
        if (info.needsApp) { MissingApps.offer(a, info.clone); return }
        CloneActions.launch(a, info.clone)
    }

    // ---- rows ----

    private val avatars = LruCache<String, Bitmap>(64)
    private val demoColors = intArrayOf(0xFFE1306C.toInt(), 0xFF25D366.toInt(), 0xFF2AABEE.toInt(), 0xFF1877F2.toInt(), 0xFF111111.toInt(), 0xFFFF0033.toInt())

    private fun avatarColor(info: CloneInfo): Int =
        if (demo) demoColors[(all.indexOf(info).coerceAtLeast(0)) % demoColors.size] else CloneLook.color(info.clone)

    /** The app's icon on a disc in the copy's colour (Telegram's round avatar), cached. */
    private fun avatar(info: CloneInfo): Drawable? {
        val px = dp(56f).toInt()
        val fill = avatarColor(info)
        val k = key(info) + "#" + fill + "#" + px
        avatars.get(k)?.let { return BitmapDrawable(a.resources, it) }
        val icon = demoIcon(info.clone.packageName) ?: CloneLook.plainIcon(a, info.clone.packageName, 40)
            ?: ContextCompat.getDrawable(a, R.mipmap.ic_launcher)
        val b = runCatching {
            Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).also { bmp ->
                val c = Canvas(bmp)
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fill }
                c.drawCircle(px / 2f, px / 2f, px / 2f, p)
                val inset = dp(9f).toInt()
                icon?.let { d -> d.setBounds(inset, inset, px - inset, px - inset); d.draw(c) }
            }
        }.getOrNull() ?: return icon
        avatars.put(k, b)
        return BitmapDrawable(a.resources, b)
    }

    /** Debug builds only: the demo rows' icons (hz.demo.<name> → debug drawable hz_demo_<name>). */
    private fun demoIcon(pkg: String): Drawable? {
        if (!BuildConfig.DEBUG || !pkg.startsWith("hz.demo.")) return null
        val id = a.resources.getIdentifier("hz_demo_" + pkg.removePrefix("hz.demo."), "drawable", a.packageName)
        return if (id != 0) ContextCompat.getDrawable(a, id)?.mutate() else null
    }

    private fun lastUsed(info: CloneInfo): Long? {
        if (demo) {
            val i = all.indexOf(info)
            val now = System.currentTimeMillis()
            return longArrayOf(4 * 60_000L, 52 * 60_000L, 3 * 3_600_000L, 26 * 3_600_000L, 3 * 86_400_000L, 0L).getOrNull(i)?.takeIf { it > 0 }?.let { now - it }
        }
        return LaunchLog.last(a, info.clone)
    }

    private fun running(info: CloneInfo): Boolean = if (demo) all.indexOf(info) == 0 else info.running

    inner class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val icon: ImageView = v.findViewById(R.id.icon)
        val title: TextView = v.findViewById(R.id.title)
        val time: TextView = v.findViewById(R.id.tg_time)
        val status: TextView = v.findViewById(R.id.status_text)
        val badge: TextView = v.findViewById(R.id.tg_badge)
        val pin: View = v.findViewById(R.id.pin)
        val check: View = v.findViewById(R.id.tg_check)
        val dot: View = v.findViewById(R.id.tg_running_dot)
    }

    inner class RowAdapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_tg_row, parent, false))

        override fun onBindViewHolder(h: Holder, position: Int) {
            val info = rows[position]
            val clone = info.clone
            val k = key(info)
            val sel = k in selected
            val run = running(info)
            h.title.text = clone.displayName
            h.icon.setImageDrawable(avatar(info))
            // The emulator smoke finds a copy on the home screen by its package (uiautomator dump).
            h.icon.contentDescription = clone.packageName
            val last = lastUsed(info)
            val now = System.currentTimeMillis()
            h.time.text = TgHomeRules.timeLabel(now, last, TimeZone.getDefault().getOffset(last ?: now).toLong())
            val statusText = when {
                info.needsApp -> a.getString(R.string.needs_app)
                info.notLoaded -> a.getString(R.string.copy_not_loaded)
                run -> a.getString(R.string.status_running)
                last != null -> a.getString(R.string.tg_last_used, RelativeTime.ago(now, last))
                else -> a.getString(R.string.tg_never_used)
            }
            h.status.text = statusText
            h.status.setTextColor(color(if (run && !info.needsApp && !info.notLoaded) R.color.tg_accent else R.color.tg_secondary))
            // no per-copy notification count exists yet, so no count badge (nothing made up)
            h.badge.visibility = View.GONE
            val pinned = if (demo) k in pinnedKeys() else CloneLook.isPinned(clone)
            h.pin.visibility = if (pinned) View.VISIBLE else View.GONE
            h.check.visibility = if (sel) View.VISIBLE else View.GONE
            h.dot.visibility = if (run && !sel) View.VISIBLE else View.GONE
            h.itemView.isActivated = sel
            h.itemView.contentDescription = a.getString(R.string.tg_row_desc, clone.displayName, statusText)
            h.itemView.setOnClickListener {
                if (selected.isNotEmpty()) toggle(info) else open(info)
            }
            h.itemView.setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                toggle(info)
                true
            }
        }
    }

    /** Swipe toward the start side (right in RTL): «توقف» for a running copy, else «باز کردن». */
    private inner class Swipe : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.START) {
        private val bg = Paint().apply { color = ContextCompat.getColor(a, R.color.tg_accent) }
        private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ContextCompat.getColor(a, R.color.tg_on_accent)
            textSize = dp(13f)
            textAlign = Paint.Align.CENTER
            typeface = androidx.core.content.res.ResourcesCompat.getFont(a, R.font.vazirmatn_bold)
        }

        override fun getSwipeDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int =
            if (selected.isNotEmpty() || vh.bindingAdapterPosition !in rows.indices || rows[vh.bindingAdapterPosition].needsApp) 0
            else super.getSwipeDirs(rv, vh)

        override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, t: RecyclerView.ViewHolder) = false
        override fun getSwipeThreshold(vh: RecyclerView.ViewHolder) = 0.35f

        override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
            val pos = vh.bindingAdapterPosition
            val info = rows.getOrNull(pos)
            adapter.notifyItemChanged(pos)
            if (info == null) return
            if (running(info) && !demo) stopAll(listOf(info.clone)) else open(info)
        }

        override fun onChildDraw(c: Canvas, rv: RecyclerView, vh: RecyclerView.ViewHolder, dX: Float, dY: Float, state: Int, active: Boolean) {
            val v = vh.itemView
            if (dX != 0f) {
                val left = if (dX > 0) v.left.toFloat() else v.right + dX
                val right = if (dX > 0) v.left + dX else v.right.toFloat()
                c.drawRect(left, v.top.toFloat(), right, v.bottom.toFloat(), bg)
                val info = rows.getOrNull(vh.bindingAdapterPosition)
                val run = info != null && running(info)
                val icon = ContextCompat.getDrawable(a, if (run) R.drawable.hz_tg_stop_acc else R.drawable.hz_tg_open_acc)
                val s = dp(26f).toInt()
                val cx = (if (dX > 0) v.left + dp(44f) else v.right - dp(44f)).toInt()
                val top = v.top + (v.height / 2 - s + dp(4f).toInt()).coerceAtLeast(0)
                c.save()
                c.clipRect(left, v.top.toFloat(), right, v.bottom.toFloat())
                icon?.setBounds(cx - s / 2, top, cx + s / 2, top + s)
                icon?.draw(c)
                c.drawText(a.getString(if (run) R.string.tg_swipe_stop else R.string.tg_swipe_open), cx.toFloat(), top + s + dp(16f), label)
                c.restore()
            }
            super.onChildDraw(c, rv, vh, dX, dY, state, active)
        }
    }

    companion object {
        const val TAG = "HamzadTgHome"
        /** Debug builds (screenshot smoke): select the first two demo rows once they are shown. */
        const val EXTRA_SELECT = "hz_tg_select"
    }
}
