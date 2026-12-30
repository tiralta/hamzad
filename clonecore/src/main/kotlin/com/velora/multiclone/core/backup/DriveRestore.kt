package com.velora.multiclone.core.backup

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile

/**
 * 0.2.39 (owner 2026-12-30): «بازیابی از Google Drive» in the new app (com.tiralta.hamzad, same
 * Google Cloud project, so the same Drive appDataFolder as the old app).
 *
 * Both kinds of Hamzad backups in the account's appDataFolder are listed, newest first:
 *  - [Kind.SAFE] «پشتیبان رمزدار» (0.2.22+, "hz-p-<hex>.bin", appProperties hmzPw=1): the user's
 *    backup password opens it;
 *  - [Kind.ACCOUNT] the older automatic Google-account backups ("hz-b-<hex>.bin", before 0.2.9
 *    final "hamzad-backup-…"): opened with the account's keyring (Drive escrow in the key file
 *    = the Google account alone; a recovery code only for key files without an escrow).
 *
 * The download is part of the background restore job and resumable: the file grows in the app's
 * private folder; after a lost connection or a killed process the next request asks Drive only for
 * the bytes still missing (HTTP Range), and the restore reads the file while it grows
 * ([GrowingFileInput]), so the first copies are restored before the whole file is here.
 * No Android, no HTTP here: [Api] is the Drive client (fake in the tests).
 */
object DriveRestore {
    /** The automatic Google-account backups (0.2.9 final names) and their older names. */
    const val ACCOUNT_PREFIX = "hz-b-"
    const val LEGACY_ACCOUNT_PREFIX = "hamzad-backup-"
    val PREFIXES = listOf(SafeBackup.DRIVE_PREFIX, ACCOUNT_PREFIX, LEGACY_ACCOUNT_PREFIX)

    enum class Kind { SAFE, ACCOUNT }

    data class RemoteFile(val id: String, val name: String, val size: Long, val appProperties: Map<String, String>?)

    /** One backup in Drive. [cloneCount] from its clear properties (null when unknown). */
    data class Backup(
        val id: String,
        val name: String,
        val size: Long,
        val createdAt: Long,
        val kind: Kind,
        val cloneCount: Int?,
        val installTag: String?,
    ) {
        /** The user types the backup password (SAFE); ACCOUNT backups open with the Google account. */
        val needsPassword get() = kind == Kind.SAFE
    }

    /** A download answer: [stream] starts at byte [start] of the file (0 when Drive ignored the range). */
    class Ranged(val stream: InputStream, val start: Long)

    /** A Drive error that trying again cannot fix (not found, no access): the download stops. */
    class Fatal(message: String) : IOException(message)

    interface Api {
        /** Files in appDataFolder whose name starts with [prefix]. */
        fun list(prefix: String): List<RemoteFile>

        /** The file's bytes from [offset] on (HTTP Range); throws [Fatal] for errors not worth retrying. */
        fun openFrom(id: String, offset: Long): Ranged
    }

    /** One Drive file as a backup of ours, or null (another file, empty / newer-format backup). */
    fun parse(f: RemoteFile): Backup? {
        if (f.name.startsWith(SafeBackup.DRIVE_PREFIX)) {
            val s = SafeBackup.parseDrive(f.id, f.name, f.size, f.appProperties) ?: return null
            if (s.cloneCount == 0) return null
            return Backup(f.id, f.name, f.size, s.createdAt, Kind.SAFE, s.cloneCount, s.installTag)
        }
        if (f.name.startsWith(ACCOUNT_PREFIX) || f.name.startsWith(LEGACY_ACCOUNT_PREFIX)) {
            val s = BackupSummary.fromProperties(f.appProperties) ?: return null
            if (s.cloneCount <= 0 || s.formatVersion > BackupManifest.FORMAT_VERSION) return null
            return Backup(f.id, f.name, f.size, s.createdAt, Kind.ACCOUNT, s.cloneCount, s.installId.take(8).ifEmpty { null })
        }
        return null
    }

    /** Newest first; on the same time the password backup first; one entry per Drive file. */
    fun sortNewest(list: List<Backup>): List<Backup> =
        list.distinctBy { it.id }.sortedWith(compareByDescending<Backup> { it.createdAt }.thenBy { it.kind }.thenBy { it.id })

    /** Every Hamzad backup in the account's appDataFolder, newest first. */
    fun listAll(api: Api): List<Backup> =
        sortNewest(PREFIXES.flatMap { p -> api.list(p).filter { it.name.startsWith(p) } }.mapNotNull(::parse))

    /**
     * Downloads [id] ([size] bytes; ≤ 0 = unknown) into [file], continuing from the bytes it already
     * has. Network errors: up to [maxFailures] tries in a row (a try that got bytes resets the
     * count), waiting 2 s, 4 s … (max 60 s) between them. Returns true when complete, false when
     * [isCancelled]. Throws [Fatal] at once, other errors after the last try.
     */
    fun download(
        api: Api,
        id: String,
        size: Long,
        file: File,
        onBytes: (Long) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        maxFailures: Int = 8,
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): Boolean {
        var failures = 0
        file.parentFile?.mkdirs()
        while (true) {
            if (isCancelled()) return false
            var have = if (file.exists()) file.length() else 0L
            if (size > 0 && have > size) { RandomAccessFile(file, "rw").use { it.setLength(0) }; have = 0 }
            if (size > 0 && have == size) { onBytes(have); return true }
            try {
                val r = api.openFrom(id, have)
                r.stream.use { input ->
                    if (r.start != have) {
                        if (r.start != 0L) throw IOException("Drive answered from byte ${r.start}, asked $have")
                        RandomAccessFile(file, "rw").use { it.setLength(0) } // range ignored: from the start
                        have = 0
                    }
                    FileOutputStream(file, true).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (isCancelled()) return false
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            out.write(buf, 0, n)
                            have += n
                            failures = 0
                            onBytes(have)
                        }
                        out.flush()
                    }
                }
                if (size <= 0) return true
                if (file.length() >= size) { onBytes(file.length()); return true }
                throw IOException("download ended at ${file.length()} of $size")
            } catch (e: Fatal) {
                throw e
            } catch (e: IOException) {
                if (isCancelled()) return false
                if (++failures >= maxFailures) throw e
                sleep(minOf(60_000L, 2_000L * failures))
            }
        }
    }

    /**
     * Reads [file] while it is being downloaded: at its current end it waits for more bytes
     * instead of ending, until [isComplete] (then the real end), [failure] (IOException) or
     * [isCancelled] (InterruptedIOException).
     */
    class GrowingFileInput(
        file: File,
        private val isComplete: () -> Boolean,
        private val failure: () -> Throwable? = { null },
        private val isCancelled: () -> Boolean = { false },
        private val pollMs: Long = 200,
    ) : InputStream() {
        private val raf = RandomAccessFile(file, "r")

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else (b[0].toInt() and 0xff)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (true) {
                val n = raf.read(b, off, len)
                if (n > 0) return n
                if (isComplete()) {
                    // finished meanwhile: what is in the file now is all there is
                    val m = raf.read(b, off, len)
                    return if (m > 0) m else -1
                }
                failure()?.let { throw IOException("download failed: ${it.message}", it) }
                if (isCancelled()) throw InterruptedIOException("cancelled")
                try { Thread.sleep(pollMs) } catch (e: InterruptedException) { throw InterruptedIOException("interrupted") }
            }
        }

        override fun skip(n: Long): Long {
            if (n <= 0) return 0
            val buf = ByteArray(minOf(n, 64L * 1024).toInt())
            var left = n
            while (left > 0) {
                val r = read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (r < 0) break
                left -= r
            }
            return n - left
        }

        override fun close() = raf.close()
    }
}
