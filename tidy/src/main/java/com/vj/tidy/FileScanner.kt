package com.vj.tidy

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** Any file on shared storage (not just photos/videos). Needs "All files access". */
data class FileItem(
    val path: String,     // absolute
    val name: String,
    val size: Long,
    val modified: Long,   // ms
    val hidden: Boolean = false, // inside a hidden folder (app internals) — mapped, never offered for cleanup
) {
    val file get() = File(path)
    val ext get() = name.substringAfterLast('.', "").lowercase()
    /** Folder relative to internal storage, e.g. "Download/" */
    val folder get() = path.removePrefix(FileScanner.root.path).trimStart('/').substringBeforeLast('/', "") + "/"
    val isMedia get() = ext in IMAGE_EXT || ext in VIDEO_EXT

    companion object {
        val IMAGE_EXT = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "dng")
        val VIDEO_EXT = setOf("mp4", "mkv", "mov", "3gp", "webm", "avi", "m4v")
        val AUDIO_EXT = setOf("mp3", "m4a", "aac", "opus", "ogg", "wav", "flac", "amr")
        val APK_EXT = setOf("apk", "apks", "xapk", "apkm")
        val ARCHIVE_EXT = setOf("zip", "rar", "7z", "tar", "gz")
        val DOC_EXT = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv")
    }
}

/** One folder in the storage map. Sizes include everything inside, sub-folders too. */
class DirNode(val path: String, val name: String, val hidden: Boolean) {
    var size = 0L
    var fileCount = 0
    /** Android won't let any app look inside (Android/data, Android/obb) — counted under Apps instead. */
    var locked = false
    var anyLocked = false
    val dirs = ArrayList<DirNode>()
    val files = ArrayList<FileItem>()

    fun sort() {
        dirs.sortByDescending { it.size }
        files.sortByDescending { it.size }
        dirs.forEach { it.sort() }
    }

    fun allFiles(): Sequence<FileItem> = sequence {
        yieldAll(files)
        dirs.forEach { yieldAll(it.allFiles()) }
    }
}

/** Identical files (same content). [keep] is the copy left alone: the oldest one. */
data class FileGroup(val items: List<FileItem>, val keep: String)

enum class FileCategory(val emoji: String, val title: String, val help: String, val preselect: Boolean) {
    APKS("📦", "Old app installers (APK)",
        "Install files left behind after installing apps. Safe to remove; the apps stay installed.", true),
    DOWNLOADS("📥", "Old downloads",
        "Files in Download older than 30 days, biggest first. Nothing is selected — pick what you don't need.", false),
    BIG_FILES("🗂", "Big files",
        "Anything over 100 MB, biggest first (any type). Nothing is selected.", false),
    DUP_FILES("🔁", "Duplicate files",
        "Exact copies with identical content (documents, music, zips…). The oldest copy is kept (✔); the extra copies are selected.", true),
    WHATSAPP("🎙", "WhatsApp voice notes, audio & docs",
        "Voice notes, audio and documents received in WhatsApp chats, biggest first. Nothing is selected.", false),
    EMPTY_FOLDERS("📁", "Empty folders",
        "Folders with no files inside. Safe to remove.", true),
}

data class FileScanResult(
    val tree: DirNode,
    val files: List<FileItem>,
    val dupGroups: List<FileGroup>,
    val emptyDirs: List<FileItem>,
    val bin: List<RecycleBin.Entry>,
) {
    fun items(cat: FileCategory): List<FileItem> = when (cat) {
        FileCategory.APKS -> files.filter { it.ext in FileItem.APK_EXT }.sortedByDescending { it.size }
        FileCategory.DOWNLOADS -> {
            val cutoff = System.currentTimeMillis() - 30L * 24 * 3600 * 1000
            files.filter { it.folder.startsWith("Download/", true) && it.modified < cutoff }.sortedByDescending { it.size }
        }
        FileCategory.BIG_FILES -> files.filter { it.size >= 100L * 1024 * 1024 }.sortedByDescending { it.size }
        FileCategory.DUP_FILES -> dupGroups.flatMap { it.items }
        FileCategory.WHATSAPP -> files.filter { f ->
            val p = f.folder.lowercase()
            p.contains("whatsapp") && (p.contains("voice notes") || p.contains("whatsapp audio") || p.contains("whatsapp documents"))
        }.sortedByDescending { it.size }
        FileCategory.EMPTY_FOLDERS -> emptyDirs
    }

    fun keepPaths(): Set<String> = dupGroups.map { it.keep }.toSet()

    fun savings(cat: FileCategory): Long = when (cat) {
        FileCategory.DUP_FILES -> dupGroups.sumOf { g -> g.items.filter { it.path != g.keep }.sumOf { it.size } }
        else -> items(cat).sumOf { it.size }
    }

    fun without(paths: Set<String>): FileScanResult = copy(
        files = files.filter { it.path !in paths },
        emptyDirs = emptyDirs.filter { it.path !in paths },
        dupGroups = dupGroups.mapNotNull { g ->
            val left = g.items.filter { it.path !in paths }
            when {
                left.size < 2 -> null
                left.any { it.path == g.keep } -> g.copy(items = left)
                else -> FileGroup(left, left.first().path)
            }
        },
    )
}

object FileScanner {
    val root: File get() = Environment.getExternalStorageDirectory()

    @Volatile var busy = false

    fun allowed(): Boolean = Environment.isExternalStorageManager()

    /** Top-level folders Android/apps expect to exist — never offered as "empty". */
    private val PROTECTED_DIRS = setOf(
        "Alarms", "Android", "Audiobooks", "DCIM", "Documents", "Download", "Movies", "Music",
        "Notifications", "Pictures", "Podcasts", "Recordings", "Ringtones",
    )

    suspend fun scan(c: Context, progress: (String, Float) -> Unit): FileScanResult = withContext(Dispatchers.IO) {
        busy = true
        try {
            RecycleBin.purgeOld()
            progress("Listing files…", 0f)
            val files = ArrayList<FileItem>()
            val empty = ArrayList<FileItem>()
            var seen = 0
            val tree = walk(root, 0, false, files, empty) {
                if (++seen % 500 == 0) progress("Mapping files… ${"%,d".format(seen)}", 0.05f)
            }
            tree.sort()

            progress("Checking for duplicate files…", 0.4f)
            val groups = duplicates(files) { f -> progress("Checking for duplicate files…", 0.4f + 0.6f * f) }
            progress("Done", 1f)
            FileScanResult(tree, files, groups, empty, RecycleBin.list())
        } finally {
            busy = false
        }
    }

    /**
     * Maps one folder (and everything under it). Visible files also go to [out] for the cleanup lists;
     * files in hidden folders are only mapped. Empty, visible folders go to [empty].
     */
    private suspend fun walk(
        dir: File, depth: Int, hidden: Boolean,
        out: MutableList<FileItem>, empty: MutableList<FileItem>, tick: () -> Unit,
    ): DirNode {
        coroutineContext.ensureActive()
        val node = DirNode(dir.path, dir.name, hidden)
        // Android/data and Android/obb are locked by Android 11+ for every app
        val inAndroid = dir.parentFile?.path == File(root, "Android").path
        val kids = if (inAndroid && (dir.name == "data" || dir.name == "obb")) null else dir.listFiles()
        if (kids == null) {
            node.locked = true
            node.anyLocked = true
            return node
        }
        for (k in kids) {
            if (k.isDirectory) {
                val childHidden = hidden || k.name.startsWith(".")
                val sub = walk(k, depth + 1, childHidden, out, empty, tick)
                node.dirs += sub
                node.size += sub.size
                node.fileCount += sub.fileCount
                if (sub.anyLocked) node.anyLocked = true
                val removable = !childHidden && sub.fileCount == 0 && !sub.anyLocked &&
                    !(depth == 0 && (k.name in PROTECTED_DIRS)) &&
                    !k.path.startsWith(File(root, "Android").path) // never touch anything under Android/
                if (removable) {
                    // Only list the top-most empty folder, not each empty folder inside it
                    empty.removeAll { it.path.startsWith(k.path + "/") }
                    empty += FileItem(k.path, k.name + "/", 0L, k.lastModified())
                }
            } else {
                val fileHidden = hidden || k.name.startsWith(".")
                val item = FileItem(k.path, k.name, k.length(), k.lastModified(), fileHidden)
                node.files += item
                node.size += item.size
                node.fileCount++
                if (!fileHidden) out += item
                tick()
            }
        }
        return node
    }

    /**
     * Exact duplicates among non-photo/video files ≥ 100 KB (photos & videos are handled by the AI scan).
     * Same size → same quick hash (first/last 64 KB) → same full SHA-256.
     */
    private suspend fun duplicates(files: List<FileItem>, progress: (Float) -> Unit): List<FileGroup> {
        val candidates = files.filter { it.size >= 100 * 1024 && !it.isMedia }
            .groupBy { it.size }.values.filter { it.size > 1 }
        val total = candidates.sumOf { it.size }.coerceAtLeast(1)
        var done = 0
        val groups = ArrayList<FileGroup>()
        for (sameSize in candidates) {
            coroutineContext.ensureActive()
            val byQuick = sameSize.groupBy { runCatching { quickHash(it.file) }.getOrNull() }
                .filterKeys { it != null }.values.filter { it.size > 1 }
            for (q in byQuick) {
                val byFull = q.groupBy { runCatching { fullHash(it.file) }.getOrNull() }
                    .filterKeys { it != null }.values.filter { it.size > 1 }
                for (g in byFull) {
                    val sorted = g.sortedBy { it.modified }
                    groups += FileGroup(sorted, sorted.first().path)
                }
            }
            done += sameSize.size
            progress(done.toFloat() / total)
        }
        return groups.sortedByDescending { g -> g.items.first().size * (g.items.size - 1) }
    }

    private fun quickHash(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        RandomAccessFile(f, "r").use { raf ->
            val len = raf.length()
            var n = raf.read(buf)
            if (n > 0) md.update(buf, 0, n)
            if (len > buf.size * 2L) {
                raf.seek(len - buf.size)
                n = raf.read(buf)
                if (n > 0) md.update(buf, 0, n)
            }
        }
        return md.digest().toHex()
    }

    private fun fullHash(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        f.inputStream().use { s ->
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().toHex()
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    /** Tell the gallery/media index that files moved, so it doesn't show stale entries. */
    fun rescan(c: Context, paths: Collection<String>) {
        if (paths.isNotEmpty()) MediaScannerConnection.scanFile(c, paths.toTypedArray(), null, null)
    }
}

/**
 * Phone Tidy's own recycle bin for non-photo files (Android's trash only covers media).
 * Files are moved (not copied) into a hidden folder, restorable for 30 days, then deleted for good.
 */
object RecycleBin {
    data class Entry(val binPath: String, val original: String, val size: Long, val trashedAt: Long) {
        val name get() = original.substringAfterLast('/')
        val daysLeft get() = (30 - (System.currentTimeMillis() - trashedAt) / (24L * 3600 * 1000)).coerceAtLeast(0)
    }

    private val dir get() = File(FileScanner.root, ".PhoneTidyBin").apply {
        if (!exists()) { mkdirs(); File(this, ".nomedia").createNewFile() }
    }
    private val index get() = File(dir, "index.tsv")

    @Synchronized
    fun list(): List<Entry> = runCatching {
        index.readLines().mapNotNull { line ->
            val p = line.split('\t')
            if (p.size == 4 && File(p[0]).exists()) Entry(p[0], p[1], p[2].toLong(), p[3].toLong()) else null
        }
    }.getOrDefault(emptyList()).sortedByDescending { it.trashedAt }

    @Synchronized
    private fun write(entries: List<Entry>) {
        val tmp = File(dir, "index.tmp")
        tmp.writeText(entries.joinToString("") { "${it.binPath}\t${it.original}\t${it.size}\t${it.trashedAt}\n" })
        tmp.renameTo(index)
    }

    /** Moves files/empty folders into the bin. Returns the paths that were moved. */
    @Synchronized
    fun trash(c: Context, items: List<FileItem>): Set<String> {
        val now = System.currentTimeMillis()
        val entries = list().toMutableList()
        val moved = HashSet<String>()
        for (item in items) {
            val src = File(item.path)
            if (src.isDirectory) {
                // Empty folders: nothing to recover, just remove (only if still empty)
                if (src.walkBottomUp().all { f -> f.isDirectory && f.delete() }) moved += item.path
                continue
            }
            val dest = File(dir, "${now}_${moved.size}_${src.name}")
            if (src.renameTo(dest) || (runCatching { src.copyTo(dest); src.delete() }.getOrDefault(false))) {
                entries += Entry(dest.path, item.path, item.size, now)
                moved += item.path
            }
        }
        write(entries)
        FileScanner.rescan(c, moved)
        return moved
    }

    @Synchronized
    fun restore(c: Context, picked: List<Entry>): Int {
        val entries = list().toMutableList()
        var n = 0
        for (e in picked) {
            var target = File(e.original)
            target.parentFile?.mkdirs()
            if (target.exists()) target = File(target.parentFile, "restored_" + target.name)
            if (File(e.binPath).renameTo(target)) {
                entries.removeAll { it.binPath == e.binPath }
                FileScanner.rescan(c, listOf(target.path))
                n++
            }
        }
        write(entries)
        return n
    }

    @Synchronized
    fun deleteForever(picked: List<Entry>) {
        val entries = list().toMutableList()
        for (e in picked) {
            File(e.binPath).delete()
            entries.removeAll { it.binPath == e.binPath }
        }
        write(entries)
    }

    /** Files older than 30 days in the bin are deleted for good. */
    @Synchronized
    fun purgeOld() {
        runCatching { deleteForever(list().filter { it.daysLeft <= 0 }) }
    }
}
