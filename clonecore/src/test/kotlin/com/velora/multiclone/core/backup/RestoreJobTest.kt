package com.velora.multiclone.core.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 0.2.38: background restore — queue, cancel, «بازیابی بعدی», resume after a kill, no duplicates. */
class RestoreJobTest {
    private fun job(vararg e: RestoreJob.Companion.Entry) = RestoreJob.draft("j1", 1000, e.toList())
    private fun e(key: String, slot: Int, bytes: Long = 100, missing: Boolean = false) =
        RestoreJob.Companion.Entry(key, key.substringBefore('@'), key, bytes, slot, missing)

    /** Runs the job the way the runner does, with [kill] after a given number of steps. */
    private class FakePhone {
        val installed = HashMap<String, MutableSet<Int>>() // pkg -> slots
        val installs = ArrayList<String>()
        fun install(pkg: String, slot: Int) {
            val s = installed.getOrPut(pkg) { HashSet() }
            if (slot in s) return // the runner never installs twice; the slot is reused
            s += slot; installs += "$pkg@$slot"
        }
    }

    /** One runner step: finish a committing copy, else extract the next one. Returns false when nothing is left. */
    private fun step(j: RestoreJob, phone: FakePhone, crashAfterCommitting: Boolean = false, crashWhileRunning: Boolean = false): Boolean {
        j.committing()?.let { c -> phone.install(c.packageName, c.targetSlot); j.markDone(c); return true }
        val n = j.next() ?: return false
        j.markRunning(n)
        if (crashWhileRunning) throw Killed()
        val slot = j.slotFor(n, phone.installed[n.packageName] ?: emptySet(), 32)!!
        j.markCommitting(n, slot)
        if (crashAfterCommitting) throw Killed()
        phone.install(n.packageName, slot)
        if (crashAfterCommitting) throw Killed()
        j.markDone(n)
        return true
    }

    private class Killed : RuntimeException()

    private fun restart(j: RestoreJob): RestoreJob = RestoreJob.decode(j.encode()).also { it.resumeAfterRestart() }

    @Test
    fun draftSelectsAllRestorableAndStartsInArchiveOrder() {
        val j = job(e("com.a.b@0", 0), e("com.c.d@1", 1), e("com.x.y@0", 0, missing = true))
        assertEquals(2, j.selectedCount())
        j.select("com.c.d@1", false)
        j.start()
        assertEquals(RestoreJob.State.QUEUED, j.item("com.a.b@0")!!.state)
        assertEquals(RestoreJob.State.SKIPPED, j.item("com.c.d@1")!!.state)
        assertEquals(RestoreJob.State.SKIPPED, j.item("com.x.y@0")!!.state)
        assertEquals("com.a.b@0", j.next()!!.key)
        assertEquals(1, j.totalCopies)
    }

    @Test
    fun restoreNextMovesAQueuedCopyToTheFront() {
        val j = job(e("com.a.b@0", 0), e("com.c.d@0", 0), e("com.e.f@0", 0))
        j.start()
        assertTrue(j.restoreNext("com.e.f@0"))
        assertEquals("com.e.f@0", j.next()!!.key)
        j.markRunning(j.next()!!)
        assertFalse(j.restoreNext("com.e.f@0")) // running: not queued any more
    }

    @Test
    fun cancelOnlyQueuedOrRunningAndNeverFinished() {
        val j = job(e("com.a.b@0", 0), e("com.c.d@0", 0), e("com.e.f@0", 0))
        j.start()
        val phone = FakePhone()
        step(j, phone) // a done
        assertNull(j.cancel("com.a.b@0"))
        assertEquals(RestoreJob.State.DONE, j.item("com.a.b@0")!!.state)
        j.markRunning(j.next()!!)
        assertEquals(RestoreJob.State.RUNNING, j.cancel("com.c.d@0"))
        assertEquals(RestoreJob.State.QUEUED, j.cancel("com.e.f@0"))
        assertNull(j.next())
        assertTrue(j.isFinished)
        assertEquals(1, j.totalCopies) // cancelled copies leave the totals
    }

    @Test
    fun killWhileExtractingRequeuesThatCopyOnly() {
        val j = job(e("com.a.b@0", 0), e("com.c.d@0", 0))
        j.start()
        val phone = FakePhone()
        step(j, phone)
        try { step(j, phone, crashWhileRunning = true); fail() } catch (k: Killed) {}
        val r = RestoreJob.decode(j.encode())
        assertEquals(listOf("com.c.d@0"), r.resumeAfterRestart())
        while (step(r, phone)) {}
        assertEquals(listOf("com.a.b@0", "com.c.d@0"), phone.installs)
        assertTrue(r.isFinished)
    }

    @Test
    fun killDuringCommitFinishesIntoTheSameSlotWithoutDuplicate() {
        val j = job(e("com.a.b@0", 0), e("com.a.b@1", 1))
        j.start()
        val phone = FakePhone()
        try { step(j, phone, crashAfterCommitting = true); fail() } catch (k: Killed) {}
        // killed after COMMITTING was saved (before or after the install): the copy is finished in its slot
        val r = restart(j)
        assertEquals(RestoreJob.State.COMMITTING, r.item("com.a.b@0")!!.state)
        while (step(r, phone)) {}
        assertEquals(listOf("com.a.b@0", "com.a.b@1"), phone.installs)
        // and a second restart after the end changes nothing
        val again = restart(r)
        assertFalse(step(again, phone))
        assertEquals(2, phone.installs.size)
    }

    @Test
    fun repeatedKillsNeverInstallTwice() {
        val keys = (0 until 6).map { "com.p$it.app@$it" }
        var j = job(*keys.mapIndexed { i, k -> e(k, i) }.toTypedArray())
        j.start()
        val phone = FakePhone()
        var n = 0
        while (!j.isFinished) {
            try { step(j, phone, crashAfterCommitting = n % 3 == 1, crashWhileRunning = n % 3 == 2) } catch (k: Killed) { j = restart(j) }
            n++
            if (n > 100) fail("does not finish")
        }
        assertEquals(keys.toSet(), phone.installs.toSet())
        assertEquals(keys.size, phone.installs.size)
        assertEquals(keys.size, j.doneCopies)
    }

    @Test
    fun aSlotTakenMeanwhileGetsTheNextFreeOneNotAnotherJobCopysSlot() {
        val j = job(e("com.a.b@0", 0), e("com.a.b@1", 1))
        j.start()
        val first = j.next()!!
        j.markRunning(first)
        // the user made a copy in slot 0 while the restore ran
        assertEquals(2, j.slotFor(first, setOf(0), 32))
        assertEquals(0, j.slotFor(first, emptySet(), 32))
        assertNull(j.slotFor(first, setOf(0, 2), 3))
    }

    @Test
    fun progressIsBytesOfTheCopiesRestored() {
        val j = job(e("com.a.b@0", 0, 300), e("com.c.d@0", 0, 700))
        j.start()
        val a = j.next()!!
        j.markRunning(a)
        j.progress(a, 150)
        assertEquals(150, j.permille)
        assertEquals(a, j.current)
        j.markCommitting(a, 0); j.markDone(a)
        assertEquals(300, j.permille)
        j.cancel("com.c.d@0")
        assertEquals(1000, j.permille)
    }

    @Test
    fun encodeDecodeKeepsEverything() {
        val j = job(e("com.a.b@0", 0, 5), e("com.c.d@2", 3, 7))
        j.start(); j.restoreNext("com.c.d@2")
        val c = j.next()!!; j.markRunning(c); j.markCommitting(c, 4)
        val r = RestoreJob.decode(j.encode())
        assertEquals(j.encode(), r.encode())
        assertEquals(4, r.item("com.c.d@2")!!.targetSlot)
        assertEquals(listOf("com.c.d@2", "com.a.b@0"), r.queueOrder())
    }

    @Test
    fun duplicateCopyInAJobIsRefused() {
        try { job(e("com.a.b@0", 0), e("com.a.b@0", 1)); fail() } catch (x: IllegalArgumentException) {}
    }

    // ---- archive read copy by copy ----

    private fun archive(dir: File): ByteArray {
        val keys = listOf("com.a.b@0", "com.c.d@1", "com.e.f@0")
        val sources = keys.mapIndexed { i, k ->
            val root = File(dir, "src$i").apply { mkdirs() }
            File(root, "shared_prefs").mkdirs()
            File(root, "shared_prefs/p.xml").writeText("copy $k")
            File(root, "big.bin").writeBytes(ByteArray(300_000) { (it * (i + 1)).toByte() })
            val pkg = k.substringBefore('@'); val slot = k.substringAfter('@').toInt()
            BackupArchive.Source(BackupManifest.Entry(pkg, slot, pkg), mapOf(BackupArchive.PART_DATA to root),
                mapOf(BackupArchive.KEYS_FILE to byteArrayOf(i.toByte())))
        }
        val m = BackupManifest(appVersionName = "t", appVersionCode = 1, createdAt = 1, device = BackupManifest.Device("a", "b", 34, "i"),
            kind = BackupManifest.KIND_MANUAL, clones = sources.map { it.entry })
        val out = ByteArrayOutputStream()
        BackupArchive.write(out, m, sources)
        return out.toByteArray()
    }

    @Test
    fun readerExtractsCopiesInAnyOrderAndOnlyThatCopy() {
        val dir = Files.createTempDirectory("hzr").toFile()
        val bytes = archive(dir)
        fun extract(reader: BackupArchive.Reader, key: String): File {
            val t = File(dir, "out-$key").apply { deleteRecursively(); mkdirs() }
            var blob: ByteArray? = null
            reader.extractCopy(key, { if (it == BackupArchive.PART_DATA) t else null }, onBlob = { _, b -> blob = b })
            assertEquals(1, blob!!.size)
            return t
        }
        // archive order: one pass
        BackupArchive.Reader(ByteArrayInputStream(bytes)).use { r ->
            for (k in listOf("com.a.b@0", "com.c.d@1", "com.e.f@0")) {
                assertTrue(r.canReach(k))
                assertEquals("copy $k", File(extract(r, k), "shared_prefs/p.xml").readText())
            }
        }
        // «بازیابی بعدی»: the last copy first, then an earlier one needs a new reader
        BackupArchive.Reader(ByteArrayInputStream(bytes)).use { r ->
            val t = extract(r, "com.e.f@0")
            assertEquals(1, t.list()!!.count { it == "big.bin" })
            assertFalse(r.canReach("com.a.b@0"))
        }
        BackupArchive.Reader(ByteArrayInputStream(bytes)).use { r ->
            val t = extract(r, "com.c.d@1")
            assertEquals("copy com.c.d@1", File(t, "shared_prefs/p.xml").readText())
            assertTrue(r.canReach("com.e.f@0"))
            assertFalse(r.canReach("com.c.d@1"))
        }
        dir.deleteRecursively()
    }

    @Test
    fun readerCancelStopsAndReaderIsNotReused() {
        val dir = Files.createTempDirectory("hzr").toFile()
        val bytes = archive(dir)
        BackupArchive.Reader(ByteArrayInputStream(bytes)).use { r ->
            var calls = 0
            try {
                r.extractCopy("com.a.b@0", { File(dir, "x") }, isCancelled = { ++calls > 2 })
                fail()
            } catch (x: InterruptedException) {}
            assertFalse(r.canReach("com.e.f@0"))
        }
        dir.deleteRecursively()
    }

    // ---- progress text ----

    @Test
    fun progressTexts() {
        assertEquals("۴۵٪", TransferText.percent(459))
        assertEquals("۱٫۲ از ۳٫۴ گیگابایت", TransferText.ofTotal(1_288_490_189, 3_650_722_201))
        assertEquals("۱۲۰ از ۲۴۰ مگابایت", TransferText.ofTotal(120L shl 20, 240L shl 20))
        assertEquals("حدود ۳ دقیقه مانده", TransferText.timeLeft(170))
        assertEquals("کمتر از یک دقیقه مانده", TransferText.timeLeft(20))
        assertEquals("حدود ۱ ساعت و ۱۰ دقیقه مانده", TransferText.timeLeft(4200))
        assertNull(TransferText.timeLeft(null))
        assertEquals("۳ از ۵ نسخه", TransferText.copies(3, 5))
        assertEquals("۱۲ مگابایت در ثانیه", TransferText.speed(12.0 * (1 shl 20)))
    }

    @Test
    fun rateIsSmoothedAndPercentNeverGoesBack() {
        val r = TransferRate()
        val total = 100L shl 20
        var t = 0L
        var done = 0L
        r.sample(t, done, total)
        // 1 MB/s with one 10x burst: the estimate does not jump to a tenth
        val etas = ArrayList<Long>()
        for (i in 1..20) {
            t += 1000; done += if (i == 10) 10L shl 20 else 1L shl 20
            r.sample(t, done, total)
            r.etaSeconds()?.let { etas += it }
        }
        for (k in 1 until etas.size) assertTrue("eta jumped ${etas[k - 1]} -> ${etas[k]}", etas[k] >= etas[k - 1] / 2)
        assertEquals(290, r.permille(done, total))
        assertEquals(290, r.permille(done - 1000, total)) // never back
    }
}
