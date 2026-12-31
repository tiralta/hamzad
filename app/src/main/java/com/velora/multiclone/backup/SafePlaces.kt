package com.velora.multiclone.backup

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.velora.multiclone.core.backup.SafeBackup
import com.velora.multiclone.core.backup.SafeSync
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream

/**
 * 0.2.22 «پوشهٔ پشتیبان روی گوشی»: a folder the user picked once with the system picker (Storage
 * Access Framework, ACTION_OPEN_DOCUMENT_TREE, persisted permission). Files written there belong
 * to the user's storage, not to Hamzad, so they stay when Hamzad is uninstalled; after a reinstall
 * the user picks the same folder (or one file) again to restore.
 */
class SafFolderPlace(private val context: Context, private val tree: Uri) : SafeSync.Place {
    override val where = SafeBackup.Where.PHONE
    private val cr get() = context.contentResolver
    private val treeDoc: String = DocumentsContract.getTreeDocumentId(tree)
    private val parent: Uri = DocumentsContract.buildDocumentUriUsingTree(tree, treeDoc)

    override fun list(): List<SafeBackup.Stored> {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDoc)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val out = ArrayList<SafeBackup.Stored>()
        cr.query(kids, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val size = if (c.isNull(2)) 0L else c.getLong(2)
                SafeBackup.parseFile(id, name, size)?.let { out += it }
            }
        } ?: throw FileNotFoundException("folder not readable")
        return out
    }

    override fun put(file: File, createdAt: Long, installId: String, cloneCount: Int): SafeBackup.Stored {
        val name = SafeBackup.fileName(createdAt, installId)
        val doc = DocumentsContract.createDocument(cr, parent, "application/octet-stream", name)
            ?: throw FileNotFoundException("could not create $name")
        try {
            (cr.openOutputStream(doc, "w") ?: throw FileNotFoundException("could not write $name")).use { out ->
                file.inputStream().use { it.copyTo(out, 256 * 1024) }
            }
        } catch (t: Throwable) {
            runCatching { DocumentsContract.deleteDocument(cr, doc) }
            throw t
        }
        val id = DocumentsContract.getDocumentId(doc)
        // the provider may have renamed it ("name (1)") when the name was taken
        return SafeBackup.parseFile(id, name, file.length()) ?: SafeBackup.Stored(id, name, where, createdAt, file.length(), null)
    }

    override fun download(s: SafeBackup.Stored, out: OutputStream) {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, s.id)
        (cr.openInputStream(uri) ?: throw FileNotFoundException(s.name)).use { it.copyTo(out, 256 * 1024) }
    }

    override fun delete(s: SafeBackup.Stored) {
        DocumentsContract.deleteDocument(cr, DocumentsContract.buildDocumentUriUsingTree(tree, s.id))
    }

    companion object {
        /** A readable name for the picked folder ("Documents/Hamzad"), for the settings row. */
        fun displayName(tree: Uri): String = runCatching {
            val id = DocumentsContract.getTreeDocumentId(tree)
            id.substringAfter(':', id).ifEmpty { id }
        }.getOrDefault(tree.lastPathSegment ?: "")
    }
}

/**
 * Debug builds only (emulator smoke, .github/offdevice.sh): the same backup / restore code path,
 * with a plain directory (e.g. /sdcard/Documents/HamzadSmoke) instead of the picked SAF folder,
 * because the system picker cannot be driven from adb.
 */
class DirPlace(private val dir: File) : SafeSync.Place {
    override val where = SafeBackup.Where.PHONE
    override fun list(): List<SafeBackup.Stored> {
        val files = dir.listFiles() ?: throw FileNotFoundException("not readable: $dir")
        return files.mapNotNull { SafeBackup.parseFile(it.name, it.name, it.length()) }
    }

    override fun put(file: File, createdAt: Long, installId: String, cloneCount: Int): SafeBackup.Stored {
        dir.mkdirs()
        val name = SafeBackup.fileName(createdAt, installId)
        val tmp = File(dir, "$name.part")
        file.inputStream().use { i -> tmp.outputStream().use { i.copyTo(it, 256 * 1024) } }
        val dst = File(dir, name)
        if (!tmp.renameTo(dst)) { tmp.delete(); throw FileNotFoundException("rename failed: $dst") }
        return SafeBackup.parseFile(name, name, dst.length())!!
    }

    override fun download(s: SafeBackup.Stored, out: OutputStream) {
        File(dir, s.id).inputStream().use { it.copyTo(out, 256 * 1024) }
    }

    override fun delete(s: SafeBackup.Stored) {
        File(dir, s.id).delete()
    }
}

/**
 * «اتصال Google Drive»: the Hamzad folder in the user's own Drive (appDataFolder, scope
 * drive.appdata only; the user's files are not visible to Hamzad and these are hidden from the
 * Drive UI). Only the encrypted file is uploaded; names are random and the few appProperties
 * carry no app names ([SafeBackup.driveProps]).
 */
class DrivePlace(private val drive: DriveClient) : SafeSync.Place {
    override val where = SafeBackup.Where.DRIVE

    override fun list(): List<SafeBackup.Stored> =
        drive.list(SafeBackup.DRIVE_PREFIX).mapNotNull { SafeBackup.parseDrive(it.id, it.name, it.size, it.appProperties) }

    override fun put(file: File, createdAt: Long, installId: String, cloneCount: Int): SafeBackup.Stored {
        val name = SafeBackup.DRIVE_PREFIX + com.velora.multiclone.core.backup.BackupCrypto.randomBytes(12)
            .joinToString("") { "%02x".format(it) } + ".bin"
        val props = SafeBackup.driveProps(createdAt, installId, cloneCount)
        val f = drive.upload(file, name, props)
        return SafeBackup.parseDrive(f.id, f.name, f.size, props) ?: SafeBackup.Stored(f.id, name, where, createdAt, file.length(), null)
    }

    override fun download(s: SafeBackup.Stored, out: OutputStream) = drive.download(s.id, out)

    override fun delete(s: SafeBackup.Stored) = drive.delete(s.id)
}

/**
 * 0.2.44 (owner 31 Dec): Hamzad saves and finds its backups by itself, no folder to pick: every
 * «پشتیبان امن» file goes to the phone's Documents/Hamzad folder through MediaStore (Android 10+,
 * no permission needed). The files stay when Hamzad is uninstalled and can be copied to another
 * phone; they are encrypted under the backup password (and Hamzad's outer layer), so seeing them
 * in storage reveals nothing.
 *
 * Finding them: this install sees the files it wrote. After a reinstall or on a new phone Android
 * hides files another install wrote (scoped storage); then one system prompt opens straight at
 * Documents/Hamzad («استفاده از این پوشه») and the folder becomes a [SafFolderPlace]. With
 * all-files access (debug builds on CI only) the folder is read directly.
 */
@android.annotation.SuppressLint("NewApi") // only made on Android 10+ (create)
class AutoFolderPlace private constructor(private val context: Context) : SafeSync.Place {
    override val where = SafeBackup.Where.PHONE
    private val cr get() = context.contentResolver

    companion object {
        const val RELATIVE = "Documents/Hamzad/"
        fun supported() = android.os.Build.VERSION.SDK_INT >= 29
        fun create(c: Context): AutoFolderPlace? = if (android.os.Build.VERSION.SDK_INT >= 29) AutoFolderPlace(c.applicationContext) else null

        /** /sdcard/Documents/Hamzad (for the existence check and all-files access). */
        fun dir(): File = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS), "Hamzad")

        /** The folder exists on this phone (maybe with backups another install wrote, which this one cannot list). */
        fun folderExists(): Boolean = runCatching { dir().isDirectory }.getOrDefault(false)

        /** The SAF document of Documents/Hamzad, for the picker's EXTRA_INITIAL_URI. */
        fun initialUri(): Uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Documents/Hamzad")

        private fun allFiles(): Boolean = android.os.Build.VERSION.SDK_INT >= 30 && runCatching { android.os.Environment.isExternalStorageManager() }.getOrDefault(false)
    }

    private val collection: Uri get() = android.provider.MediaStore.Files.getContentUri("external")

    override fun list(): List<SafeBackup.Stored> {
        val out = LinkedHashMap<String, SafeBackup.Stored>()
        val cols = arrayOf(android.provider.BaseColumns._ID, android.provider.MediaStore.MediaColumns.DISPLAY_NAME, android.provider.MediaStore.MediaColumns.SIZE)
        cr.query(collection, cols, "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(RELATIVE), null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = c.getString(1) ?: continue
                SafeBackup.parseFile("ms:$id", name, if (c.isNull(2)) 0L else c.getLong(2))?.let { out[name] = it }
            }
        }
        if (allFiles()) {
            dir().listFiles()?.forEach { f ->
                if (f.name !in out) SafeBackup.parseFile("file:" + f.name, f.name, f.length())?.let { out[f.name] = it }
            }
        }
        return out.values.toList()
    }

    override fun put(file: File, createdAt: Long, installId: String, cloneCount: Int): SafeBackup.Stored {
        val name = SafeBackup.fileName(createdAt, installId)
        val v = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE)
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = cr.insert(collection, v) ?: throw FileNotFoundException("could not create $RELATIVE$name")
        try {
            (cr.openOutputStream(uri, "w") ?: throw FileNotFoundException("could not write $name")).use { out ->
                file.inputStream().use { it.copyTo(out, 256 * 1024) }
            }
            cr.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (t: Throwable) {
            runCatching { cr.delete(uri, null, null) }
            throw t
        }
        // MediaStore may have renamed it ("name (1)") when the name was taken; read the real name back
        val real = runCatching {
            cr.query(uri, arrayOf(android.provider.MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: name
        val id = "ms:" + android.content.ContentUris.parseId(uri)
        return SafeBackup.parseFile(id, real, file.length()) ?: SafeBackup.Stored(id, real, where, createdAt, file.length(), null)
    }

    private fun uriOf(s: SafeBackup.Stored): Uri? =
        if (s.id.startsWith("ms:")) android.content.ContentUris.withAppendedId(collection, s.id.removePrefix("ms:").toLong()) else null

    override fun download(s: SafeBackup.Stored, out: OutputStream) {
        val u = uriOf(s)
        if (u != null) (cr.openInputStream(u) ?: throw FileNotFoundException(s.name)).use { it.copyTo(out, 256 * 1024) }
        else File(dir(), s.id.removePrefix("file:")).inputStream().use { it.copyTo(out, 256 * 1024) }
    }

    override fun delete(s: SafeBackup.Stored) {
        val u = uriOf(s)
        if (u != null) cr.delete(u, null, null) else File(dir(), s.id.removePrefix("file:")).delete()
    }
}
