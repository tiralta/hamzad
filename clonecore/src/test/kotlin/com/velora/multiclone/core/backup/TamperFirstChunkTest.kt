package com.velora.multiclone.core.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 0.2.48 audit: a changed byte in the FIRST chunk of a password / account-key backup is damage, not a
 * wrong key: the key was already proven by the header's check value / key id. Until 0.2.47 it said
 * «رمز اشتباه» for a correct password.
 */
class TamperFirstChunkTest {
    private val fast = Argon2Kdf.Params(memoryKiB = 256, iterations = 1, parallelism = 1)
    private val data = ByteArray(500) { (it * 7).toByte() }

    private fun enc(spec: BackupCrypto.KeySpec): ByteArray {
        val bo = ByteArrayOutputStream()
        BackupCrypto.encrypt(bo, spec, 64).use { it.write(data) }
        return bo.toByteArray()
    }

    private fun expectDamaged(file: ByteArray, spec: BackupCrypto.KeySpec) {
        val t = file.copyOf()
        // the first chunk's ciphertext starts 5 bytes (flag + length) after the header
        val headerLen = file.size - (data.size / 64 + 1) * (5 + 16) - data.size
        t[headerLen + 5 + 3] = (t[headerLen + 5 + 3].toInt() xor 0x40).toByte()
        try {
            BackupCrypto.decrypt(ByteArrayInputStream(t)) { spec }.use { it.readBytes() }
            fail("tampered first chunk accepted")
        } catch (e: Exception) {
            assertFalse("reported as wrong key: $e", BackupCrypto.isWrongKey(e))
            assertTrue(e.toString(), e is BackupCrypto.CorruptBackup)
        }
    }

    @Test fun passwordFile() {
        val pw = "a-good-key-1234567890abcd".toCharArray()
        val f = enc(BackupCrypto.KeySpec.Password(pw, fast, perFile = true))
        expectDamaged(f, BackupCrypto.KeySpec.Password(pw.copyOf(), fast))
    }

    @Test fun accountKeyFile() {
        val k = BackupCrypto.newKey()
        expectDamaged(enc(BackupCrypto.KeySpec.Account(k)), BackupCrypto.KeySpec.Account(k))
    }

    @Test fun wrongPasswordStillSaysWrongKey() {
        val f = enc(BackupCrypto.KeySpec.Password("a-good-key-1234567890abcd".toCharArray(), fast, perFile = true))
        try {
            BackupCrypto.decrypt(ByteArrayInputStream(f)) { BackupCrypto.KeySpec.Password("another-key-1234567890xyz".toCharArray(), fast) }.use { it.readBytes() }
            fail()
        } catch (e: Exception) {
            assertTrue(BackupCrypto.isWrongKey(e))
        }
    }
}

/** 0.2.48 audit: pruning keeps the newest 5 AND the newest backup at least 3 days older than the newest. */
class PruneKeepsOlderTest {
    @Test fun burstOfBackupsNeverPrunesTheLastOlderOne() {
        val day = 24L * 60 * 60 * 1000
        val good = SafeBackup.Stored("good", "g", SafeBackup.Where.PHONE, 10 * day, 1, "aaaaaaaa")
        val older = SafeBackup.Stored("older", "o", SafeBackup.Where.PHONE, 9 * day, 1, "aaaaaaaa")
        // a bad day: 7 automatic backups within hours
        val burst = (1..7).map { SafeBackup.Stored("b$it", "b$it", SafeBackup.Where.PHONE, 20 * day + it * 3_600_000L, 1, "aaaaaaaa") }
        val gone = SafeBackup.toPrune(burst + good + older, "aaaaaaaa-x", keep = 5).map { it.id }.toSet()
        assertFalse("the last good backup was pruned", "good" in gone)
        assertTrue("older" in gone && "b1" in gone && "b2" in gone)
        assertFalse("b7" in gone)
    }
}
