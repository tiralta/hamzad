package com.velora.multiclone

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.res.ResourcesCompat
import com.google.android.material.chip.ChipGroup
import com.velora.multiclone.core.Clone
import top.niunaijun.blackbox.core.VpnOnly
import java.util.Locale

/**
 * 0.2.30 «فقط با VPN» as its own page (owner: «همین صفحهٔ انتخاب VPN» — was three plain dialogs on
 * the copy's detail screen). Top: a live card (VPN connected, the VPN app running when Usage
 * access allows, the exit IP and country, and whether this copy would get online right now with
 * the choice below). Then four radio cards (a VPN app — suggested; exit country; IP / range; any
 * VPN), the part for the chosen one (VPN apps with their icons, country chips + manual codes, an
 * LTR IP field with «IP فعلی»), and at the bottom «ذخیره» (gold) and «خاموش کردن». Saving stops
 * a running copy so its next start uses the rule.
 */
class VpnRuleActivity : HzScreen() {
    companion object {
        const val EXTRA_PKG = "pkg"
        const val EXTRA_SLOT = "slot"
        const val EXTRA_LABEL = "label"

        private const val MODE_APP = 0
        private const val MODE_COUNTRY = 1
        private const val MODE_IP = 2
        private const val MODE_ANY = 3

        private const val SCOPE_ONE = 0
        private const val SCOPE_ALL = 1

        private val CHIP_CODES = listOf("DE", "NL", "FI", "US", "GB", "FR", "SE", "TR", "CA", "AE")
        private val COUNTRY_TOKEN = Regex("!?[A-Za-z]{2}")
        private val IP_TOKEN = Regex("[0-9a-fA-F:.]*[0-9][0-9a-fA-F:.]*\\*?")

        private fun tokens(text: String): List<String> =
            text.split(Regex("[,،\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }

        /** The saved rule in plain words, for the detail screen under the switch. */
        fun summary(ctx: Context, rule: String): String {
            val t = tokens(rule)
            if (t.isEmpty()) return ctx.getString(R.string.vpn_rule_any)
            val app = t.firstOrNull { it.startsWith("app:") }?.substring(4)
            if (app != null) return ctx.getString(R.string.vpn_rule_app, appLabel(ctx, app))
            if (t.all { COUNTRY_TOKEN.matches(it) }) return ctx.getString(R.string.vpn_rule_country, countries(ctx, t))
            return ctx.getString(R.string.vpn_rule_ip, "\u2066" + t.joinToString(", ") + "\u2069")
        }

        private fun countries(ctx: Context, codes: List<String>): String = codes.joinToString("، ") { c ->
            if (c.equals("!IR", true)) ctx.getString(R.string.vpn_chip_not_ir)
            else countryName(c)
        }

        private fun countryName(code: String): String {
            val neg = code.startsWith("!")
            val cc = code.removePrefix("!").uppercase(Locale.ROOT)
            val name = Locale("", cc).getDisplayCountry(Locale("fa")).ifEmpty { cc }
            return if (neg) "جز $name" else name
        }

        private fun appLabel(ctx: Context, pkg: String): String = runCatching {
            ctx.packageManager.getApplicationInfo(pkg, 0).loadLabel(ctx.packageManager).toString()
        }.getOrDefault(pkg)
    }

    override val titleRes = R.string.vpn_rule_title

    private var pkg = ""
    private var slot = -1
    private var label = ""
    private var wasOn = false
    private var scope = SCOPE_ONE
    private var pkgRuleOn = false

    // the choice being edited (kept across rebuilds on resume)
    private var mode = MODE_APP
    private var chosenApp: String? = null
    private var countryText = "!IR"
    private var ipText = ""

    // live status
    private var checking = false
    private var loaded = false
    private var vpnUp = false
    private var activeApps: Set<String>? = null
    private var exitIp: String? = null
    private var exitCc: String? = null
    private var vpnApps: List<Array<String>> = emptyList()

    private var statusLines: LinearLayout? = null
    private var verdictView: TextView? = null
    private var chips: List<Pair<String, TextView>> = emptyList()
    private lateinit var bar: LinearLayout
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pkg = intent.getStringExtra(EXTRA_PKG).orEmpty()
        slot = intent.getIntExtra(EXTRA_SLOT, -1)
        if (pkg.isEmpty() || slot < 0) { finish(); return }
        label = intent.getStringExtra(EXTRA_LABEL) ?: Engine.appLabel(this, pkg)
        val src = VpnOnly.source(slot, pkg)
        wasOn = src != VpnOnly.SRC_NONE
        pkgRuleOn = VpnOnly.isPkgOn(pkg)
        scope = if (src == VpnOnly.SRC_PKG) SCOPE_ALL else SCOPE_ONE
        readSaved(if (wasOn) VpnOnly.effectiveText(slot, pkg) else null)

        // the save / turn-off bar stays at the bottom, over the scrolling page
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(16), dp(18), dp(16), dp(14))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.BLACK, Color.argb(235, 0, 0, 0), Color.TRANSPARENT),
            )
        }
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        content.setPadding(content.paddingLeft, content.paddingTop, content.paddingRight, dp(120))
    }

    private fun readSaved(rule: String?) {
        val t = tokens(rule.orEmpty())
        val app = t.firstOrNull { it.startsWith("app:") }?.substring(4)
        when {
            app != null -> { mode = MODE_APP; chosenApp = app }
            rule == null -> mode = if (VpnOnly.appModeSupported()) MODE_APP else MODE_COUNTRY
            t.isEmpty() -> mode = MODE_ANY
            t.all { COUNTRY_TOKEN.matches(it) } -> { mode = MODE_COUNTRY; countryText = t.joinToString(" ") { it.uppercase(Locale.ROOT) } }
            else -> { mode = MODE_IP; ipText = t.joinToString(", ") }
        }
        if (mode == MODE_APP && !VpnOnly.appModeSupported()) mode = MODE_COUNTRY
    }

    override fun build() {
        if (pkg.isEmpty() || slot < 0) return
        vpnApps = VpnOnly.vpnApps(this)
        buildStatus()
        section(getString(R.string.vpn_section_scope))
        scopeCard(SCOPE_ONE, getString(R.string.vpn_scope_one), getString(R.string.vpn_scope_one_desc))
        scopeCard(SCOPE_ALL, getString(R.string.vpn_scope_all, label), getString(R.string.vpn_scope_all_desc))
        section(getString(R.string.vpn_section_mode))
        modeCard(MODE_APP, R.drawable.hz_ic_apps, R.string.vpn_card_app, R.string.vpn_card_app_desc, recommended = true)
        modeCard(MODE_COUNTRY, R.drawable.hz_ic_send, R.string.vpn_card_country, R.string.vpn_card_country_desc)
        modeCard(MODE_IP, R.drawable.hz_ic_db, R.string.vpn_card_ip, R.string.vpn_card_ip_desc)
        modeCard(MODE_ANY, R.drawable.hz_ic_shield, R.string.vpn_card_any, R.string.vpn_card_any_desc)
        when (mode) {
            MODE_APP -> buildApps()
            MODE_COUNTRY -> buildCountry()
            MODE_IP -> buildIp()
        }
        buildBar()
    }

    override fun onResume() {
        super.onResume()
        // Usage access may have just been given in Settings: check again on every return
        if (pkg.isNotEmpty()) refreshStatus()
    }

    private fun rebuild() {
        content.removeAllViews()
        build()
    }

    // ---- live status ----

    private fun buildStatus() {
        val p = panel(6)
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(getString(R.string.vpn_status_title), 15f, bold = true, color = getColor(R.color.hz_gold)), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(pill(getString(R.string.vpn_refresh)) { refreshStatus() }.apply { minWidth = dp(72); minHeight = dp(36) })
        p.addView(head, LinearLayout.LayoutParams(-1, -2))
        statusLines = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        p.addView(statusLines, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        verdictView = text("", 16f, bold = true)
        p.addView(verdictView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        p.addView(text(getString(R.string.vpn_verdict_note), 12f, color = dim), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        renderStatus()
    }

    private fun renderStatus() {
        val lines = statusLines ?: return
        lines.removeAllViews()
        if (!loaded) {
            lines.addView(text(getString(R.string.vpn_status_checking), 14f, color = dim))
        } else {
            lines.addView(statusLine(if (vpnUp) "●" else "○", getString(if (vpnUp) R.string.vpn_status_on else R.string.vpn_status_off), vpnUp))
            val apps = activeApps
            val appLine = when {
                apps == null -> getString(R.string.vpn_status_app_unknown)
                apps.isEmpty() -> getString(R.string.vpn_status_app_none)
                else -> getString(R.string.vpn_status_app, apps.joinToString("، ") { a -> appName(a) })
            }
            lines.addView(statusLine("•", appLine, null))
            val ip = exitIp
            val exit = if (ip == null) getString(R.string.vpn_status_exit_unknown)
            else getString(R.string.vpn_status_exit, "\u2066$ip\u2069", exitCc?.let { countryName(it) } ?: "؟")
            lines.addView(statusLine("•", exit, null))
        }
        val v = verdictView ?: return
        val verdict: Boolean? = if (!loaded || checking) null
        else VpnOnly.verdict(ruleText() ?: "app:", vpnUp, activeApps, exitIp, exitCc)
        v.text = getString(
            when (verdict) { true -> R.string.vpn_verdict_yes; false -> R.string.vpn_verdict_no; null -> if (checking) R.string.vpn_status_checking else R.string.vpn_verdict_unknown }
        )
        v.setTextColor(
            when (verdict) { true -> Color.parseColor("#FF7BD88F"); false -> Color.parseColor("#FFFF8A80"); null -> dim }
        )
    }

    private fun statusLine(mark: String, s: String, good: Boolean?): View {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(3), 0, dp(3)) }
        val color = when (good) { true -> Color.parseColor("#FF7BD88F"); false -> Color.parseColor("#FFFF8A80"); null -> getColor(R.color.hz_gold) }
        r.addView(text(mark, 14f, color = color).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
            LinearLayout.LayoutParams(dp(18), -2))
        r.addView(text(s, 14f), LinearLayout.LayoutParams(0, -2, 1f))
        return r
    }

    private fun refreshStatus() {
        if (checking) return
        checking = true
        renderStatus()
        val app = applicationContext
        Thread({
            val net = runCatching { VpnOnly.vpnNetwork(app) }.getOrNull()
            val active = runCatching { VpnOnly.activeVpnApps(app) }.getOrNull()
            val ip = runCatching { VpnOnly.exitIp(net) }.getOrNull()
            val cc = runCatching { VpnOnly.exitCountry(net) }.getOrNull()
            runOnUiThread {
                checking = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                vpnUp = net != null
                activeApps = active
                exitIp = ip
                exitCc = cc
                loaded = true
                renderStatus()
            }
        }, "hamzad-vpn-status").start()
    }

    private fun appName(p: String): String = vpnApps.firstOrNull { it[0] == p }?.get(1) ?: appLabel(this, p)

    // ---- the four choices ----

    private fun modeCard(m: Int, icon: Int, title: Int, desc: Int, recommended: Boolean = false) {
        val supported = m != MODE_APP || VpnOnly.appModeSupported()
        val selected = mode == m
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(72)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = if (selected) GoldEdgeDrawable(radiusDp = 18f, strokeDp = 2.2f)
            else GoldEdgeDrawable(radiusDp = 18f, strokeDp = 1f, edgeAlpha = 110)
            alpha = if (supported) 1f else 0.5f
        }
        card.addView(ImageView(this).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(getColor(R.color.hz_gold))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(getString(title), 16f, bold = true))
        if (recommended && supported) {
            head.addView(text(getString(R.string.vpn_card_recommended), 11f, bold = true, color = getColor(R.color.hz_on_gold)).apply {
                background = GoldPillDrawable()
                setPadding(dp(8), dp(3), dp(8), dp(3))
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        }
        col.addView(head)
        val descText = getString(if (supported) desc else R.string.vpn_card_app_old)
        col.addView(text(descText, 13f, color = dim), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        card.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(RadioButton(this).apply {
            isChecked = selected
            isClickable = false; isFocusable = false
            buttonTintList = ColorStateList.valueOf(getColor(R.color.hz_gold))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        card.contentDescription = getString(title) + "، " + descText + "، " +
            getString(if (selected) R.string.vpn_selected else R.string.vpn_not_selected)
        if (supported) {
            card.isClickable = true; card.isFocusable = true
            card.foreground = ripple()
            card.setOnClickListener { if (mode != m) { mode = m; rebuild() } }
        }
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun scopeCard(sc: Int, title: String, desc: String) {
        val selected = scope == sc
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(64)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = if (selected) GoldEdgeDrawable(radiusDp = 18f, strokeDp = 2.2f)
            else GoldEdgeDrawable(radiusDp = 18f, strokeDp = 1f, edgeAlpha = 110)
            isClickable = true; isFocusable = true
            foreground = ripple()
            contentDescription = title + "، " + desc + "، " +
                getString(if (selected) R.string.vpn_selected else R.string.vpn_not_selected)
            setOnClickListener { if (scope != sc) { scope = sc; rebuild() } }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(title, 16f, bold = true))
        col.addView(text(desc, 13f, color = dim), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        card.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(RadioButton(this).apply {
            isChecked = selected
            isClickable = false; isFocusable = false
            buttonTintList = ColorStateList.valueOf(getColor(R.color.hz_gold))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun ripple() = TypedValue().let { tv ->
        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        getDrawable(tv.resourceId)
    }

    // ---- VPN app ----

    private fun buildApps() {
        section(getString(R.string.vpn_section_app))
        if (!VpnOnly.usageAccess(this)) {
            val g = panel()
            g.addView(text(getString(R.string.vpn_usage_title), 16f, bold = true, color = getColor(R.color.hz_gold)))
            g.addView(text(getString(R.string.vpn_usage_short), 13f, color = dim), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            g.addView(text(getString(R.string.vpn_usage_steps), 14f), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            goldButton(g, getString(R.string.vpn_usage_open)) {
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
            }.apply { contentDescription = getString(R.string.vpn_usage_open) }
        }
        val p = panel()
        if (vpnApps.isEmpty()) {
            p.addView(text(getString(R.string.vpn_no_apps), 14f, color = dim), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(6) })
            return
        }
        for (a in vpnApps) {
            val sel = chosenApp.equals(a[0], ignoreCase = true)
            val check = text(if (sel) "✓" else "", 20f, bold = true, color = getColor(R.color.hz_gold)).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                minWidth = dp(24)
            }
            val r = row(p, appIcon(a[0]), a[1], trailing = check) {
                chosenApp = a[0]
                rebuild()
            }
            r.contentDescription = a[1] + "، " + getString(if (sel) R.string.vpn_selected else R.string.vpn_not_selected)
        }
    }

    // ---- exit country ----

    private fun buildCountry() {
        section(getString(R.string.vpn_section_country))
        val p = panel()
        val group = ChipGroup(this).apply {
            chipSpacingHorizontal = dp(8)
            chipSpacingVertical = dp(8)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val names = resources.getStringArray(R.array.vpn_country_names)
        val list = ArrayList<Pair<String, TextView>>()
        lateinit var input: EditText
        fun chip(code: String, name: String) {
            val c = pill(name) {
                val now = tokens(countryText).map { it.uppercase(Locale.ROOT) }.toMutableList()
                val next: List<String> = if (code == "!IR") {
                    if (now.contains("!IR")) now.filter { it != "!IR" } else listOf("!IR")
                } else {
                    val rest = now.filter { it != "!IR" }.toMutableList()
                    if (rest.contains(code)) rest.remove(code) else rest.add(code)
                    rest
                }
                input.setText(next.joinToString(" "))
            }
            list.add(code to c)
            group.addView(c)
        }
        chip("!IR", getString(R.string.vpn_chip_not_ir))
        CHIP_CODES.forEachIndexed { i, code -> chip(code, names.getOrElse(i) { code }) }
        chips = list
        p.addView(group, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        input = ltrInput(countryText, getString(R.string.vpn_country_manual), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) {
            countryText = it
            styleChips()
            renderStatus()
        }
        p.addView(input, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(12) })
        p.addView(text(getString(R.string.vpn_country_help), 12f, color = dim), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        styleChips()
    }

    private fun styleChips() {
        val on = tokens(countryText).map { it.uppercase(Locale.ROOT) }.toSet()
        for ((code, v) in chips) {
            val sel = code in on
            v.background = if (sel) GoldPillDrawable() else GoldEdgeDrawable(radiusDp = 20f, strokeDp = 1f, edgeAlpha = 200)
            v.setTextColor(if (sel) getColor(R.color.hz_on_gold) else Color.WHITE)
            v.contentDescription = v.text.toString() + "، " + getString(if (sel) R.string.vpn_selected else R.string.vpn_not_selected)
        }
    }

    // ---- IP ----

    private fun buildIp() {
        section(getString(R.string.vpn_section_ip))
        val p = panel()
        val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        lateinit var input: EditText
        input = ltrInput(ipText, getString(R.string.vpn_ip_manual), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) {
            ipText = it
            renderStatus()
        }
        line.addView(input, LinearLayout.LayoutParams(0, dp(52), 1f))
        line.addView(pill(getString(R.string.vpn_ip_current)) {
            val ip = exitIp
            if (ip == null) Toast.makeText(this, R.string.vpn_ip_none, Toast.LENGTH_SHORT).show()
            else input.setText(ip)
        }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        p.addView(line, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        p.addView(text(getString(R.string.vpn_ip_help), 12f, color = dim), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
    }

    private fun ltrInput(value: String, hintText: String, type: Int, changed: (String) -> Unit): EditText = EditText(this).apply {
        setText(value)
        hint = hintText
        inputType = type
        isSingleLine = true
        textSize = 16f
        setTextColor(Color.WHITE)
        setHintTextColor(Color.argb(120, 255, 255, 255))
        typeface = ResourcesCompat.getFont(this@VpnRuleActivity, R.font.vazirmatn_regular)
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        textDirection = View.TEXT_DIRECTION_LTR
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        background = GoldEdgeDrawable(radiusDp = 14f, strokeDp = 1f, edgeAlpha = 170)
        setPadding(dp(14), 0, dp(14), 0)
        contentDescription = hintText
        filters = arrayOf(android.text.InputFilter.LengthFilter(300))
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { changed(s?.toString().orEmpty()) }
        })
    }

    // ---- save / off ----

    private fun buildBar() {
        bar.removeAllViews()
        val save = barButton(getString(R.string.vpn_save), filled = true) { save(true) }
        bar.addView(save, LinearLayout.LayoutParams(0, dp(56), 2f))
        if (wasOn) {
            val offText = if (scope == SCOPE_ONE && pkgRuleOn && VpnOnly.source(slot, pkg) == VpnOnly.SRC_PKG)
                R.string.vpn_exclude_this else R.string.vpn_turn_off
            val off = barButton(getString(offText), filled = false) { save(false) }
            bar.addView(off, LinearLayout.LayoutParams(0, dp(56), 1f).apply { marginStart = dp(10) })
        }
    }

    private fun barButton(s: String, filled: Boolean, onClick: () -> Unit): TextView =
        text(s, 16f, bold = true, color = if (filled) getColor(R.color.hz_on_gold) else Color.WHITE).apply {
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            background = if (filled) GoldPillDrawable() else GoldEdgeDrawable(radiusDp = 28f, strokeDp = 1.2f, edgeAlpha = 220)
            foreground = ripple()
            maxLines = 1
            isClickable = true; isFocusable = true
            contentDescription = s
            setOnClickListener { onClick() }
        }

    /** The rule for the current choice, or null when it is not complete. */
    private fun ruleText(): String? = when (mode) {
        MODE_APP -> chosenApp?.let { "app:$it" }
        MODE_COUNTRY -> tokens(countryText).takeIf { t -> t.isNotEmpty() && t.all { COUNTRY_TOKEN.matches(it) } }
            ?.joinToString(" ") { it.uppercase(Locale.ROOT) }
        MODE_IP -> tokens(ipText).takeIf { t -> t.isNotEmpty() && t.all { IP_TOKEN.matches(it) } }?.joinToString(", ")
        else -> ""
    }

    private fun save(on: Boolean) {
        if (saving) return
        val rule: String? = if (on) ruleText() else null
        if (on && rule == null) {
            val err = when (mode) { MODE_APP -> R.string.vpn_err_app; MODE_COUNTRY -> R.string.vpn_err_country; else -> R.string.vpn_err_ip }
            Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            return
        }
        saving = true
        val c = Clone(pkg, slot, Engine.appLabel(this, pkg))
        val shown = if (rule.isNullOrEmpty()) null else summary(this, rule)
        val app = applicationContext
        val who = label
        val sc = scope
        Engine.run({
            val copies = Engine.listClones(app).filter { it.packageName == pkg }
            val before = copies.associate { it.slot to VpnOnly.source(it.slot, pkg) }
            if (sc == SCOPE_ALL) {
                VpnOnly.setPkgOn(pkg, on, rule)
                if (on) {
                    // this copy follows the app-wide rule too (no own rule, not excluded)
                    VpnOnly.setOn(slot, pkg, false)
                    VpnOnly.setOptOut(slot, pkg, false)
                }
            } else if (on) {
                VpnOnly.setOn(slot, pkg, true, rule)
            } else {
                VpnOnly.setOn(slot, pkg, false)
                // an app-wide rule would still apply: «only this copy» = an exception for it
                if (VpnOnly.isPkgOn(pkg)) VpnOnly.setOptOut(slot, pkg, true)
            }
            // stop every running copy whose effective rule changed, so its next start reads it
            var stopped = false
            for (cl in copies) {
                val changed = cl.slot == slot || before[cl.slot] == VpnOnly.SRC_PKG ||
                    VpnOnly.source(cl.slot, pkg) == VpnOnly.SRC_PKG
                if (changed && CloneStatus.running(cl)) { Engine.stop(cl); stopped = true }
            }
            stopped
        }) { result ->
            saving = false
            val msg = when {
                result.isFailure -> getString(R.string.vpn_only_failed)
                !on && sc == SCOPE_ALL -> getString(R.string.vpn_only_off_all, who)
                !on && pkgRuleOn -> getString(R.string.vpn_only_excluded, who)
                !on -> getString(R.string.vpn_only_off, who)
                sc == SCOPE_ALL && !result.getOrDefault(false) -> getString(R.string.vpn_only_on_all, who)
                result.getOrDefault(false) -> getString(R.string.vpn_saved_stopped, who)
                shown == null -> getString(R.string.vpn_only_on, who)
                else -> getString(R.string.vpn_only_on_ip, who, shown)
            }
            Toast.makeText(app, msg, Toast.LENGTH_LONG).show()
            if (result.isSuccess && !isFinishing) finish()
        }
    }
}
