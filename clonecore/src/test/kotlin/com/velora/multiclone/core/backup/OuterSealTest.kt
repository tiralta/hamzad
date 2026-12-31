package com.velora.multiclone.core.backup

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 0.2.44: the outer app-key layer (ChaCha20-Poly1305) and the per-file password layer (mode 5). */
class OuterSealTest {
    private val appSecret = ByteArray(32) { (it * 7 + 3).toByte() }
    private val fast = Argon2Kdf.Params(memoryKiB = 64, iterations = 1, parallelism = 1)

    @Before
    fun setUp() {
        OuterSeal.secrets = { id -> if (id == 1) appSecret else null }
    }

    @After
    fun tearDown() {
        OuterSeal.secrets = { null }
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test
    fun rfc8439Vectors() {
        // 2.5.2 Poly1305
        val pk = hex("85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b")
        assertArrayEquals(hex("a8061dc1305136c6c22b8baf0c0127a9"), ChaCha20Poly1305.poly1305(pk, "Cryptographic Forum Research Group".toByteArray()))
        // 2.8.2 AEAD
        val key = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = hex("070000004041424344454647")
        val aad = hex("50515253c0c1c2c3c4c5c6c7")
        val pt = ("Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.").toByteArray()
        val out = ChaCha20Poly1305.seal(key, nonce, aad, pt, 0, pt.size)
        assertArrayEquals(hex("1ae10b594f09e26a7e902ecbd0600691"), out.copyOfRange(out.size - 16, out.size))
        assertArrayEquals(hex("d31a8d34648e60db7b86afbc53ef7ec2"), out.copyOfRange(0, 16))
        assertArrayEquals(pt, ChaCha20Poly1305.open(key, nonce, aad, out))
    }

    @Test
    fun matchesTheJdk() {
        val rnd = SecureRandom()
        for (len in listOf(0, 1, 15, 16, 17, 63, 64, 65, 1000, 4097)) {
            val key = ByteArray(32).also(rnd::nextBytes)
            val nonce = ByteArray(12).also(rnd::nextBytes)
            val aad = ByteArray(len % 37).also(rnd::nextBytes)
            val pt = ByteArray(len).also(rnd::nextBytes)
            val mine = ChaCha20Poly1305.seal(key, nonce, aad, pt, 0, pt.size)
            val jdk = runCatching {
                val c = Cipher.getInstance("ChaCha20-Poly1305")
                c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
                c.updateAAD(aad)
                c.doFinal(pt)
            }.getOrNull() ?: continue // a JDK without ChaCha20-Poly1305: the RFC vectors still apply
            assertArrayEquals("len $len", jdk, mine)
        }
    }

    @Test
    fun tamperedChunkFails() {
        val key = ByteArray(32) { 1 }
        val nonce = ByteArray(12) { 2 }
        val ct = ChaCha20Poly1305.seal(key, nonce, ByteArray(0), "secret".toByteArray(), 0, 6)
        ct[2] = (ct[2].toInt() xor 1).toByte()
        assertNull(ChaCha20Poly1305.open(key, nonce, ByteArray(0), ct))
    }

    private fun sealedBackup(plain: ByteArray, pw: String): ByteArray {
        val d = PasswordKey.derive(pw.toCharArray(), params = fast)
        val out = ByteArrayOutputStream()
        BackupCrypto.encrypt(OuterSeal.seal(out, chunkSize = 4096), BackupCrypto.KeySpec.PasswordKey(d, "should not be stored", perFile = true), 4096)
            .use { it.write(plain) }
        return out.toByteArray()
    }

    @Test
    fun sealedRoundTripNeedsBothLayers() {
        val plain = ("com.hark.android smoke@mail.test android_id=9f3a7c21e0b4d5a6 ").repeat(2000).toByteArray()
        val f = sealedBackup(plain, "Kq7#mZ2!pX9w")
        assertTrue(OuterSeal.isSealed(f))
        val raw = String(f, Charsets.ISO_8859_1)
        for (s in listOf("com.hark.android", "smoke@mail.test", "9f3a7c21e0b4d5a6", "should not be stored", "HMZB")) {
            assertFalse("visible in the file: $s", raw.contains(s))
        }
        // right password + this Hamzad: opens
        val back = BackupCrypto.decrypt(ByteArrayInputStream(f)) { BackupCrypto.KeySpec.Password("Kq7#mZ2!pX9w".toCharArray()) }.use { it.readBytes() }
        assertArrayEquals(plain, back)
        // no hint stored (mode 5)
        assertNull((BackupCrypto.peekHeader(ByteArrayInputStream(f)) as BackupCrypto.HeaderInfo.Password).hint)
        // wrong password: nothing
        try {
            BackupCrypto.decrypt(ByteArrayInputStream(f)) { BackupCrypto.KeySpec.Password("Kq7#mZ2!pX9x".toCharArray()) }.use { it.readBytes() }
            fail("wrong password opened the file")
        } catch (e: Exception) {
            assertTrue(e.toString(), BackupCrypto.isWrongKey(e))
        }
        // the embedded app key alone: only the password layer comes out, still encrypted
        val inner = OuterSeal.open(ByteArrayInputStream(f)).use { it.readBytes() }
        val innerRaw = String(inner, Charsets.ISO_8859_1)
        assertTrue(innerRaw.startsWith("HMZB"))
        for (s in listOf("com.hark.android", "smoke@mail.test", "9f3a7c21e0b4d5a6")) assertFalse(innerRaw.contains(s))
        // the password alone, without Hamzad's app key (a generic tool): fails
        OuterSeal.secrets = { null }
        try {
            BackupCrypto.decrypt(ByteArrayInputStream(f)) { BackupCrypto.KeySpec.Password("Kq7#mZ2!pX9w".toCharArray()) }.use { it.readBytes() }
            fail("opened without the app key")
        } catch (e: OuterSeal.NoAppKey) {
        }
    }

    @Test
    fun tamperAnywhereFails() {
        val f = sealedBackup(ByteArray(20_000) { it.toByte() }, "Kq7#mZ2!pX9w")
        for (pos in listOf(5, 10, 60, f.size / 2, f.size - 1)) {
            val t = f.copyOf(); t[pos] = (t[pos].toInt() xor 0x40).toByte()
            try {
                BackupCrypto.decrypt(ByteArrayInputStream(t)) { BackupCrypto.KeySpec.Password("Kq7#mZ2!pX9w".toCharArray()) }.use { it.readBytes() }
                fail("tampered byte $pos accepted")
            } catch (e: Exception) {
                // NoAppKey (key id byte), CorruptBackup, WrongKey: all refuse
            }
        }
        // truncated
        try {
            BackupCrypto.decrypt(ByteArrayInputStream(f.copyOf(f.size - 20))) { BackupCrypto.KeySpec.Password("Kq7#mZ2!pX9w".toCharArray()) }.use { it.readBytes() }
            fail("truncated accepted")
        } catch (e: Exception) {
        }
    }

    @Test
    fun perFileKeysDiffer() {
        val d = PasswordKey.derive("Kq7#mZ2!pX9w".toCharArray(), params = fast)
        val a = ByteArrayOutputStream(); val b = ByteArrayOutputStream()
        BackupCrypto.encrypt(a, BackupCrypto.KeySpec.PasswordKey(d, perFile = true)).use { it.write(ByteArray(100)) }
        BackupCrypto.encrypt(b, BackupCrypto.KeySpec.PasswordKey(d, perFile = true)).use { it.write(ByteArray(100)) }
        assertFalse(a.toByteArray().copyOfRange(a.size() - 116, a.size()).contentEquals(b.toByteArray().copyOfRange(b.size() - 116, b.size())))
        // the cached key opens both (automatic backups, background restore)
        for (f in listOf(a, b)) {
            assertEquals(100, BackupCrypto.decrypt(ByteArrayInputStream(f.toByteArray())) { BackupCrypto.KeySpec.PasswordKey(d) }.use { it.readBytes() }.size)
        }
    }

    @Test
    fun oldUnsealedFilesStillOpen() {
        val d = PasswordKey.derive("Gold-Hamzad-1405".toCharArray(), params = fast)
        val out = ByteArrayOutputStream()
        BackupCrypto.encrypt(out, BackupCrypto.KeySpec.PasswordKey(d, "hint")).use { it.write("old".toByteArray()) }
        assertFalse(OuterSeal.isSealed(out.toByteArray()))
        assertEquals("old", String(BackupCrypto.decrypt(ByteArrayInputStream(out.toByteArray())) { BackupCrypto.KeySpec.Password("Gold-Hamzad-1405".toCharArray()) }.use { it.readBytes() }))
    }
}
