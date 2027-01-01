package com.velora.multiclone.core.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.2.46: a restore goes into the copies the phone already has; duplicates of 0.2.45 are found. */
class RestoreMatchTest {
    private fun b(pkg: String, slot: Int, name: String? = null, own: String? = null, vararg ids: String) =
        RestoreMatch.Backed("$pkg@$slot", pkg, slot, name, (listOfNotNull(own?.let { "c:$it" }) + ids).toSet(), own?.let { "c:$it" })
    private fun p(pkg: String, slot: Int, name: String? = null, own: String? = null, vararg ids: String) =
        RestoreMatch.Phone(pkg, slot, name, (listOfNotNull(own?.let { "c:$it" }) + ids).toSet(), own?.let { "c:$it" })

    @Test fun legacyBackupIntoSameSlots() {
        // owner's case: bridge 0.2.36e backup (no ids) into 0.2.45 copies restored earlier (no ids)
        val m = RestoreMatch.match(listOf(b("hark", 0), b("hark", 1, "کار"), b("wa", 0)),
            listOf(p("hark", 0), p("hark", 1, "کار"), p("wa", 0), p("wa", 3)))
        assertEquals(RestoreMatch.Match(0, RestoreMatch.BY_SLOT_NAME), m["hark@0"])
        assertEquals(RestoreMatch.Match(1, RestoreMatch.BY_SLOT_NAME), m["hark@1"])
        assertEquals(0, m["wa@0"]!!.slot)
    }

    @Test fun idWinsOverSlot() {
        val m = RestoreMatch.match(listOf(b("hark", 0, own = "A")), listOf(p("hark", 0, own = "X"), p("hark", 5, own = "A")))
        assertEquals(RestoreMatch.Match(5, RestoreMatch.BY_ID), m["hark@0"])
    }

    @Test fun sourceIdMatchesCopyRestoredOnAnotherPhone() {
        // phone B's copy D came from A; B's backup of D restored on A finds A's copy A
        val m = RestoreMatch.match(listOf(b("hark", 2, own = "D", ids = arrayOf("c:A"))), listOf(p("hark", 0, own = "A")))
        assertEquals(RestoreMatch.Match(0, RestoreMatch.BY_ID), m["hark@2"])
    }

    @Test fun differentIdsNeverFallBack() {
        val m = RestoreMatch.match(listOf(b("hark", 0, own = "A")), listOf(p("hark", 0, own = "Z")))
        assertNull(m["hark@0"])
    }

    @Test fun legacyIdNeverRulesOut() {
        val m = RestoreMatch.match(listOf(b("hark", 0, ids = arrayOf("b:old/hark@0"))), listOf(p("hark", 0, own = "Z")))
        assertEquals(RestoreMatch.Match(0, RestoreMatch.BY_SLOT_NAME), m["hark@0"])
    }

    @Test fun renamedAndMovedCopies() {
        val m = RestoreMatch.match(listOf(b("t", 0, "شخصی"), b("t", 1, "کار")), listOf(p("t", 4, "شخصی"), p("t", 1, "کار تازه")))
        assertEquals(RestoreMatch.Match(4, RestoreMatch.BY_NAME), m["t@0"])
        assertEquals(RestoreMatch.Match(1, RestoreMatch.BY_SLOT), m["t@1"])
    }

    @Test fun eachPhoneCopyOnce() {
        val m = RestoreMatch.match(listOf(b("t", 0, own = "A"), b("t", 1, own = "B", ids = arrayOf("c:A"))), listOf(p("t", 0, own = "A")))
        assertEquals(0, m["t@0"]!!.slot)
        assertNull(m["t@1"])
    }

    @Test fun draftDefaultsToReplaceAndCanMakeNew() {
        val j = RestoreJob.draft("j", 1, listOf(
            RestoreJob.Companion.Entry("t@0", "t", "T", 10, 2, false, matchSlot = 0, matchHow = "slot+name"),
            RestoreJob.Companion.Entry("t@1", "t", "T2", 10, 1, false),
            RestoreJob.Companion.Entry("u@0", "u", "U", 10, -1, false, matchSlot = 0, matchHow = "slot")))
        val a = j.item("t@0")!!
        assertTrue(a.replace); assertEquals(0, a.targetSlot)
        assertTrue(j.item("u@0")!!.selected)
        assertEquals(listOf("t@0", "u@0"), j.matchedSelected().map { it.key })
        assertTrue(j.setReplace("t@0", false)); assertEquals(2, a.targetSlot); assertFalse(a.replace)
        assertFalse(j.setReplace("u@0", false)) // no free slot: stays «جایگزینی»
        assertTrue(j.item("u@0")!!.replace)
        assertTrue(j.setReplace("t@0", true))
        // survives the job file
        val d = RestoreJob.decode(j.encode())
        assertEquals(0, d.item("t@0")!!.matchSlot); assertTrue(d.item("t@0")!!.replace); assertEquals(2, d.item("t@0")!!.newSlot)
        // the runner's slot: the matched copy even though it is installed
        d.start(); val i = d.next()!!; d.markRunning(i)
        assertEquals(0, d.slotFor(i, setOf(0, 1), 100))
    }

    @Test fun duplicatesOf045() {
        fun c(slot: Int, at: Long, job: String?, id: String?, name: String? = null) =
            DuplicateFinder.Copy("hark", slot, name, null, emptySet(), at, job, id)
        val pairs = DuplicateFinder.find(listOf(
            c(0, 100, "r1", "aaaaaaaaaaaaaaaa"), c(1, 100, "r1", "bbbbbbbbbbbbbbbb"),
            c(2, 200, "r2", "aaaaaaaaaaaaaaaa"), c(3, 200, "r2", "bbbbbbbbbbbbbbbb"),
            c(4, 0, null, null)))
        assertEquals(listOf(0 to 2, 1 to 3), pairs.map { it.original.slot to it.duplicate.slot })
        assertTrue(pairs.none { it.sure })
    }

    @Test fun sureDuplicatesBySource() {
        fun c(slot: Int, at: Long, own: String, vararg src: String) =
            DuplicateFinder.Copy("t", slot, null, "c:$own", src.toSet(), at, "r$at", null)
        val pairs = DuplicateFinder.find(listOf(c(0, 100, "X", "b:i/t@0"), c(2, 300, "Y", "b:i/t@0"), c(1, 100, "Z", "b:i/t@1")))
        assertEquals(1, pairs.size)
        assertEquals(0, pairs[0].original.slot); assertEquals(2, pairs[0].duplicate.slot); assertTrue(pairs[0].sure)
    }

    @Test fun differentIdentitiesAreNotDuplicates() {
        fun c(slot: Int, at: Long, job: String, id: String) = DuplicateFinder.Copy("t", slot, null, null, emptySet(), at, job, id)
        assertTrue(DuplicateFinder.find(listOf(c(0, 1, "r1", "aaaaaaaaaaaaaaaa"), c(1, 2, "r2", "cccccccccccccccc"))).isEmpty())
    }

    @Test fun manifestCarriesIds() {
        val e = BackupManifest.Entry("com.t.app", 0, "T", cloneId = "abc", lineage = listOf("b:x/com.t.app@0"))
        val m = BackupManifest(appVersionName = "0.2.46", appVersionCode = 49, createdAt = 1, device = BackupManifest.Device("g", "p", 35, "i"), clones = listOf(e))
        val back = BackupManifest.parse(m.toJson()).clones[0]
        assertEquals("abc", back.cloneId); assertEquals(listOf("b:x/com.t.app@0"), back.lineage)
        assertEquals(listOf("c:abc", "b:x/com.t.app@0", "b:i/com.t.app@0"), RestoreMatch.sourcesOf(back.cloneId, back.lineage, "i", back.key))
    }
}
