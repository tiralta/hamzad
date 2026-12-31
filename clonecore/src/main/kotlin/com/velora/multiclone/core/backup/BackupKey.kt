package com.velora.multiclone.core.backup

import java.security.SecureRandom

/**
 * 0.2.44 (owner 31 Dec): the default «کلید پشتیبان» is made by Hamzad, not chosen by the user:
 * 25 random characters from 31 that cannot be confused (no 0/O, 1/I/L), about 124 bits, shown as
 * 5 groups of 5 ("7KQ2M-9XDHR-…"). Typing or pasting is forgiving: case, spaces, dashes, a ZWNJ
 * and Persian digits do not matter. It is used exactly like a password (Argon2id with its own salt
 * → the inner layer of [BackupCrypto]); a random 124-bit key needs no heavy stretching, so the
 * KDF is lighter ([PARAMS]) but still salted. Made on the phone from SecureRandom; never stored
 * readable (only the derived key, wrapped by the phone's keystore, like a password).
 */
object BackupKey {
    const val ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"
    const val LENGTH = 25
    const val GROUP = 5
    /** ~124 bits. */
    val BITS: Double get() = LENGTH * Math.log(ALPHABET.length.toDouble()) / Math.log(2.0)
    /** Lighter Argon2id for a random key (16 MiB, 2 passes): the key itself carries the strength. */
    val PARAMS = Argon2Kdf.Params(memoryKiB = 16 * 1024, iterations = 2, parallelism = 1)
    private val random = SecureRandom()

    fun generate(): String {
        val sb = StringBuilder()
        repeat(LENGTH) { sb.append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        return format(sb.toString())
    }

    fun format(norm: String): String = norm.chunked(GROUP).joinToString("-")

    /** The canonical 25 characters, or null when [input] is not a backup key (then it may be a passphrase). */
    fun normalize(input: CharArray): String? {
        val sb = StringBuilder()
        for (c0 in input) {
            val c = c0.uppercaseChar()
            when {
                c == ' ' || c == '-' || c == '\u200c' || c == '\t' || c == '\n' || c == '\r' || c == '_' || c == '\u00a0' -> continue
                c in '۰'..'۹' -> { val d = '0' + (c - '۰'); if (ALPHABET.indexOf(d) < 0) return null; sb.append(d) }
                ALPHABET.indexOf(c) >= 0 -> sb.append(c)
                else -> return null
            }
            if (sb.length > LENGTH) return null
        }
        return if (sb.length == LENGTH) sb.toString() else null
    }

    /** The last group, for «پنج نویسهٔ آخر کلید را بنویسید» before the first backup. */
    fun lastGroup(key: String): String = (normalize(key.toCharArray()) ?: key).takeLast(GROUP)

    /** True when [typed] is the last group of [key] (or the whole key), forgiving like [normalize]. */
    fun confirms(key: String, typed: CharArray): Boolean {
        val k = normalize(key.toCharArray()) ?: return false
        normalize(typed)?.let { return it == k }
        val t = String(typed).filter { !it.isWhitespace() && it != '-' && it != '\u200c' }.uppercase()
        return t.length == GROUP && t == k.takeLast(GROUP)
    }

    /**
     * What to derive with for what the user typed at a restore: the canonical key first when it looks
     * like one, then the text as typed (a passphrase of the advanced option).
     */
    fun candidates(typed: CharArray): List<CharArray> {
        val out = ArrayList<CharArray>()
        normalize(typed)?.let { out += it.toCharArray() }
        out += typed.copyOf()
        return out
    }
}
