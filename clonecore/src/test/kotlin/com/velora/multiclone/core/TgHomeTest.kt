package com.velora.multiclone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.2.50 messenger-style home rules (TgHomeRules). */
class TgHomeTest {
    private val a = "com.a@0"; private val b = "com.b@0"; private val c = "com.c@0"; private val d = "com.d@1"
    private val live = listOf(a, b, c, d)

    @Test fun styleDefaultsToTelegram() {
        assertEquals("telegram", TgHomeRules.style(null))
        assertEquals("telegram", TgHomeRules.style("x"))
        assertEquals("telegram", TgHomeRules.style("telegram"))
        assertEquals("classic", TgHomeRules.style("classic"))
    }

    @Test fun noFoldersNoTabs() {
        assertTrue(TgHomeRules.tabs(HomeLayout(), live).isEmpty())
    }

    @Test fun tabsAllThenFolders() {
        val l = HomeLayout(top = listOf(a, HomeLayouts.folderRef("f1"), d), folders = listOf(HomeFolder("f1", "کار", listOf(b, c))))
        val t = TgHomeRules.tabs(l, live)
        assertEquals(listOf(null, "f1"), t.map { it.folderId })
        assertEquals(listOf("همه", "کار"), t.map { it.title })
        assertTrue(t.all { it.unread == 0 })
    }

    @Test fun rowsAllFlattensFoldersInPlaceAndPinsFirst() {
        val l = HomeLayout(top = listOf(a, HomeLayouts.folderRef("f1"), d), folders = listOf(HomeFolder("f1", "کار", listOf(c, b))))
        assertEquals(listOf(a, c, b, d), TgHomeRules.rows(l, live, emptyList(), null))
        assertEquals(listOf(d, b, a, c), TgHomeRules.rows(l, live, listOf(d, b), null))
    }

    @Test fun rowsOfAFolderOnlyItsCopies() {
        val l = HomeLayout(top = listOf(a, HomeLayouts.folderRef("f1"), d), folders = listOf(HomeFolder("f1", "کار", listOf(c, b))))
        assertEquals(listOf(c, b), TgHomeRules.rows(l, live, emptyList(), "f1"))
        assertEquals(listOf(b, c), TgHomeRules.rows(l, live, listOf(b, a), "f1"))
    }

    @Test fun rowsWithEmptyLayoutKeepListOrder() {
        assertEquals(live, TgHomeRules.rows(HomeLayout(), live, emptyList(), null))
        assertEquals(listOf(c, a, b, d), TgHomeRules.rows(HomeLayout(), live, listOf(c, "gone@0"), null))
    }

    @Test fun filterFoldsArabicLetters() {
        val items = listOf("تلگرام" to "org.telegram.messenger", "كلاب هاوس" to "com.clubhouse", "واتساپ ۲" to "com.whatsapp")
        assertEquals(listOf("كلاب هاوس"), TgHomeRules.filter(items, "کلاب", { it.first }, { it.second }).map { it.first })
        assertEquals(listOf("تلگرام"), TgHomeRules.filter(items, "TELEGRAM", { it.first }, { it.second }).map { it.first })
        assertEquals(3, TgHomeRules.filter(items, "  ", { it.first }, { it.second }).size)
    }

    @Test fun jalaliKnownDates() {
        assertEquals(Triple(1405, 10, 12), TgHomeRules.gregorianToJalali(2027, 1, 2))
        assertEquals(Triple(1405, 1, 1), TgHomeRules.gregorianToJalali(2026, 3, 21))
        assertEquals(Triple(1404, 12, 29), TgHomeRules.gregorianToJalali(2026, 3, 20))
        assertEquals(Triple(1403, 1, 1), TgHomeRules.gregorianToJalali(2024, 3, 20))
        assertEquals(Triple(2027, 1, 2), TgHomeRules.civil(20820))
        assertEquals(Triple(1970, 1, 1), TgHomeRules.civil(0))
    }

    @Test fun timeLabelTable() {
        val tehran = 12_600_000L // +03:30
        // 2027-01-02 12:00 +0330 = 08:30 UTC
        val now = 20820L * 86_400_000L + (8 * 60 + 30) * 60_000L
        assertEquals("", TgHomeRules.timeLabel(now, null, tehran))
        assertEquals("", TgHomeRules.timeLabel(now, 0L, tehran))
        assertEquals("۰۹:۰۵", TgHomeRules.timeLabel(now, now - (2 * 60 + 55) * 60_000L, tehran))
        // 00:10 local on 2027-01-02 is still today; 23:50 local the day before is «دیروز»
        assertEquals("۰۰:۱۰", TgHomeRules.timeLabel(now, now - (11 * 60 + 50) * 60_000L, tehran))
        assertEquals("دیروز", TgHomeRules.timeLabel(now, now - (12 * 60 + 10) * 60_000L, tehran))
        // 2026-12-29 is a Tuesday
        assertEquals("سه‌شنبه", TgHomeRules.timeLabel(now, now - 4 * 86_400_000L, tehran))
        // 2026-12-24 = 1405/10/03
        assertEquals("۳ دی", TgHomeRules.timeLabel(now, now - 9 * 86_400_000L, tehran))
        // 2026-01-02 = 1404/10/12
        assertEquals("۱۴۰۴/۱۰/۱۲", TgHomeRules.timeLabel(now, now - 365 * 86_400_000L, tehran))
    }

    @Test fun pinAllRule() {
        assertTrue(TgHomeRules.pinAll(listOf(a, b), listOf(a)))
        assertFalse(TgHomeRules.pinAll(listOf(a, b), listOf(b, a, c)))
    }
}
