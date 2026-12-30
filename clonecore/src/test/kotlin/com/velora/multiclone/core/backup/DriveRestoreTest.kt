package com.velora.multiclone.core.backup

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 0.2.39 «بازیابی از Google Drive»: list / sort of both backup kinds, resumable download, growing-file reader. */
class DriveRestoreTest {
    /** A Drive appDataFolder in memory. [failAfter]: the next answers break after that many bytes. */
    private class FakeDrive(val files: List<DriveRestore.RemoteFile>, val bytes: Map<String, ByteArray>) : DriveRestore.Api {
        val failAfter = ArrayDeque<Int>()
        var ignoreRange = false
        val offsets = ArrayList<Long>()
        var fatal = false

        override fun list(prefix: String) = files.filter { it.name.contains(prefix) } // Drive's "name contains"

        override fun openFrom(id: String, offset: Long): DriveRestore.Ranged {
            offsets += offset
            if (fatal) throw DriveRestore.Fatal("404")
            val all = bytes[id] ?: throw DriveRestore.Fatal("404")
            val start = if (ignoreRange) 0L else offset
            val rest = all.copyOfRange(start.toInt(), all.size)
            val cut = failAfter.removeFirstOrNull()
            val s: InputStream = if (cut == null) ByteArrayInputStream(rest) else object : InputStream() {
                var i = 0
                override fun read(): Int {
                    if (i >= cut) throw IOException("connection reset")
                    return if (i < rest.size) rest[i++].toInt() and 0xff else -1
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (i >= cut) throw IOException("connection reset")
                    if (i >= rest.size) return -1
                    val n = minOf(len, cut - i, rest.size - i, 1000)
                    System.arraycopy(rest, i, b, off, n); i += n
                    return n
                }
            }
            return DriveRestore.Ranged(s, start)
        }
    }

    private fun safe(id: String, at: Long, clones: Int = 2) =
        DriveRestore.RemoteFile(id, SafeBackup.DRIVE_PREFIX + id + ".bin", 1000, SafeBackup.driveProps(at, "install-$id", clones))

    private fun account(id: String, at: Long, clones: Int = 3, prefix: String = DriveRestore.ACCOUNT_PREFIX, format: Int = 1) =
        DriveRestore.RemoteFile(id, prefix + id + ".bin", 5000,
            BackupSummary(format, "0.2.20", at, "", "inst$id", BackupManifest.KIND_AUTO, clones).toPrivateProperties())

    private val data = ByteArray(300_000) { (it * 7 % 253).toByte() }
    private fun tmp(): File = File(Files.createTempDirectory("hzdrive").toFile(), "backup.hmzb")

    @Test
    fun listsBothKindsNewestFirstAndSkipsOthers() {
        val drive = FakeDrive(listOf(
            safe("s1", 1_000), safe("s2", 5_000),
            account("a1", 3_000), account("a2", 9_000, prefix = DriveRestore.LEGACY_ACCOUNT_PREFIX),
            account("empty", 10_000, clones = 0),                     // an empty automatic backup: not offered
            account("newer", 11_000, format = BackupManifest.FORMAT_VERSION + 1),
            safe("s0", 12_000, clones = 0),
            DriveRestore.RemoteFile("k", SecureEnvelope.FILE_NAME, 100, null), // the key file
            DriveRestore.RemoteFile("x", "hz-b-noprops.bin", 100, null),
            DriveRestore.RemoteFile("y", "other-hz-p-1.bin", 100, mapOf(SafeBackup.PROP_PASSWORD to "1", "hmzCreated" to "99999")),
        ), emptyMap())
        val l = DriveRestore.listAll(drive)
        assertEquals(listOf("a2", "s2", "a1", "s1"), l.map { it.id })
        assertEquals(DriveRestore.Kind.ACCOUNT, l[0].kind)
        assertFalse(l[0].needsPassword)
        assertTrue(l[1].needsPassword)
        assertEquals(2, l[1].cloneCount)
        assertEquals(3, l[0].cloneCount)
    }

    @Test
    fun sameTimeSafeFirstAndNoDuplicates() {
        val s = DriveRestore.parse(safe("s", 7_000))!!
        val a = DriveRestore.parse(account("a", 7_000))!!
        assertEquals(listOf("s", "a"), DriveRestore.sortNewest(listOf(a, s, a)).map { it.id })
        assertNull(DriveRestore.parse(DriveRestore.RemoteFile("z", "notes.txt", 1, null)))
    }

    @Test
    fun downloadInOneGo() {
        val f = tmp()
        val drive = FakeDrive(emptyList(), mapOf("b" to data))
        var last = 0L
        assertTrue(DriveRestore.download(drive, "b", data.size.toLong(), f, onBytes = { last = it }, sleep = {}))
        assertArrayEquals(data, f.readBytes())
        assertEquals(data.size.toLong(), last)
        assertEquals(listOf(0L), drive.offsets)
    }

    @Test
    fun resumesFromTheBytesItHasAfterDroppedConnections() {
        val f = tmp()
        val drive = FakeDrive(emptyList(), mapOf("b" to data))
        drive.failAfter += 100_000; drive.failAfter += 50_000
        val waits = ArrayList<Long>()
        assertTrue(DriveRestore.download(drive, "b", data.size.toLong(), f, sleep = { waits += it }))
        assertArrayEquals(data, f.readBytes())
        assertEquals(listOf(0L, 100_000L, 150_000L), drive.offsets)
        assertEquals("progress resets the failure count", listOf(2_000L, 2_000L), waits)
    }

    @Test
    fun resumesAfterTheProcessWasKilled() {
        val f = tmp()
        f.parentFile.mkdirs()
        f.writeBytes(data.copyOfRange(0, 123_456)) // what the killed process had written
        val drive = FakeDrive(emptyList(), mapOf("b" to data))
        assertTrue(DriveRestore.download(drive, "b", data.size.toLong(), f, sleep = {}))
        assertEquals(listOf(123_456L), drive.offsets)
        assertArrayEquals(data, f.readBytes())
    }

    @Test
    fun alreadyCompleteAsksNothing() {
        val f = tmp(); f.parentFile.mkdirs(); f.writeBytes(data)
        val drive = FakeDrive(emptyList(), mapOf("b" to data))
        assertTrue(DriveRestore.download(drive, "b", data.size.toLong(), f, sleep = {}))
        assertTrue(drive.offsets.isEmpty())
    }

    @Test
    fun rangeIgnoredStartsOverCleanly() {
        val f = tmp(); f.parentFile.mkdirs(); f.writeBytes(data.copyOfRange(0, 1000))
        val drive = FakeDrive(emptyList(), mapOf("b" to data)).apply { ignoreRange = true }
        assertTrue(DriveRestore.download(drive, "b", data.size.toLong(), f, sleep = {}))
        assertArrayEquals(data, f.readBytes())
    }

    @Test
    fun tooManyFailuresInARowGiveUpButKeepTheBytes() {
        val f = tmp()
        val drive = FakeDrive(emptyList(), mapOf("b" to data))
        drive.failAfter += 10_000
        repeat(5) { drive.failAfter += 0 }
        try {
            DriveRestore.download(drive, "b", data.size.toLong(), f, maxFailures = 5, sleep = {})
            fail("should give up")
        } catch (e: IOException) {
            assertFalse(e is DriveRestore.Fatal)
        }
        assertEquals(10_000L, f.length())
        // next time (app restarted): continues from there
        assertTrue(DriveRestore.download(drive, "b", data.size.toLong(), f, sleep = {}))
        assertArrayEquals(data, f.readBytes())
    }

    @Test
    fun fatalStopsAtOnce() {
        val f = tmp()
        val drive = FakeDrive(emptyList(), mapOf("b" to data)).apply { fatal = true }
        try {
            DriveRestore.download(drive, "b", data.size.toLong(), f, sleep = { fail("no retry") })
            fail("fatal")
        } catch (e: DriveRestore.Fatal) { }
        assertEquals(1, drive.offsets.size)
    }

    @Test
    fun cancelStops() {
        val f = tmp()
        val drive = FakeDrive(emptyList(), mapOf("b" to data))
        var seen = 0L
        assertFalse(DriveRestore.download(drive, "b", data.size.toLong(), f, onBytes = { seen = it }, isCancelled = { seen >= 64 * 1024 }, sleep = {}))
        assertTrue(f.length() < data.size)
    }

    @Test
    fun growingReaderReadsWhileTheDownloadWrites() {
        val f = tmp()
        val drive = FakeDrive(emptyList(), mapOf("b" to data))
        drive.failAfter += 70_000
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        f.parentFile.mkdirs(); f.writeBytes(ByteArray(0))
        val t = Thread {
            DriveRestore.download(drive, "b", data.size.toLong(), f, sleep = { Thread.sleep(20) })
            done.set(true)
        }
        val reader = DriveRestore.GrowingFileInput(f, isComplete = { done.get() }, pollMs = 5)
        t.start()
        val got = reader.use { it.readBytes() }
        t.join()
        assertArrayEquals(data, got)
    }

    @Test
    fun growingReaderFailsWhenTheDownloadFailed() {
        val f = tmp(); f.parentFile.mkdirs(); f.writeBytes(ByteArray(10))
        val r = DriveRestore.GrowingFileInput(f, isComplete = { false }, failure = { IOException("no network") }, pollMs = 1)
        val buf = ByteArray(100)
        assertEquals(10, r.read(buf, 0, 100))
        try { r.read(buf, 0, 100); fail("should fail") } catch (e: IOException) { assertTrue(e.message!!.contains("no network")) }
        r.close()
    }

    @Test
    fun jobKeepsItsDriveSource() {
        val j = RestoreJob.draft("j", 1, listOf(RestoreJob.Companion.Entry("p@0", "p", "P", 10, 0, false)))
        j.driveFileId = "hz-b-1"; j.driveAccount = "a@b.c"; j.driveSize = 12345; j.keyKind = RestoreJob.KEY_RING
        j.start()
        val back = RestoreJob.decode(j.encode()).also { it.resumeAfterRestart() }
        assertEquals("hz-b-1", back.driveFileId)
        assertEquals("a@b.c", back.driveAccount)
        assertEquals(12345L, back.driveSize)
        assertEquals(RestoreJob.KEY_RING, back.keyKind)
        assertTrue(back.fromDrive)
        val plain = RestoreJob.decode(RestoreJob.draft("k", 1, emptyList()).encode())
        assertFalse(plain.fromDrive)
        assertEquals(RestoreJob.KEY_PASSWORD, plain.keyKind)
    }

    @Test
    fun aRealEncryptedArchiveOpensFromAGrowingFile() {
        // a password backup streamed in slowly still gives its manifest and copies
        val fast = Argon2Kdf.Params(memoryKiB = 256, iterations = 1, parallelism = 1)
        val pw = "رمز".toCharArray()
        val d = PasswordKey.derive(pw, params = fast)
        val bo = java.io.ByteArrayOutputStream()
        BackupCrypto.encrypt(bo, BackupCrypto.KeySpec.PasswordKey(d), 4096).use { it.write(data) }
        val enc = bo.toByteArray()
        val f = tmp()
        val drive = FakeDrive(emptyList(), mapOf("b" to enc))
        drive.failAfter += 5_000; drive.failAfter += 9_000
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        f.parentFile.mkdirs(); f.writeBytes(ByteArray(0))
        val t = Thread { DriveRestore.download(drive, "b", enc.size.toLong(), f, sleep = { Thread.sleep(10) }); done.set(true) }
        t.start()
        val key = DriveRestore.GrowingFileInput(f, { done.get() }, pollMs = 5).use { BackupCrypto.passwordKeyFor(it.buffered(), pw) }
        val plain = BackupCrypto.decrypt(DriveRestore.GrowingFileInput(f, { done.get() }, pollMs = 5).buffered()) {
            BackupCrypto.KeySpec.PasswordKey(key)
        }.use { it.readBytes() }
        t.join()
        assertArrayEquals(data, plain)
    }
}
