package com.velora.multiclone.core.trash

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.2.48 audit: «حذف» must take a copy's Android/media and Android/obb into the trash. Until 0.2.47
 * they stayed in the slot: the engine's uninstall (like here) deleted obb for good, and media was
 * inherited by the next copy made in that slot.
 */
class CloneTrashMediaTest {
    private val pkg = "com.game.big"

    private class Phone(base: File) {
        val internal = File(base, "blackbox")
        val external = File(base, "ext/blackbox")
        val installed = HashSet<String>()
        fun parts(p: String, s: Int) = linkedMapOf(
            CloneTrash.PART_DATA to File(internal, "data/user/$s/$p"),
            CloneTrash.PART_DE to File(internal, "data/user_de/$s/$p"),
            CloneTrash.PART_EXT to File(external, "storage/emulated/$s/Android/data/$p"),
            CloneTrash.PART_MEDIA to File(external, "storage/emulated/$s/Android/media/$p"),
            CloneTrash.PART_OBB to File(external, "storage/emulated/$s/Android/obb/$p"),
        )
        val ops = object : CloneTrash.Ops {
            override fun parts(pkg: String, slot: Int) = this@Phone.parts(pkg, slot)
            override fun keysDir(pkg: String, slot: Int) = File(internal, "keystore/$slot/$pkg")
            override fun stop(pkg: String, slot: Int) {}
            override fun isInstalled(pkg: String, slot: Int) = "$pkg@$slot" in installed
            override fun exportAccounts(pkg: String, slot: Int): ByteArray? = null
            override fun removeAccounts(pkg: String, slot: Int, blob: ByteArray) {}
            override fun importAccounts(pkg: String, slot: Int, blob: ByteArray) = 0
            override fun uninstall(pkg: String, slot: Int) {
                installed -= "$pkg@$slot"
                // like BPackageManagerService.userUninstallPaths: CE, DE, Android/data and OBB are deleted
                for (k in listOf(CloneTrash.PART_DATA, CloneTrash.PART_DE, CloneTrash.PART_EXT, CloneTrash.PART_OBB))
                    CloneTrash.safeDelete(parts(pkg, slot).getValue(k))
            }
            override fun install(pkg: String, slot: Int) { installed += "$pkg@$slot"; parts(pkg, slot).values.forEach { it.mkdirs() } }
            override fun occupiedSlots(pkg: String) = installed.filter { it.startsWith("$pkg@") }.map { it.substringAfter('@').toInt() }.toSet()
            override fun phoneHas(pkg: String) = true
        }
    }

    private fun write(f: File, t: String) { f.parentFile.mkdirs(); f.writeText(t) }

    @Test fun deleteKeepsObbAndMediaAndRestoreBringsThemBack() {
        val base = Files.createTempDirectory("trash-media").toFile()
        val ph = Phone(base)
        ph.ops.install(pkg, 0)
        for ((part, d) in ph.parts(pkg, 0)) write(File(d, "f-$part.bin"), "v-$part")
        val trash = CloneTrash(CloneTrash.Roots(ph.internal, ph.external), ph.ops)
        val e = trash.delete(pkg, 0, "Game", null)
        assertEquals(CloneTrash.State.TRASHED, e.state)
        // nothing of the copy left in the slot: a new copy there starts clean
        assertFalse(File(ph.parts(pkg, 0).getValue(CloneTrash.PART_MEDIA), "f-media.bin").exists())
        // obb survived the uninstall, in the trash on the external root
        assertEquals("v-obb", File(trash.trashPart(e.id, CloneTrash.PART_OBB), "f-obb.bin").readText())
        assertTrue(trash.trashPart(e.id, CloneTrash.PART_MEDIA)!!.path.startsWith(ph.external.path))
        assertEquals(0, trash.restore(e.id))
        for ((part, d) in ph.parts(pkg, 0)) assertEquals("v-$part", File(d, "f-$part.bin").readText())
    }

    @Test fun purgeRemovesMediaAndObbToo() {
        val base = Files.createTempDirectory("trash-media2").toFile()
        val ph = Phone(base)
        ph.ops.install(pkg, 1)
        for ((part, d) in ph.parts(pkg, 1)) write(File(d, "f-$part.bin"), "v-$part")
        val trash = CloneTrash(CloneTrash.Roots(ph.internal, ph.external), ph.ops)
        val e = trash.delete(pkg, 1, "Game", null)
        trash.purge(e.id)
        assertFalse(trash.trashPart(e.id, CloneTrash.PART_OBB)!!.exists())
        assertFalse(trash.trashPart(e.id, CloneTrash.PART_MEDIA)!!.exists())
    }
}
