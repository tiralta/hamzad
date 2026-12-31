package com.velora.multiclone.core.backup

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 0.2.44 (owner 31 Dec): the second, outer layer of a «پشتیبان امن» file. The inner layer is the
 * password layer ([BackupCrypto], AES-256-GCM under Argon2id(password) + a per-file HKDF salt);
 * this outer layer is ChaCha20-Poly1305 under HKDF-SHA256(Hamzad's embedded app secret, a random
 * per-file salt). So a file opens only with Hamzad AND the password; a generic tool with only the
 * password cannot even reach the password layer. The app secret is NOT a lock by itself: it ships
 * inside every copy of Hamzad and can be extracted by reverse engineering, so everything that
 * matters (manifest, data, keys, identity, accounts) stays under the password layer inside.
 *
 * ```
 * header  "HMZS" | version=1 (1) | appKeyId (1) | salt (32) | noncePrefix (7) | chunkSize (int32 BE)
 * chunks  repeated: last (1: 0/1) | ctLen (int32) | ChaCha20-Poly1305(chunk) incl. 16-byte tag
 *   nonce = noncePrefix | chunkIndex (int32 BE) | last ; AAD = the whole header
 * ```
 * The app key id names which embedded secret was used; a secret is never changed or removed once
 * shipped (old backups would no longer open), a new one only gets a new id.
 *
 * ChaCha20-Poly1305 is implemented here (RFC 8439) because Android's own provider has it only
 * from API 28 and Hamzad supports API 26; JVM unit tests check it against RFC 8439 vectors and the
 * JDK's implementation.
 */
object OuterSeal {
    val MAGIC = byteArrayOf('H'.code.toByte(), 'M'.code.toByte(), 'Z'.code.toByte(), 'S'.code.toByte())
    const val VERSION: Byte = 1
    const val SALT_BYTES = 32
    private const val NONCE_PREFIX = 7
    private const val TAG = 16
    const val DEFAULT_CHUNK = 1 shl 20
    private const val MAX_CHUNK = 16 shl 20
    private const val INFO = "hamzad-outer-seal-v1"

    /** Embedded app secrets by id (set by the app at start; tests set their own). */
    @Volatile var secrets: (Int) -> ByteArray? = { null }
    /** The id new files are sealed with. */
    @Volatile var currentKeyId: Int = 1

    class NoAppKey(id: Int) : IOException("this Hamzad does not have app key $id")

    fun isSealed(head: ByteArray): Boolean = head.size >= 4 && head.copyOf(4).contentEquals(MAGIC)

    private fun key(secret: ByteArray, salt: ByteArray): ByteArray = Hkdf.sha256(secret, salt, INFO.toByteArray(), 32)

    fun seal(out: OutputStream, keyId: Int = currentKeyId, chunkSize: Int = DEFAULT_CHUNK): OutputStream {
        require(keyId in 1..255 && chunkSize in 1..MAX_CHUNK)
        val secret = secrets(keyId) ?: throw NoAppKey(keyId)
        val salt = BackupCrypto.randomBytes(SALT_BYTES)
        val h = ByteArrayOutputStream()
        h.write(MAGIC); h.write(VERSION.toInt()); h.write(keyId); h.write(salt)
        h.write(BackupCrypto.randomBytes(NONCE_PREFIX))
        h.write(ByteBuffer.allocate(4).putInt(chunkSize).array())
        val header = h.toByteArray()
        out.write(header)
        return Sealing(out, key(secret, salt), header, chunkSize)
    }

    /** Opens a sealed stream (its magic not yet read). */
    fun open(input: InputStream): InputStream {
        val din = DataInputStream(input)
        val raw = ByteArray(4 + 1 + 1 + SALT_BYTES + NONCE_PREFIX + 4)
        try {
            din.readFully(raw)
        } catch (e: EOFException) {
            throw BackupCrypto.CorruptBackup("file is too short")
        }
        if (!isSealed(raw)) throw BackupCrypto.CorruptBackup("not a sealed Hamzad backup")
        if (raw[4] != VERSION) throw BackupCrypto.CorruptBackup("unsupported sealed version ${raw[4]}")
        val id = raw[5].toInt() and 0xff
        val secret = secrets(id) ?: throw NoAppKey(id)
        val salt = raw.copyOfRange(6, 6 + SALT_BYTES)
        val chunk = ByteBuffer.wrap(raw, raw.size - 4, 4).int
        if (chunk !in 1..MAX_CHUNK) throw BackupCrypto.CorruptBackup("bad chunk size")
        return Opening(din, key(secret, salt), raw, chunk)
    }

    private fun nonce(header: ByteArray, index: Int, last: Boolean): ByteArray {
        val p = header.size - 4 - NONCE_PREFIX
        return ByteBuffer.allocate(12).put(header, p, NONCE_PREFIX).putInt(index).put(if (last) 1 else 0).array()
    }

    private class Sealing(out: OutputStream, private val key: ByteArray, private val header: ByteArray, size: Int) : FilterOutputStream(out) {
        private val buf = ByteArray(size)
        private var n = 0
        private var index = 0
        private var closed = false
        override fun write(b: Int) {
            if (n == buf.size) chunk(false)
            buf[n++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off; var l = len
            while (l > 0) {
                if (n == buf.size) chunk(false)
                val c = minOf(l, buf.size - n)
                System.arraycopy(b, o, buf, n, c)
                n += c; o += c; l -= c
            }
        }

        private fun chunk(last: Boolean) {
            if (index == Int.MAX_VALUE) throw IOException("backup too large")
            val ct = ChaCha20Poly1305.seal(key, nonce(header, index, last), header, buf, 0, n)
            out.write(if (last) 1 else 0)
            out.write(ByteBuffer.allocate(4).putInt(ct.size).array())
            out.write(ct)
            index++; n = 0
        }

        override fun flush() = out.flush()
        override fun close() {
            if (closed) return
            closed = true
            try { chunk(true); out.flush() } finally { out.close() }
        }
    }

    private class Opening(private val din: DataInputStream, private val key: ByteArray, private val header: ByteArray, private val size: Int) : InputStream() {
        private var buf = ByteArray(0)
        private var pos = 0
        private var index = 0
        private var done = false

        private fun next(): Boolean {
            if (done) return false
            val flag = din.read()
            if (flag < 0) throw BackupCrypto.CorruptBackup("backup file is truncated")
            if (flag != 0 && flag != 1) throw BackupCrypto.CorruptBackup("bad chunk flag")
            val len = try { din.readInt() } catch (e: EOFException) { throw BackupCrypto.CorruptBackup("backup file is truncated") }
            if (len < TAG || len > size + TAG) throw BackupCrypto.CorruptBackup("bad chunk length")
            val ct = ByteArray(len)
            try { din.readFully(ct) } catch (e: EOFException) { throw BackupCrypto.CorruptBackup("backup file is truncated") }
            val last = flag == 1
            buf = ChaCha20Poly1305.open(key, nonce(header, index, last), header, ct)
                ?: throw BackupCrypto.CorruptBackup("backup file is damaged or was changed (sealed chunk $index)")
            pos = 0; index++
            if (last) {
                done = true
                if (din.read() != -1) throw BackupCrypto.CorruptBackup("unexpected data after the last chunk")
            } else if (buf.size != size) throw BackupCrypto.CorruptBackup("short chunk before the end")
            return true
        }

        override fun read(): Int {
            while (pos >= buf.size) if (!next()) return -1
            return buf[pos++].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= buf.size) if (!next()) return -1
            val c = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, c)
            pos += c
            return c
        }

        override fun close() = din.close()
    }
}

/** HKDF-SHA256 (RFC 5869). */
object Hkdf {
    fun sha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        require(len in 1..255 * 32)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < len) {
            mac.update(t); mac.update(info); mac.update(i.toByte())
            t = mac.doFinal()
            out.write(t)
            i++
        }
        return out.toByteArray().copyOf(len)
    }
}

/** ChaCha20-Poly1305 AEAD (RFC 8439), 256-bit key, 96-bit nonce, 128-bit tag. */
object ChaCha20Poly1305 {
    private fun rotl(v: Int, c: Int) = (v shl c) or (v ushr (32 - c))

    private fun le(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)

    /** One 64-byte ChaCha20 block for [counter]. */
    fun block(key: ByteArray, counter: Int, nonce: ByteArray, out: ByteArray) {
        val s = IntArray(16)
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574
        for (i in 0 until 8) s[4 + i] = le(key, 4 * i)
        s[12] = counter
        for (i in 0 until 3) s[13 + i] = le(nonce, 4 * i)
        val x = s.copyOf()
        fun qr(a: Int, b: Int, c: Int, d: Int) {
            x[a] += x[b]; x[d] = rotl(x[d] xor x[a], 16)
            x[c] += x[d]; x[b] = rotl(x[b] xor x[c], 12)
            x[a] += x[b]; x[d] = rotl(x[d] xor x[a], 8)
            x[c] += x[d]; x[b] = rotl(x[b] xor x[c], 7)
        }
        for (r in 0 until 10) {
            qr(0, 4, 8, 12); qr(1, 5, 9, 13); qr(2, 6, 10, 14); qr(3, 7, 11, 15)
            qr(0, 5, 10, 15); qr(1, 6, 11, 12); qr(2, 7, 8, 13); qr(3, 4, 9, 14)
        }
        for (i in 0 until 16) {
            val v = x[i] + s[i]
            out[4 * i] = v.toByte(); out[4 * i + 1] = (v ushr 8).toByte(); out[4 * i + 2] = (v ushr 16).toByte(); out[4 * i + 3] = (v ushr 24).toByte()
        }
    }

    fun xor(key: ByteArray, counter: Int, nonce: ByteArray, input: ByteArray, off: Int, len: Int): ByteArray {
        val out = ByteArray(len)
        val ks = ByteArray(64)
        var c = counter
        var i = 0
        while (i < len) {
            block(key, c++, nonce, ks)
            val n = minOf(64, len - i)
            for (j in 0 until n) out[i + j] = (input[off + i + j].toInt() xor ks[j].toInt()).toByte()
            i += n
        }
        return out
    }

    /** Poly1305 (RFC 8439 2.5) with 26-bit limbs. */
    fun poly1305(key: ByteArray, msg: ByteArray): ByteArray {
        val r0 = le(key, 0) and 0x3ffffff
        val r1 = (le(key, 3) ushr 2) and 0x3ffff03
        val r2 = (le(key, 6) ushr 4) and 0x3ffc0ff
        val r3 = (le(key, 9) ushr 6) and 0x3f03fff
        val r4 = (le(key, 12) ushr 8) and 0x00fffff
        val s1 = r1 * 5; val s2 = r2 * 5; val s3 = r3 * 5; val s4 = r4 * 5
        var h0 = 0L; var h1 = 0L; var h2 = 0L; var h3 = 0L; var h4 = 0L
        var i = 0
        val blk = ByteArray(17)
        while (i < msg.size) {
            val n = minOf(16, msg.size - i)
            java.util.Arrays.fill(blk, 0)
            System.arraycopy(msg, i, blk, 0, n)
            blk[n] = 1
            val t0 = le(blk, 0).toLong() and 0xffffffffL
            val t1 = le(blk, 4).toLong() and 0xffffffffL
            val t2 = le(blk, 8).toLong() and 0xffffffffL
            val t3 = le(blk, 12).toLong() and 0xffffffffL
            val hi = (blk[16].toLong() and 0xff)
            h0 += t0 and 0x3ffffff
            h1 += ((t0 ushr 26) or (t1 shl 6)) and 0x3ffffff
            h2 += ((t1 ushr 20) or (t2 shl 12)) and 0x3ffffff
            h3 += ((t2 ushr 14) or (t3 shl 18)) and 0x3ffffff
            h4 += (t3 ushr 8) or (hi shl 24)
            val d0 = h0 * r0 + h1 * s4 + h2 * s3 + h3 * s2 + h4 * s1
            var d1 = h0 * r1 + h1 * r0 + h2 * s4 + h3 * s3 + h4 * s2
            var d2 = h0 * r2 + h1 * r1 + h2 * r0 + h3 * s4 + h4 * s3
            var d3 = h0 * r3 + h1 * r2 + h2 * r1 + h3 * r0 + h4 * s4
            var d4 = h0 * r4 + h1 * r3 + h2 * r2 + h3 * r1 + h4 * r0
            var c = d0 ushr 26; h0 = d0 and 0x3ffffff
            d1 += c; c = d1 ushr 26; h1 = d1 and 0x3ffffff
            d2 += c; c = d2 ushr 26; h2 = d2 and 0x3ffffff
            d3 += c; c = d3 ushr 26; h3 = d3 and 0x3ffffff
            d4 += c; c = d4 ushr 26; h4 = d4 and 0x3ffffff
            h0 += c * 5; c = h0 ushr 26; h0 = h0 and 0x3ffffff
            h1 += c
            i += 16
        }
        // full carry
        var c = h1 ushr 26; h1 = h1 and 0x3ffffff
        h2 += c; c = h2 ushr 26; h2 = h2 and 0x3ffffff
        h3 += c; c = h3 ushr 26; h3 = h3 and 0x3ffffff
        h4 += c; c = h4 ushr 26; h4 = h4 and 0x3ffffff
        h0 += c * 5; c = h0 ushr 26; h0 = h0 and 0x3ffffff
        h1 += c
        // h - p
        var g0 = h0 + 5; c = g0 ushr 26; g0 = g0 and 0x3ffffff
        var g1 = h1 + c; c = g1 ushr 26; g1 = g1 and 0x3ffffff
        var g2 = h2 + c; c = g2 ushr 26; g2 = g2 and 0x3ffffff
        var g3 = h3 + c; c = g3 ushr 26; g3 = g3 and 0x3ffffff
        val g4 = h4 + c - (1L shl 26)
        if (g4 >= 0) { h0 = g0; h1 = g1; h2 = g2; h3 = g3; h4 = g4 }
        // to 128 bits
        val f0 = (h0 or (h1 shl 26)) and 0xffffffffL
        val f1 = ((h1 ushr 6) or (h2 shl 20)) and 0xffffffffL
        val f2 = ((h2 ushr 12) or (h3 shl 14)) and 0xffffffffL
        val f3 = ((h3 ushr 18) or (h4 shl 8)) and 0xffffffffL
        var acc = f0 + (le(key, 16).toLong() and 0xffffffffL)
        val out = ByteArray(16)
        fun put(o: Int, v: Long) { out[o] = v.toByte(); out[o + 1] = (v ushr 8).toByte(); out[o + 2] = (v ushr 16).toByte(); out[o + 3] = (v ushr 24).toByte() }
        put(0, acc)
        acc = f1 + (le(key, 20).toLong() and 0xffffffffL) + (acc ushr 32); put(4, acc)
        acc = f2 + (le(key, 24).toLong() and 0xffffffffL) + (acc ushr 32); put(8, acc)
        acc = f3 + (le(key, 28).toLong() and 0xffffffffL) + (acc ushr 32); put(12, acc)
        return out
    }

    private fun macData(aad: ByteArray, ct: ByteArray, ctOff: Int, ctLen: Int): ByteArray {
        val pad = { n: Int -> (16 - n % 16) % 16 }
        val m = ByteArray(aad.size + pad(aad.size) + ctLen + pad(ctLen) + 16)
        System.arraycopy(aad, 0, m, 0, aad.size)
        val o = aad.size + pad(aad.size)
        System.arraycopy(ct, ctOff, m, o, ctLen)
        val l = ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(aad.size.toLong()).putLong(ctLen.toLong()).array()
        System.arraycopy(l, 0, m, m.size - 16, 16)
        return m
    }

    private fun polyKey(key: ByteArray, nonce: ByteArray): ByteArray {
        val b = ByteArray(64)
        block(key, 0, nonce, b)
        return b.copyOf(32)
    }

    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, pt: ByteArray, off: Int, len: Int): ByteArray {
        require(key.size == 32 && nonce.size == 12)
        val ct = xor(key, 1, nonce, pt, off, len)
        val tag = poly1305(polyKey(key, nonce), macData(aad, ct, 0, ct.size))
        return ct + tag
    }

    /** The plaintext, or null when the tag does not match (wrong key or a changed byte). */
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, ctAndTag: ByteArray): ByteArray? {
        require(key.size == 32 && nonce.size == 12)
        if (ctAndTag.size < 16) return null
        val n = ctAndTag.size - 16
        val tag = poly1305(polyKey(key, nonce), macData(aad, ctAndTag, 0, n))
        if (!MessageDigest.isEqual(tag, ctAndTag.copyOfRange(n, ctAndTag.size))) return null
        return xor(key, 1, nonce, ctAndTag, 0, n)
    }
}
