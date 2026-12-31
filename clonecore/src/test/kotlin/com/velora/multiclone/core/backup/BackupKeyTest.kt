package com.velora.multiclone.core.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class BackupKeyTest {
    @Test
    fun generatedKeys() {
        assertTrue(BackupKey.BITS >= 120.0)
        val seen = HashSet<String>()
        repeat(200) {
            val k = BackupKey.generate()
            assertEquals(29, k.length)
            assertTrue(k, Regex("^([2-9A-HJKMNP-Z]{5}-){4}[2-9A-HJKMNP-Z]{5}$").matches(k))
            for (bad in "0O1IL") assertFalse(k.contains(bad))
            assertTrue(seen.add(k))
            assertFalse("a generated key is never weak", PasswordKey.isWeak(BackupKey.normalize(k.toCharArray())!!.toCharArray()))
        }
    }

    @Test
    fun forgivingInput() {
        val k = "7KQ2M-9XDHR-ABCDE-FGHJK-MNPQR"
        val norm = "7KQ2M9XDHRABCDEFGHJKMNPQR"
        for (typed in listOf(k, norm, k.lowercase(), " 7kq2m 9xdhr abcde fghjk mnpqr ", "7KQ2M–9XDHR".replace('–', '-') + "-ABCDE-FGHJK-MNPQR", "۷KQ۲M-9XDHR-ABCDE-FGHJK-MNPQR", "7KQ2M\u200c9XDHR\nABCDE\tFGHJK_MNPQR")) {
            assertEquals(typed, norm, BackupKey.normalize(typed.toCharArray()))
        }
        assertNull(BackupKey.normalize("7KQ2M-9XDHR-ABCDE-FGHJK-MNPQ".toCharArray())) // short
        assertNull(BackupKey.normalize("OKQ2M-9XDHR-ABCDE-FGHJK-MNPQR".toCharArray())) // O never in a key
        assertNull(BackupKey.normalize("my own passphrase here".toCharArray()))
        assertTrue(BackupKey.confirms(k, "mnpqr".toCharArray()))
        assertTrue(BackupKey.confirms(k, k.lowercase().toCharArray()))
        assertFalse(BackupKey.confirms(k, "MNPQS".toCharArray()))
        assertEquals("MNPQR", BackupKey.lastGroup(k))
    }

    @Test
    fun keyOpensBackupPastedWithSpacesWrongKeyFails() {
        val k = BackupKey.generate()
        val d = PasswordKey.derive(BackupKey.normalize(k.toCharArray())!!.toCharArray(), params = Argon2Kdf.Params(64, 1, 1))
        val out = ByteArrayOutputStream()
        BackupCrypto.encrypt(out, BackupCrypto.KeySpec.PasswordKey(d, perFile = true)).use { it.write("data".toByteArray()) }
        val pasted = " " + k.lowercase().replace("-", " - ") + "\n"
        val opened = BackupKey.candidates(pasted.toCharArray()).firstNotNullOfOrNull { c ->
            runCatching { BackupCrypto.passwordKeyFor(ByteArrayInputStream(out.toByteArray()), c) }.getOrNull()
        }
        assertTrue(opened != null)
        val other = BackupKey.generate()
        val none = BackupKey.candidates(other.toCharArray()).firstNotNullOfOrNull { c ->
            runCatching { BackupCrypto.passwordKeyFor(ByteArrayInputStream(out.toByteArray()), c) }.getOrNull()
        }
        assertNull(none)
    }
}
