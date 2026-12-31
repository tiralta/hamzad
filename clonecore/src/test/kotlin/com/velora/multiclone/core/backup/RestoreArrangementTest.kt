package com.velora.multiclone.core.backup

import com.velora.multiclone.core.HomeFolder
import com.velora.multiclone.core.HomeLayout
import com.velora.multiclone.core.HomeLayouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.2.41 (owner, phone: copies came back in another order, some missing): the copy-by-copy restore
 * must give the backup's arrangement however the copies are committed, failed copies get one more
 * try, and «مورد علاقه» travels in the manifest.
 */
class RestoreArrangementTest {
    private val a0 = "com.hark.android@0"
    private val a1 = "com.hark.android@1"
    private val f7 = "com.facebook.aura@7"
    private val backup = HomeLayout(listOf(a1, HomeLayouts.folderRef("f1"), f7), listOf(HomeFolder("f1", "کار", listOf(a0))))

    private fun ident(vararg k: String) = k.associateWith { it }

    @Test fun placingEachCopyAsItIsCommittedLosesTheOrder() {
        // what 0.2.38-0.2.40 did: one copy at a time, in archive order (a0, a1, f7)
        var l = HomeLayout()
        for (k in listOf(a0, a1, f7)) l = HomeLayouts.restore(l, backup, ident(k))
        assertNotEquals(HomeLayouts.normalize(backup).top.map { HomeLayouts.folderIdOf(it) ?: it },
            l.top.map { e -> HomeLayouts.folderIdOf(e)?.let { "f1" } ?: e })
    }

    @Test fun placingEveryRestoredCopyTogetherKeepsTheBackupsArrangement() {
        var l = HomeLayout()
        val done = ArrayList<String>()
        for (k in listOf(a0, a1, f7)) {
            done += k
            l = HomeLayouts.restoreAgain(l, backup, ident(*done.toTypedArray()))
        }
        assertEquals(3, l.top.size)
        assertEquals(a1, l.top[0])
        assertTrue(HomeLayouts.isFolderRef(l.top[1]))
        assertEquals(f7, l.top[2])
        assertEquals(listOf(a0), l.folders.single().members)
        assertEquals("کار", l.folders.single().name)
    }

    @Test fun phoneOwnArrangementStaysFirstAndUntouched() {
        val own = "org.telegram.messenger@0"
        val phone = HomeLayout(listOf(own))
        var l = phone
        val done = ArrayList<String>()
        for (k in listOf(f7, a0, a1)) { done += k; l = HomeLayouts.restoreAgain(l, backup, ident(*done.toTypedArray())) }
        assertEquals(own, l.top[0])
        assertEquals(a1, l.top[1])
        assertTrue(HomeLayouts.isFolderRef(l.top[2]))
        assertEquals(f7, l.top[3])
        assertEquals(1, l.folders.size)
    }

    @Test fun partialRestoreKeepsRelativeOrder() {
        // only a1 and f7 done so far: same relative order, no folder yet
        val l = HomeLayouts.restoreAgain(HomeLayout(), backup, ident(f7, a1))
        assertEquals(listOf(a1, f7), l.top)
        assertTrue(l.folders.isEmpty())
    }

    private fun e(key: String, slot: Int) = RestoreJob.Companion.Entry(key, key.substringBefore('@'), key, 10, slot, false)

    @Test fun failedCopyIsRequeuedOnceForAPassingReasonOnly() {
        val j = RestoreJob.draft("j", 1, listOf(e(a0, 0), e(a1, 1), e(f7, 7)))
        j.start()
        val first = j.next()!!; j.markRunning(first); j.markFailed(first, "install failed")
        val second = j.next()!!; j.markRunning(second); j.markFailed(second, "drive")
        assertTrue(j.requeue(first))
        assertFalse(j.requeue(second))
        assertEquals(RestoreJob.State.QUEUED, first.state)
        assertNull(first.error)
        // the retried copy goes to the end of the queue
        assertEquals(f7, j.next()!!.key)
        val third = j.next()!!; j.markRunning(third); j.markCommitting(third, 7); j.markDone(third)
        assertEquals(a0, j.next()!!.key)
    }

    @Test fun doneCopiesInArchiveOrder() {
        val j = RestoreJob.draft("j", 1, listOf(e(a0, 0), e(a1, 1), e(f7, 7)))
        j.start()
        assertTrue(j.restoreNext(f7))
        val x = j.next()!!; j.markRunning(x); j.markCommitting(x, 7); j.markDone(x)
        val y = j.next()!!; j.markRunning(y); j.markCommitting(y, 0); j.markDone(y)
        assertEquals(listOf(a0, f7), j.doneInArchiveOrder().map { it.key })
    }

    @Test fun favoriteTravelsInTheManifest() {
        val m = BackupManifest(
            formatVersion = 2, appVersionName = "0.2.41", appVersionCode = 44, createdAt = 1_767_000_000_000,
            device = BackupManifest.Device("samsung", "SM-A266B", 37, "i"), kind = BackupManifest.KIND_MANUAL,
            clones = listOf(BackupManifest.Entry("com.hark.android", 0, "Hark", favorite = true),
                BackupManifest.Entry("com.facebook.aura", 7, "FB", favorite = false),
                BackupManifest.Entry("org.telegram.messenger", 1, "T")),
        )
        val back = BackupManifest.parse(m.toJson())
        assertEquals(listOf(true, false, null), back.clones.map { it.favorite })
    }

    /** 0.2.42: the copy's device identity flag and the hardware-key note travel in the manifest; old manifests read as before. */
    @Test fun identityAndHardwareKeysTravelInTheManifest() {
        val m = BackupManifest(
            formatVersion = 2, appVersionName = "0.2.42", appVersionCode = 45, createdAt = 1_767_000_000_000,
            device = BackupManifest.Device("samsung", "SM-A266B", 37, "i"), kind = BackupManifest.KIND_MANUAL,
            clones = listOf(BackupManifest.Entry("com.hark.android", 0, "Hark", identity = true, hardwareKeys = false),
                BackupManifest.Entry("com.facebook.aura", 7, "FB", identity = true, hardwareKeys = true),
                BackupManifest.Entry("org.telegram.messenger", 1, "T")),
        )
        val back = BackupManifest.parse(m.toJson())
        assertEquals(listOf(true, true, false), back.clones.map { it.identity })
        assertEquals(listOf(false, true, null), back.clones.map { it.hardwareKeys })
        val old = BackupManifest.parse(m.copy(clones = listOf(BackupManifest.Entry("com.hark.android", 0, "Hark"))).toJson()
            .replace(",\"identity\":true", ""))
        assertEquals(false, old.clones[0].identity)
        assertEquals(null, old.clones[0].hardwareKeys)
    }
}
