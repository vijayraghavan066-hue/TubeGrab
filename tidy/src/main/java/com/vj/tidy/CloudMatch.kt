package com.vj.tidy

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** One file in a cloud account: only its name/folder, size and content fingerprint are kept. */
data class CloudFile(val md5: String, val size: Long, val path: String, val modified: Long)

/** Where else a phone file lives. */
data class CloudLoc(val provider: String, val email: String, val path: String) {
    val label get() = when (provider) {
        "google" -> "Google Drive"
        else -> provider
    }
}

data class CloudMatch(val file: FileItem, val locs: List<CloudLoc>)

/**
 * Per-account index of cloud files, saved in the app's private storage on this phone
 * (excluded from backups). Contains no file contents.
 */
object CloudIndex {
    private fun dir(c: Context) = File(c.noBackupFilesDir, "cloud").apply { mkdirs() }
    private fun file(c: Context, a: CloudAccount) = File(dir(c), "${a.id}.tsv")

    fun load(c: Context, a: CloudAccount): List<CloudFile> = runCatching {
        file(c, a).readLines().mapNotNull { line ->
            val p = line.split('\t')
            if (p.size == 4) CloudFile(p[0], p[1].toLong(), p[2], p[3].toLong()) else null
        }
    }.getOrDefault(emptyList())

    fun save(c: Context, a: CloudAccount, files: List<CloudFile>) {
        val tmp = File(dir(c), "${a.id}.tmp")
        tmp.bufferedWriter().use { w ->
            files.forEach { f -> w.write("${f.md5}\t${f.size}\t${f.path.replace('\t', ' ').replace('\n', ' ')}\t${f.modified}\n") }
        }
        tmp.renameTo(file(c, a))
    }

    fun delete(c: Context, a: CloudAccount) { file(c, a).delete() }
}

/** Google Drive, read-only: lists the files you own with their MD5 fingerprints. Never downloads contents. */
object DriveIndexer {
    private const val API = "https://www.googleapis.com/drive/v3/files"

    suspend fun index(c: Context, a: CloudAccount, progress: (String) -> Unit): List<CloudFile> = withContext(Dispatchers.IO) {
        NetLog.add(c, "Google Drive → www.googleapis.com (list files, ${a.email})")
        // 1. Folders, to show where each file is
        val folders = HashMap<String, Pair<String, String?>>() // id -> (name, parentId)
        var root = ""
        runCatching { root = get(c, a, "$API/root?fields=id").getString("id") }
        page(c, a, "mimeType='application/vnd.google-apps.folder' and trashed=false and 'me' in owners", "files(id,name,parents)") { o ->
            folders[o.getString("id")] = o.getString("name") to o.optJSONArray("parents")?.optString(0)
        }
        fun pathOf(parent: String?, depth: Int = 0): String {
            if (parent == null || parent == root || depth > 40) return ""
            val (name, up) = folders[parent] ?: return ""
            return pathOf(up, depth + 1) + name + "/"
        }

        // 2. Files with content (Google Docs/Sheets have no fingerprint and can't be on the phone as-is)
        val out = ArrayList<CloudFile>()
        page(
            c, a,
            "mimeType!='application/vnd.google-apps.folder' and trashed=false and 'me' in owners",
            "files(name,size,md5Checksum,parents,modifiedTime)"
        ) { o ->
            val md5 = o.optString("md5Checksum")
            val size = o.optString("size").toLongOrNull() ?: 0
            if (md5.isNotBlank() && size > 0) {
                val modified = runCatching { java.time.Instant.parse(o.optString("modifiedTime")).toEpochMilli() }.getOrDefault(0L)
                out += CloudFile(md5, size, pathOf(o.optJSONArray("parents")?.optString(0)) + o.optString("name"), modified)
                if (out.size % 1000 == 0) progress("${a.email}: ${"%,d".format(out.size)} files…")
            }
        }
        out
    }

    private suspend fun page(c: Context, a: CloudAccount, q: String, fields: String, each: (JSONObject) -> Unit) {
        var token: String? = null
        do {
            coroutineContext.ensureActive()
            val url = "$API?pageSize=1000&spaces=drive&q=${enc(q)}&fields=${enc("nextPageToken,$fields")}" +
                (token?.let { "&pageToken=${enc(it)}" } ?: "")
            val res = get(c, a, url)
            val arr = res.optJSONArray("files")
            if (arr != null) for (i in 0 until arr.length()) each(arr.getJSONObject(i))
            token = res.optString("nextPageToken").ifBlank { null }
        } while (token != null)
    }

    private fun get(c: Context, a: CloudAccount, url: String): JSONObject {
        val current = CloudAccounts.list.value.firstOrNull { it.id == a.id } ?: a
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("Authorization", "Bearer ${GoogleAuth.accessToken(c, current)}")
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
        conn.disconnect()
        if (code == 401) throw SignInExpired()
        if (code == 403 && text.contains("accessNotConfigured")) error("Turn on the Google Drive API in your Google Cloud project")
        if (code !in 200..299) error("Google Drive error $code")
        return JSONObject(text)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

/** Finds phone files whose exact content is already in a connected cloud account. All hashing happens on the phone. */
object CloudMatcher {
    /** Saved fingerprints of phone files (path, size, modified → md5) so re-checks are instant. */
    private fun cacheFile(c: Context) = File(File(c.noBackupFilesDir, "cloud").apply { mkdirs() }, "phone-md5.tsv")

    suspend fun match(
        c: Context,
        phone: List<FileItem>,
        accounts: List<CloudAccount>,
        progress: (String, Float) -> Unit,
    ): List<CloudMatch> = withContext(Dispatchers.IO) {
        // Everything in the clouds, by size → md5 → locations
        val bySize = HashMap<Long, HashMap<String, MutableList<CloudLoc>>>()
        for (a in accounts) {
            for (f in CloudIndex.load(c, a)) {
                bySize.getOrPut(f.size) { HashMap() }.getOrPut(f.md5) { ArrayList() } += CloudLoc(a.provider, a.email, f.path)
            }
        }
        // Only phone files with a same-size cloud file need a fingerprint
        val candidates = phone.filter { it.size > 0 && it.size in bySize }
        val cache = loadCache(c)
        val total = candidates.sumOf { it.size }.coerceAtLeast(1)
        var done = 0L
        val out = ArrayList<CloudMatch>()
        for (f in candidates) {
            coroutineContext.ensureActive()
            val key = "${f.path}\t${f.size}\t${f.modified}"
            val md5 = cache[key] ?: runCatching { md5(File(f.path)) }.getOrNull()?.also { cache[key] = it }
            done += f.size
            progress("Checking ${candidates.size} possible matches…", done.toFloat() / total)
            val locs = md5?.let { bySize[f.size]?.get(it) }
            if (!locs.isNullOrEmpty()) out += CloudMatch(f, locs)
        }
        saveCache(c, cache)
        out.sortedByDescending { it.file.size }
    }

    private fun md5(f: File): String {
        val md = MessageDigest.getInstance("MD5")
        val buf = ByteArray(256 * 1024)
        f.inputStream().use { s ->
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun loadCache(c: Context): HashMap<String, String> = HashMap<String, String>().apply {
        runCatching {
            cacheFile(c).forEachLine { line ->
                val i = line.lastIndexOf('\t')
                if (i > 0) put(line.substring(0, i), line.substring(i + 1))
            }
        }
    }

    private fun saveCache(c: Context, cache: Map<String, String>) {
        runCatching {
            cacheFile(c).bufferedWriter().use { w -> cache.forEach { (k, v) -> w.write("$k\t$v\n") } }
        }
    }
}
