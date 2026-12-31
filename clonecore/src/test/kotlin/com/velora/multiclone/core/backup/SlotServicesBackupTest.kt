package com.velora.multiclone.core.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 0.2.43: a slot's Google services (Play services data + the slot's Google accounts) in a backup. */
class SlotServicesBackupTest {
    private fun tmp(): File = Files.createTempDirectory("hmzsvc").toFile()
    private fun write(f: File, text: String) { f.parentFile.mkdirs(); f.writeText(text) }

    private fun manifest(clones: List<BackupManifest.Entry>, services: List<BackupManifest.Entry>) = BackupManifest(
        formatVersion = BackupManifest.versionFor(hasKeys = true, hasServices = services.isNotEmpty()),
        appVersionName = "0.2.43",
        appVersionCode = 46,
        createdAt = 1_767_000_000_000,
        device = BackupManifest.Device("samsung", "SM-A266B", 36, "inst-1"),
        clones = clones,
        services = services,
    )

    private val gms = "com.google.android.gms"
    private val gsf = "com.google.android.gsf"

    @Test
    fun versionsAndRoundTrip() {
        assertEquals(1, BackupManifest.versionFor(hasKeys = false))
        assertEquals(2, BackupManifest.versionFor(hasKeys = true))
        assertEquals(3, BackupManifest.versionFor(hasKeys = false, hasServices = true))
        val m = manifest(
            listOf(BackupManifest.Entry("com.a.b", 0, "A", identity = true)),
            listOf(BackupManifest.Entry(gms, 0, gms, accounts = true, accountTypes = listOf("com.google"), identity = true, files = 3, bytes = 30)),
        )
        val p = BackupManifest.parse(m.toJson())
        assertEquals(m, p)
        assertEquals(3, p.formatVersion)
        assertEquals(30L, p.totalBytes - p.clones.sumOf { it.bytes })
        assertEquals(listOf(gms), p.servicesOf(0).map { it.packageName })
        assertTrue(p.servicesOf(1).isEmpty())
        // a manifest without services keeps no "slotServices" key (older readers unaffected)
        assertFalse(manifest(m.clones, emptyList()).toJson().contains("slotServices"))
    }

    @Test
    fun servicesOnlyGooglePackagesAndNoDuplicates() {
        val ok = manifest(listOf(BackupManifest.Entry("com.a.b", 0, "A")), listOf(BackupManifest.Entry(gms, 0, gms))).toJson()
        for (bad in listOf(
            ok.replace("\"package\":\"$gms\"", "\"package\":\"com.evil.app\""),
            ok.replace("\"package\":\"$gms\"", "\"package\":\"com.a.b\""),
        )) {
            try {
                BackupManifest.parse(bad); fail("accepted $bad")
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun archiveOrderPutsSlotServicesBeforeTheSlotsFirstCopy() {
        val m = manifest(
            listOf(BackupManifest.Entry("com.a.b", 1, "A"), BackupManifest.Entry("com.c.d", 0, "C"), BackupManifest.Entry("com.e.f", 1, "E")),
            listOf(BackupManifest.Entry(gsf, 1, gsf), BackupManifest.Entry(gms, 1, gms), BackupManifest.Entry(gms, 0, gms), BackupManifest.Entry(gms, 7, gms)),
        )
        assertEquals(
            listOf("$gsf@1", "$gms@1", "com.a.b@1", "$gms@0", "com.c.d@0", "com.e.f@1", "$gms@7"),
            m.archiveOrder().map { it.key },
        )
        assertEquals(m.clones, manifest(m.clones, emptyList()).archiveOrder())
    }

    @Test
    fun servicesTravelThroughTheArchiveAndAppChimeraStaysBehind() {
        val copyDir = tmp(); val gmsDir = tmp()
        write(File(copyDir, "data/files/login.txt"), "token")
        write(File(gmsDir, "data/databases/accounts.db"), "gmsdb")
        write(File(gmsDir, "data/shared_prefs/checkin.xml"), "<map/>")
        write(File(gmsDir, "data/app_chimera/m/big.apk"), "module")
        write(File(gmsDir, "de/files/x"), "de")
        val copy = BackupArchive.Source(BackupManifest.Entry("com.a.b", 0, "A"), mapOf(BackupArchive.PART_DATA to File(copyDir, "data")))
        val svc = BackupArchive.Source(
            BackupManifest.Entry(gms, 0, gms, accounts = true),
            mapOf(BackupArchive.PART_DATA to File(gmsDir, "data"), BackupArchive.PART_DE to File(gmsDir, "de")),
            mapOf(BackupArchive.ACCOUNTS_FILE to "acct".toByteArray()),
            skipTop = BackupArchive.SERVICE_SKIP_TOP,
        )
        val cs = BackupArchive.scan(copy); val ss = BackupArchive.scan(svc)
        assertEquals(3L, ss.files) // app_chimera left out
        val m = manifest(
            listOf(copy.entry.copy(files = cs.files, bytes = cs.bytes)),
            listOf(svc.entry.copy(files = ss.files, bytes = ss.bytes)),
        )
        val key = BackupCrypto.newKey()
        val enc = ByteArrayOutputStream()
        // given copy first: the writer still puts the slot's services first
        BackupCrypto.encrypt(enc, BackupCrypto.KeySpec.Account(key), 4096).use { BackupArchive.write(it, m, listOf(copy, svc)) }

        // streaming reader: services of slot 0 first, then the copy, one pass
        val dstSvc = tmp(); val dstCopy = tmp()
        val blobs = HashMap<String, ByteArray>()
        BackupCrypto.decrypt(ByteArrayInputStream(enc.toByteArray())) { BackupCrypto.KeySpec.Account(key) }.use { input ->
            BackupArchive.Reader(input).use { r ->
                assertEquals(m, r.manifest)
                assertTrue(r.canReach("$gms@0"))
                assertEquals(3L, r.extractCopy("$gms@0", { part -> File(dstSvc, part) }, onBlob = { n, b -> blobs[n] = b }))
                assertTrue(r.canReach("com.a.b@0"))
                assertEquals(1L, r.extractCopy("com.a.b@0", { part -> File(dstCopy, part) }))
            }
        }
        assertEquals("gmsdb", File(dstSvc, "data/databases/accounts.db").readText())
        assertEquals("<map/>", File(dstSvc, "data/shared_prefs/checkin.xml").readText())
        assertEquals("de", File(dstSvc, "de/files/x").readText())
        assertFalse(File(dstSvc, "data/app_chimera").exists())
        assertEquals("acct", String(blobs[BackupArchive.ACCOUNTS_FILE]!!))
        assertEquals("token", File(dstCopy, "data/files/login.txt").readText())

        // asking for the copy first skips the services; they are then behind the reader
        BackupCrypto.decrypt(ByteArrayInputStream(enc.toByteArray())) { BackupCrypto.KeySpec.Account(key) }.use { input ->
            BackupArchive.Reader(input).use { r ->
                assertEquals(1L, r.extractCopy("com.a.b@0", { part -> File(tmp(), part) }))
                assertFalse(r.canReach("$gms@0"))
            }
        }

        // the one-pass extract knows the services' folders too
        val all = tmp()
        val (_, written) = BackupCrypto.decrypt(ByteArrayInputStream(enc.toByteArray())) { BackupCrypto.KeySpec.Account(key) }
            .use { input -> BackupArchive.extract(input, { k, part -> File(all, "$k/$part") }) }
        assertEquals(3L, written["$gms@0"])
        assertEquals(1L, written["com.a.b@0"])
    }
}
