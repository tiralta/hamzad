package com.velora.multiclone.core.backup

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.MessageDigest
import java.text.Normalizer

/**
 * 0.2.22 «پشتیبان رمزدار» (owner 2026-12-25): backups that survive uninstalling Hamzad and a
 * factory reset are encrypted with a password the user chooses. The password itself is never
 * stored anywhere; only the Argon2id key derived from it (with its random salt) is kept on this
 * phone, wrapped by a non-exportable Android Keystore key, so automatic backups run without
 * asking. Changing the password makes a new salt and key; older backups still need the old one.
 *
 * Password text is normalized before derivation so the same password typed on a Persian or an
 * English keyboard gives the same key: Unicode NFC, Persian (۰-۹) and Arabic-Indic (٠-٩) digits as
 * ASCII digits, Arabic ي/ك as Persian ی/ک. Nothing is trimmed (spaces count).
 */
object PasswordKey {
    /**
     * 0.2.44 (owner, 31 Dec 22:42): the advanced own-passphrase option needs 24+ characters and no
     * character used twice (case-sensitive; a space counts, so at most one space); the default is
     * the generated [BackupKey]. Older passwords still open their backups (only new ones are checked).
     */
    const val MIN_LENGTH = 24
    /** Estimated guessing bits a new password needs ([strengthBits]). */
    const val MIN_BITS = 50.0
    const val MAX_LENGTH = 256
    const val MAX_HINT_BYTES = 120
    const val CHECK_BYTES = 16

    enum class Problem { TOO_SHORT, TOO_LONG, MISMATCH, HINT_IS_PASSWORD, WEAK, REPEATED }

    /** The first character used twice (as the user sees it, after normalizing digits), or null. */
    fun firstRepeat(password: CharArray): String? {
        val n = normalized(password)
        val seen = HashSet<Int>()
        for (cp in n.codePoints().toArray()) if (!seen.add(cp)) return String(Character.toChars(cp))
        return null
    }

    /** Live hint data while typing: length in characters and the first repeated character. */
    data class Live(val length: Int, val repeat: String?, val enough: Boolean)

    fun live(password: CharArray): Live {
        val n = normalized(password)
        val len = n.codePointCount(0, n.length)
        return Live(len, firstRepeat(password), len >= MIN_LENGTH)
    }

    private val COMMON = listOf(
        "password", "passw0rd", "123456", "1234567890", "qwerty", "qwertyuiop", "asdfgh", "zxcvbn", "iloveyou",
        "admin", "welcome", "letmein", "abc123", "111111", "000000", "hamzad", "tiralta", "velora", "google",
        "samsung", "android", "iran", "tehran", "1qaz2wsx", "q1w2e3r4", "monkey", "dragon", "football", "secret",
        "رمز", "رمزعبور", "گذرواژه", "سلام", "ایران", "تهران", "عشق", "خدا", "همزاد", "۱۲۳۴۵۶",
    )

    /**
     * 0.2.44: a rough guessing-cost estimate (bits): length × log2(alphabet size of the character
     * classes used), lowered for repeats and runs. Not a proof of strength; it stops the passwords an
     * attacker tries first (short, one class, common words, keyboard runs, one repeated character).
     */
    fun strengthBits(password: CharArray): Double {
        val n = normalized(password)
        val cps = n.codePoints().toArray()
        if (cps.isEmpty()) return 0.0
        var lower = false; var upper = false; var digit = false; var symbol = false; var other = false; var space = false
        for (c in cps) when {
            c in 'a'.code..'z'.code -> lower = true
            c in 'A'.code..'Z'.code -> upper = true
            c in '0'.code..'9'.code -> digit = true
            c == ' '.code -> space = true
            c < 128 -> symbol = true
            else -> other = true
        }
        var pool = 0
        if (lower) pool += 26; if (upper) pool += 26; if (digit) pool += 10; if (symbol) pool += 33; if (space) pool += 1; if (other) pool += 40
        // characters that add little: repeats of the previous character and +1/-1 runs (abcd, 1234)
        var effective = 1.0
        for (i in 1 until cps.size) {
            val d = cps[i] - cps[i - 1]
            effective += if (d == 0 || d == 1 || d == -1) 0.25 else 1.0
        }
        val unique = cps.toSet().size
        effective = minOf(effective, unique * 2.0)
        var bits = effective * (Math.log(pool.toDouble()) / Math.log(2.0))
        val low = n.lowercase()
        for (w in COMMON) if (low.contains(w)) bits -= w.length * 3.0
        return maxOf(0.0, bits)
    }

    /** True for a password an attacker would try early ([strengthBits] below [MIN_BITS]). */
    fun isWeak(password: CharArray): Boolean = strengthBits(password) < MIN_BITS

    /** Null when [password] (and its repeat) can be used. */
    fun validate(password: CharArray, repeat: CharArray? = null, hint: String? = null): Problem? {
        val n = normalized(password) // a String cannot be wiped; kept short-lived on purpose
        val len = n.codePointCount(0, n.length)
        if (len < MIN_LENGTH) return Problem.TOO_SHORT
        if (len > MAX_LENGTH) return Problem.TOO_LONG
        if (firstRepeat(password) != null) return Problem.REPEATED
        if (repeat != null && normalized(repeat) != n) return Problem.MISMATCH
        if (hint != null && hint.isNotBlank() && normalized(hint.toCharArray()).contains(n)) return Problem.HINT_IS_PASSWORD
        if (isWeak(password)) return Problem.WEAK
        return null
    }

    private fun normalized(cs: CharArray): String {
        val nfc = Normalizer.normalize(CharBuffer.wrap(cs), Normalizer.Form.NFC)
        val sb = StringBuilder(nfc.length)
        for (ch in nfc) {
            sb.append(
                when (ch) {
                    in '\u06F0'..'\u06F9' -> '0' + (ch - '\u06F0')
                    in '\u0660'..'\u0669' -> '0' + (ch - '\u0660')
                    '\u064A' -> '\u06CC'
                    '\u0643' -> '\u06A9'
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    /** UTF-8 bytes of the normalized password (callers wipe them). */
    fun normalize(password: CharArray): ByteArray {
        val n = normalized(password)
        val bb = Charsets.UTF_8.encode(CharBuffer.wrap(n))
        val out = ByteArray(bb.remaining())
        bb.get(out)
        if (bb.hasArray()) bb.array().fill(0)
        return out
    }

    /** A key derived from the password: what this phone keeps (wrapped) for automatic backups. */
    class Derived(val key: ByteArray, val salt: ByteArray, val params: Argon2Kdf.Params) {
        val check: ByteArray get() = checkOf(key)

        /** salt(16) | mem | iter | par (int32 each) | key(32); never leaves the phone unwrapped. */
        fun encode(): ByteArray = ByteBuffer.allocate(salt.size + 12 + key.size)
            .put(salt).putInt(params.memoryKiB).putInt(params.iterations).putInt(params.parallelism).put(key).array()

        fun sameSalt(other: ByteArray, p: Argon2Kdf.Params) = MessageDigest.isEqual(salt, other) && params == p

        companion object {
            fun decode(b: ByteArray): Derived? = runCatching {
                require(b.size == BackupCrypto.SALT_BYTES + 12 + BackupCrypto.KEY_BYTES)
                val bb = ByteBuffer.wrap(b)
                val salt = ByteArray(BackupCrypto.SALT_BYTES).also { bb.get(it) }
                val p = Argon2Kdf.Params(bb.int, bb.int, bb.int)
                require(p.valid())
                val key = ByteArray(BackupCrypto.KEY_BYTES).also { bb.get(it) }
                Derived(key, salt, p)
            }.getOrNull()
        }
    }

    fun derive(password: CharArray, salt: ByteArray = BackupCrypto.randomBytes(BackupCrypto.SALT_BYTES), params: Argon2Kdf.Params = Argon2Kdf.Params()): Derived {
        val bytes = normalize(password)
        try {
            if (bytes.isEmpty()) throw BackupCrypto.WrongKey("empty password")
            return Derived(Argon2Kdf.derive(bytes, salt, params), salt.copyOf(), params)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * A short public check value of the key, stored in the file header: a wrong password is told
     * apart from a damaged file before any data is read. It reveals nothing a GCM tag would not.
     */
    fun checkOf(key: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("hamzad-password-check-v1".toByteArray())
        md.update(key)
        return md.digest().copyOf(CHECK_BYTES)
    }

    /** The optional hint as stored in the clear (trimmed, at most [MAX_HINT_BYTES] UTF-8 bytes). */
    fun cleanHint(hint: String?): String? {
        val t = hint?.trim()?.replace(Regex("[\\p{Cc}]"), " ") ?: return null
        if (t.isEmpty()) return null
        var s = t
        while (s.toByteArray(Charsets.UTF_8).size > MAX_HINT_BYTES) s = s.substring(0, s.offsetByCodePoints(0, s.codePointCount(0, s.length) - 1))
        return s
    }
}
