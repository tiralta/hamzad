package com.velora.multiclone.core.backup

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.2.48 audit: «پاک کردن» of one moved-aside entry frees its space and touches nothing else. */
class RestoreSafetyDiscardTest {
    private fun write(f: File, t: String) { f.parentFile.mkdirs(); f.writeText(t) }

    @Test fun discardRemovesOnlyThatEntry() {
        val base = Files.createTempDirectory("hmzdiscard").toFile()
        val roots = RestoreSafety.Roots(File(base, "virtual"), File(base, "ext"), File(base, "virtual/keystore"))
        fun target(pkg: String, slot: Int) = RestoreSafety.Target(linkedMapOf(
            BackupArchive.PART_DATA to File(roots.internal, "data/user/$slot/$pkg"),
            BackupArchive.PART_EXT to File(roots.external, "storage/emulated/$slot/Android/data/$pkg"),
            BackupArchive.PART_MEDIA to File(roots.external, "storage/emulated/$slot/Android/media/$pkg"),
        ), File(roots.keystore, "$slot/$pkg"))
        val a = target("com.a.app", 0); val b = target("com.b.app", 1)
        for (t in listOf(a, b)) { for ((p, d) in t.parts) write(File(d, "f-$p"), "x".repeat(100)); write(File(t.keysDir, "softkeys.bin"), "k") }
        // a link inside the aside data must be removed, never followed
        val outside = File(base, "outside.txt").apply { writeText("keep") }
        Files.createSymbolicLink(File(a.parts.getValue(BackupArchive.PART_DATA), "lib").toPath(), outside.toPath())
        RestoreSafety.moveAside(roots, "com.a.app", 0, a, "20270101-120000")
        RestoreSafety.moveAside(roots, "com.b.app", 1, b, "20270101-120000")
        val entries = RestoreSafety.list(roots).single().entries
        assertEquals(2, entries.size)
        val ea = entries.first { it.packageName == "com.a.app" }
        assertTrue(RestoreSafety.discard(roots, ea) >= 300)
        val left = RestoreSafety.list(roots)
        assertEquals(listOf("com.b.app"), left.flatMap { s -> s.entries.map { it.packageName } })
        assertEquals("keep", outside.readText())
        assertFalse(ea.keysDir!!.exists())
        // the other entry still puts back whole
        val eb = left.single().entries.single()
        RestoreSafety.undo(roots, eb, b, System.currentTimeMillis())
        for ((p, d) in b.parts) assertTrue(File(d, "f-$p").isFile)
        // the stamp folder is gone once empty
        RestoreSafety.discard(roots, RestoreSafety.list(roots).flatMap { it.entries }.firstOrNull() ?: return)
    }
}
