package com.velora.multiclone.core.backup

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The plaintext archive inside an encrypted backup: a zip whose FIRST entry is manifest.json,
 * then each copy's files as the engine stores them:
 *
 * ```
 * manifest.json
 * clones/<package>@<slot>/data/...   <- blackbox/data/user/<slot>/<package>
 * clones/<package>@<slot>/de/...     <- blackbox/data/user_de/<slot>/<package>
 * clones/<package>@<slot>/ext/...    <- <external files>/blackbox/storage/emulated/<slot>/Android/data/<package>
 * clones/<package>@<slot>/keys/softkeys.bin  <- the copy's software keystore (full restore), see below
 * ```
 *
 * "keys" (format 2): with «بازگردانی کامل حساب» on, a copy's keys live in Hamzad's software
 * keystore; its key list is put here in plain form (the archive itself is encrypted with the
 * account's backup key, BackupCrypto) and handed back to the caller on extract, never written
 * as a file: the caller re-encrypts it for the new install before the copy starts.
 *
 * Left out: caches, code_cache, lib (a link to the app's own libraries) and anything that is not
 * a regular file or directory (symbolic links are never followed). Reading checks every entry
 * name, so a crafted archive cannot write outside the target folders.
 *
 * 0.2.44 (owner 31 Dec: a restore must lose nothing a copy owns): no_backup is carried too (the
 * copy keeps its own device identity, so its device-bound ids belong with it), and two more
 * parts: "media" (<copy's sdcard>/Android/media/<package>, e.g. a messenger's media) and "obb"
 * (<copy's sdcard>/Android/obb/<package>). A backup with media/obb entries is format 4
 * ([BackupManifest.versionFor]): an older reader refuses it cleanly instead of failing midway.
 */
object BackupArchive {
    const val MANIFEST = "manifest.json"
    const val PART_DATA = "data"
    const val PART_DE = "de"
    const val PART_EXT = "ext"
    /** 0.2.44: <copy's sdcard>/Android/media/<package>. */
    const val PART_MEDIA = "media"
    /** 0.2.44: <copy's sdcard>/Android/obb/<package>. */
    const val PART_OBB = "obb"
    /** In-memory blobs (software keystore), not a folder. */
    const val PART_KEYS = "keys"
    const val KEYS_FILE = "softkeys.bin"
    /** The copy's own AccountManager accounts (engine AccountsCodec bytes), «بازیابی کامل». */
    const val ACCOUNTS_FILE = "accounts.bin"
    val PARTS = listOf(PART_DATA, PART_DE, PART_EXT, PART_MEDIA, PART_OBB)
    /** Parts an archive of format < 4 cannot hold. */
    val FORMAT4_PARTS = setOf(PART_MEDIA, PART_OBB)
    private val ALL_PARTS = PARTS + PART_KEYS
    private const val MAX_BLOB = 16 shl 20
    private const val CLONES = "clones/"
    private val EXCLUDED_TOP = mapOf(
        PART_DATA to setOf("cache", "code_cache", "lib"),
        PART_DE to setOf("cache", "code_cache", "lib"),
        PART_EXT to setOf("cache"),
    )
    /** Top-level folders of a copy's data that are never carried (true caches and the library link). */
    val NOT_CARRIED_TOP = setOf("cache", "code_cache", "lib")
    private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")

    fun cloneKey(packageName: String, slot: Int) = "$packageName@$slot"

    fun isSafePackage(name: String) = name.length <= 255 && PACKAGE.matches(name)

    /**
     * One copy to back up: its manifest entry (without counts), its folders by part, and its
     * in-memory blobs (name -> bytes, part "keys").
     */
    class Source(
        val entry: BackupManifest.Entry,
        val parts: Map<String, File>,
        val blobs: Map<String, ByteArray> = emptyMap(),
        /** 0.2.43: more top-level folders left out of this source only (part -> names), e.g. GMS's downloaded modules. */
        val skipTop: Map<String, Set<String>> = emptyMap(),
    )

    /**
     * 0.2.43: Google Play services' own downloaded code modules (app_chimera: hundreds of MB per
     * slot, fetched again by Play services) are not backed up with a slot's Google services.
     */
    val SERVICE_SKIP_TOP: Map<String, Set<String>> = mapOf(PART_DATA to setOf("app_chimera"))

    data class Stats(val files: Long, val bytes: Long)

    fun isExcluded(part: String, relPath: String): Boolean {
        val top = relPath.substringBefore('/')
        return top in (EXCLUDED_TOP[part] ?: emptySet())
    }

    private fun isLink(f: File) = Files.isSymbolicLink(f.toPath())

    private fun walk(part: String, root: File, skip: Set<String> = emptySet(), visit: (File, String) -> Unit) {
        if (!root.isDirectory || isLink(root)) return
        fun rec(dir: File, rel: String) {
            val kids = dir.listFiles() ?: return
            kids.sortBy { it.name }
            for (k in kids) {
                val r = if (rel.isEmpty()) k.name else "$rel/${k.name}"
                if (isExcluded(part, r) || isLink(k) || (skip.isNotEmpty() && r.substringBefore('/') in skip)) continue
                if (Files.isDirectory(k.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    visit(k, "$r/")
                    rec(k, r)
                } else if (Files.isRegularFile(k.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    visit(k, r)
                }
            }
        }
        rec(root, "")
    }

    /** True when [part] of [source] has at least one file that would be written. */
    fun hasFiles(source: Source, part: String): Boolean {
        val root = source.parts[part] ?: return false
        var any = false
        try {
            walk(part, root, source.skipTop[part] ?: emptySet()) { _, rel -> if (!rel.endsWith("/")) { any = true; throw StopWalk() } }
        } catch (e: StopWalk) {
        }
        return any
    }

    private class StopWalk : RuntimeException()

    /** Per part: files and bytes (restore summary / CI comparison). */
    fun scanParts(source: Source): Map<String, Stats> {
        val out = LinkedHashMap<String, Stats>()
        for ((part, root) in source.parts) {
            var files = 0L
            var bytes = 0L
            walk(part, root, source.skipTop[part] ?: emptySet()) { f, rel -> if (!rel.endsWith("/")) { files++; bytes += f.length() } }
            out[part] = Stats(files, bytes)
        }
        return out
    }

    fun scan(source: Source): Stats {
        var files = 0L
        var bytes = 0L
        for ((part, root) in source.parts) {
            walk(part, root, source.skipTop[part] ?: emptySet()) { f, rel -> if (!rel.endsWith("/")) { files++; bytes += f.length() } }
        }
        return Stats(files, bytes)
    }

    /**
     * Writes the archive. [manifest] is written as given (fill in counts with [scan] first).
     * [sources] are written in [BackupManifest.archiveOrder] (0.2.43: a slot's Google services
     * before its first copy), whatever order they come in.
     * [onFile] gets bytes written so far, for progress. [isCancelled] stops between files.
     */
    fun write(
        out: OutputStream,
        manifest: BackupManifest,
        sources: List<Source>,
        onFile: (Long) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ) {
        val zip = ZipOutputStream(out)
        zip.setLevel(6)
        zip.putNextEntry(ZipEntry(MANIFEST))
        zip.write(manifest.toJson().toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        val rank = manifest.archiveOrder().mapIndexed { i, e -> e.key to i }.toMap()
        for (s in sources.sortedBy { rank[it.entry.key] ?: Int.MAX_VALUE }) {
            val base = CLONES + s.entry.key + "/"
            for (part in PARTS) {
                val root = s.parts[part] ?: continue
                walk(part, root, s.skipTop[part] ?: emptySet()) { f, rel ->
                    if (isCancelled()) throw InterruptedException("cancelled")
                    val e = ZipEntry("$base$part/$rel")
                    e.time = f.lastModified()
                    zip.putNextEntry(e)
                    if (!rel.endsWith("/")) {
                        try {
                            FileInputStream(f).use { input ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    zip.write(buf, 0, n)
                                    total += n
                                }
                            }
                        } catch (e: IOException) {
                            // A file that vanished or cannot be read (an app deleting its temp
                            // file mid-backup) is left empty rather than failing the backup.
                        }
                        onFile(total)
                    }
                    zip.closeEntry()
                }
            }
            for ((name, bytes) in s.blobs.toSortedMap()) {
                if (isCancelled()) throw InterruptedException("cancelled")
                zip.putNextEntry(ZipEntry("$base$PART_KEYS/$name"))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        zip.finish()
        zip.flush()
    }

    class BadArchive(message: String) : IOException(message)

    /** An entry name split into (cloneKey, part, relPath), or null when it is not one of ours. */
    data class EntryName(val cloneKey: String, val part: String, val relPath: String, val isDir: Boolean)

    /** Parses and validates an entry name; throws [BadArchive] for anything unsafe. */
    fun parseEntryName(name: String): EntryName {
        if (!name.startsWith(CLONES)) throw BadArchive("unexpected entry $name")
        if (name.contains('\\') || name.contains('\u0000') || name.length > 4096) throw BadArchive("bad entry name")
        val isDir = name.endsWith("/")
        val segs = name.removePrefix(CLONES).trimEnd('/').split('/')
        if (segs.size < 3) throw BadArchive("bad entry $name")
        for (s in segs) if (s.isEmpty() || s == "." || s == "..") throw BadArchive("unsafe entry $name")
        val key = segs[0]
        val pkg = key.substringBeforeLast('@', "")
        val slot = key.substringAfterLast('@', "").toIntOrNull()
        if (!isSafePackage(pkg) || slot == null || slot < 0) throw BadArchive("bad clone folder $key")
        val part = segs[1]
        if (part !in ALL_PARTS) throw BadArchive("unknown part $part")
        if (part == PART_KEYS && (isDir || segs.size != 3)) throw BadArchive("bad keys entry $name")
        return EntryName(key, part, segs.drop(2).joinToString("/"), isDir)
    }

    /** Reads only the manifest (the first entry). */
    fun readManifest(input: InputStream): BackupManifest {
        val zip = ZipInputStream(input)
        val first = zip.nextEntry ?: throw BadArchive("empty archive")
        if (first.name != MANIFEST) throw BadArchive("manifest is not the first entry")
        val bytes = zip.readBytesLimited(1 shl 20)
        return BackupManifest.parse(String(bytes, Charsets.UTF_8))
    }

    private fun InputStream.readBytesLimited(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > limit) throw BadArchive("manifest too large")
        }
        return out.toByteArray()
    }

    /**
     * 0.2.38: reads the archive copy by copy (copies are stored one after another, in manifest
     * order). [extractCopy] skips the entries of copies before the asked one, extracts its entries,
     * and stops at the first entry of a later copy (kept for the next call), so asking in archive
     * order reads the file once. A copy that lies behind the reader ([canReach] false) needs a new
     * Reader from the start of the file. Same checks as [extract] (names, links, folders).
     */
    class Reader(input: InputStream) : java.io.Closeable {
        private val zip = ZipInputStream(input)
        val manifest: BackupManifest
        private val index: Map<String, Int>
        private var pending: Pair<ZipEntry, EntryName>? = null
        /** Highest archive index of a copy whose entries were (at least partly) read. */
        private var consumedMax = -1
        private var lastIndex = -1
        private var broken = false

        init {
            val first = zip.nextEntry ?: throw BadArchive("empty archive")
            if (first.name != MANIFEST) throw BadArchive("manifest is not the first entry")
            manifest = BackupManifest.parse(String(zip.readBytesLimited(1 shl 20), Charsets.UTF_8))
            // 0.2.43: copies and the slots' Google services, in archive order
            index = manifest.archiveOrder().mapIndexed { i, e -> e.key to i }.toMap()
        }

        fun indexOf(key: String): Int = index[key] ?: throw BadArchive("copy not in the manifest: $key")

        /** True when none of [key]'s entries was read yet (they are all still ahead). */
        fun canReach(key: String): Boolean = !broken && indexOf(key) > consumedMax

        private fun nextEntry(): Pair<ZipEntry, EntryName>? {
            pending?.let { pending = null; return it }
            val e = zip.nextEntry ?: return null
            val n = parseEntryName(e.name)
            val i = index[n.cloneKey] ?: throw BadArchive("entry for a copy not in the manifest: ${n.cloneKey}")
            if (i < lastIndex) throw BadArchive("copies out of order in the archive")
            lastIndex = i
            return e to n
        }

        /**
         * Extracts copy [key]: files under [target] (part -> folder, null skips the part), blobs
         * (keys/accounts) to [onBlob]. [onBytes] gets this copy's bytes written so far.
         * [isCancelled] is checked between files and every 1 MB (InterruptedException); after an
         * exception the reader must not be used again.
         */
        fun extractCopy(
            key: String,
            target: (part: String) -> File?,
            onBytes: (Long) -> Unit = {},
            onBlob: (name: String, bytes: ByteArray) -> Unit = { _, _ -> },
            isCancelled: () -> Boolean = { false },
        ): Long {
            val my = indexOf(key)
            check(canReach(key)) { "copy $key is behind the reader" }
            broken = true // until this call returns normally
            val buf = ByteArray(64 * 1024)
            var total = 0L
            var files = 0L
            while (true) {
                if (isCancelled()) throw InterruptedException("cancelled")
                val (e, n) = nextEntry() ?: break
                val i = index[n.cloneKey]!!
                if (i > my) { pending = e to n; break }
                if (i > consumedMax) consumedMax = i
                if (i < my) continue
                if (n.part == PART_KEYS) {
                    val out = java.io.ByteArrayOutputStream()
                    while (true) {
                        val c = zip.read(buf)
                        if (c < 0) break
                        out.write(buf, 0, c)
                        if (out.size() > MAX_BLOB) throw BadArchive("keys entry too large")
                    }
                    onBlob(n.relPath, out.toByteArray())
                    continue
                }
                val root = target(n.part) ?: continue
                val dest = File(root, n.relPath)
                val rootPath = root.canonicalPath + File.separator
                if (!dest.canonicalPath.startsWith(rootPath)) throw BadArchive("entry escapes its folder: ${e.name}")
                if (n.isDir) {
                    if (!dest.isDirectory && !dest.mkdirs() && !dest.isDirectory) throw IOException("mkdir $dest")
                    continue
                }
                val parent = dest.parentFile!!
                if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException("mkdir $parent")
                if (isLink(dest)) throw BadArchive("refusing to write through a link: $dest")
                var sinceCheck = 0L
                FileOutputStream(dest).use { out ->
                    while (true) {
                        val c = zip.read(buf)
                        if (c < 0) break
                        out.write(buf, 0, c)
                        total += c
                        sinceCheck += c
                        if (sinceCheck >= (1 shl 20)) {
                            sinceCheck = 0
                            onBytes(total)
                            if (isCancelled()) throw InterruptedException("cancelled")
                        }
                    }
                }
                if (e.time > 0) dest.setLastModified(e.time)
                files++
                onBytes(total)
            }
            broken = false
            return files
        }

        override fun close() = zip.close()
    }

    /**
     * Extracts the archive. [target] maps (cloneKey, part) to the folder that part goes to, or
     * null to skip it. Existing files with the same name are overwritten; nothing else in the
     * target is touched or removed. Returns the manifest and the files written per clone.
     */
    fun extract(
        input: InputStream,
        target: (cloneKey: String, part: String) -> File?,
        onBytes: (Long) -> Unit = {},
        onBlob: (cloneKey: String, name: String, bytes: ByteArray) -> Unit = { _, _, _ -> },
    ): Pair<BackupManifest, Map<String, Long>> {
        val zip = ZipInputStream(input)
        val first = zip.nextEntry ?: throw BadArchive("empty archive")
        if (first.name != MANIFEST) throw BadArchive("manifest is not the first entry")
        val manifest = BackupManifest.parse(String(zip.readBytesLimited(1 shl 20), Charsets.UTF_8))
        val known = manifest.archiveOrder().mapTo(HashSet()) { it.key }
        val written = HashMap<String, Long>()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val e = zip.nextEntry ?: break
            val n = parseEntryName(e.name)
            if (n.cloneKey !in known) throw BadArchive("entry for a copy not in the manifest: ${n.cloneKey}")
            if (n.part == PART_KEYS) {
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val c = zip.read(buf)
                    if (c < 0) break
                    out.write(buf, 0, c)
                    if (out.size() > MAX_BLOB) throw BadArchive("keys entry too large")
                }
                onBlob(n.cloneKey, n.relPath, out.toByteArray())
                continue
            }
            val root = target(n.cloneKey, n.part) ?: continue
            val dest = File(root, n.relPath)
            val rootPath = root.canonicalPath + File.separator
            if (!dest.canonicalPath.startsWith(rootPath)) throw BadArchive("entry escapes its folder: ${e.name}")
            if (n.isDir) {
                if (!dest.isDirectory && !dest.mkdirs() && !dest.isDirectory) throw IOException("mkdir $dest")
                continue
            }
            val parent = dest.parentFile!!
            if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException("mkdir $parent")
            if (isLink(dest)) throw BadArchive("refusing to write through a link: $dest")
            FileOutputStream(dest).use { out ->
                while (true) {
                    val c = zip.read(buf)
                    if (c < 0) break
                    out.write(buf, 0, c)
                    total += c
                }
            }
            if (e.time > 0) dest.setLastModified(e.time)
            written[n.cloneKey] = (written[n.cloneKey] ?: 0) + 1
            onBytes(total)
        }
        return manifest to written
    }
}
