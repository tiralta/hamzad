package com.velora.multiclone.backup

import android.util.Log
import com.velora.multiclone.core.backup.DriveRestore
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * Debug builds only (offdevice smoke, case D): the emulator has no Google account, so the
 * «بازیابی از Google Drive» job is run against this stand-in: a local backup file served like
 * Drive's ranged download, slowly ([bytesPerSecond]), so the smoke can kill Hamzad mid-download and
 * see the job continue from the bytes it already has. [id] is the file's absolute path.
 */
class LocalDriveApi(private val bytesPerSecond: Long) : DriveRestore.Api {
    override fun list(prefix: String): List<DriveRestore.RemoteFile> = emptyList()

    override fun openFrom(id: String, offset: Long): DriveRestore.Ranged {
        val f = File(id)
        if (!f.isFile) throw DriveRestore.Fatal("debug drive: no $id")
        Log.i("HamzadSafeRestore", "drive debug open from $offset of ${f.length()}")
        val raf = RandomAccessFile(f, "r").apply { seek(offset.coerceAtMost(length())) }
        val rate = bytesPerSecond.coerceAtLeast(16 * 1024)
        return DriveRestore.Ranged(object : InputStream() {
            override fun read(): Int = raf.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = raf.read(b, off, minOf(len, 16 * 1024))
                if (n > 0) Thread.sleep(n * 1000L / rate)
                return n
            }
            override fun close() = raf.close()
        }, offset)
    }
}
