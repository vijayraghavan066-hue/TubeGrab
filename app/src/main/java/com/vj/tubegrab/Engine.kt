package com.vj.tubegrab

import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Thin wrapper around yt-dlp (via youtubedl-android) for search, info and downloads. */
object Engine {
    private const val TAG = "TubeGrab"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initLock = Mutex()
    @Volatile private var initialized = false

    private val _status = MutableStateFlow<EngineStatus>(EngineStatus.Starting)
    val status: StateFlow<EngineStatus> = _status.asStateFlow()

    fun warmUp(context: Context) {
        val app = context.applicationContext
        scope.launch {
            try {
                ensureReady(app)
                // Wi-Fi only: skip the automatic engine update on mobile data
                if (NetworkMonitor.downloadsAllowed()) update(app)
            } catch (e: Exception) {
                Log.e(TAG, "warm-up failed", e)
            }
        }
    }

    suspend fun ensureReady(context: Context) = withContext(Dispatchers.IO) {
        initLock.withLock {
            if (initialized) return@withLock
            try {
                val app = context.applicationContext
                YoutubeDL.getInstance().init(app)
                FFmpeg.getInstance().init(app)
                initialized = true
                _status.value = EngineStatus.Ready(version(app))
            } catch (e: Exception) {
                _status.value = EngineStatus.Error("Engine failed to start: ${e.message}")
                throw e
            }
        }
    }

    /** Pull the newest yt-dlp from GitHub (YouTube breaks old versions regularly). */
    suspend fun update(context: Context) = withContext(Dispatchers.IO) {
        ensureReady(context)
        val app = context.applicationContext
        if (!NetworkMonitor.downloadsAllowed()) {
            _status.value = EngineStatus.Error("Wi-Fi only is on: connect to Wi-Fi to update the engine")
            return@withContext
        }
        _status.value = EngineStatus.Updating
        try {
            YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE)
        } catch (e: Exception) {
            Log.w(TAG, "yt-dlp update failed (will use bundled version)", e)
        }
        _status.value = EngineStatus.Ready(version(app))
    }

    private fun version(app: Context): String? =
        try { YoutubeDL.getInstance().version(app) } catch (e: Exception) { null }

    /** Don't run yt-dlp while its own file is being replaced by an update. */
    private suspend fun awaitIdle(context: Context) {
        ensureReady(context)
        status.first { it !is EngineStatus.Updating }
    }

    /**
     * YouTube now scrambles its stream links with JavaScript puzzles; yt-dlp needs a real JS
     * engine to solve them, otherwise links come back missing or blocked (HTTP 403) and videos
     * won't stream. The APK carries QuickJS as libtgquickjs.so (built by the GitHub Action).
     */
    fun jsEngine(context: Context): File? =
        File(context.applicationInfo.nativeLibraryDir, "libtgquickjs.so").takeIf { it.canExecute() }

    /** Options every YouTube extraction needs: the JS engine + yt-dlp's solver script. */
    private fun YoutubeDLRequest.withJs(context: Context) = apply {
        jsEngine(context)?.let { addOption("--js-runtimes", "quickjs:${it.absolutePath}") }
        // The solver script ships inside yt-dlp; if a build lacks it, fetch it from yt-dlp's GitHub once
        addOption("--remote-components", "ejs:github")
        addOption("--cache-dir", File(context.cacheDir, "yt-dlp").absolutePath)
    }

    fun looksLikeUrl(text: String): Boolean {
        val t = text.trim()
        return t.startsWith("http://") || t.startsWith("https://") ||
            t.startsWith("youtu.be/") || t.startsWith("www.youtube.com/") || t.startsWith("youtube.com/") ||
            t.startsWith("m.youtube.com/")
    }

    /** Text search on YouTube, or info for a pasted link (video or playlist). */
    suspend fun search(context: Context, query: String, max: Int = 25): List<VideoItem> =
        withContext(Dispatchers.IO) {
            awaitIdle(context)
            val q = query.trim()
            val target = when {
                looksLikeUrl(q) -> if (q.startsWith("http")) q else "https://$q"
                else -> "ytsearch$max:$q"
            }
            val req = YoutubeDLRequest(target).apply {
                addOption("--flat-playlist")
                addOption("--dump-single-json")
                addOption("--no-warnings")
            }
            val out = YoutubeDL.getInstance().execute(req).out
            parse(out)
        }

    private fun parse(json: String): List<VideoItem> {
        val root = JSONObject(json.trim())
        val entries = root.optJSONArray("entries")
        return if (entries != null) {
            (0 until entries.length()).mapNotNull { entries.optJSONObject(it)?.toItem() }
        } else {
            listOfNotNull(root.toItem())
        }
    }

    private fun JSONObject.str(key: String): String =
        if (has(key) && !isNull(key)) optString(key) else ""

    private fun JSONObject.num(key: String): Double =
        if (has(key) && !isNull(key)) optDouble(key, -1.0) else -1.0

    private fun JSONObject.toItem(): VideoItem? {
        val id = str("id").ifBlank { return null }
        val isYouTube = str("ie_key").startsWith("Youtube", ignoreCase = true) ||
            str("extractor_key").startsWith("Youtube", ignoreCase = true) ||
            str("url").contains("youtu") || str("webpage_url").contains("youtu")
        // Skip channels/playlists that sometimes show up in search results
        if (isYouTube && id.length != 11) return null

        val url = str("webpage_url").ifBlank {
            if (isYouTube) "https://www.youtube.com/watch?v=$id" else str("url")
        }
        val thumbFromList = optJSONArray("thumbnails")?.let { arr ->
            if (arr.length() > 0) arr.optJSONObject(arr.length() - 1)?.str("url") else null
        }.orEmpty()
        val thumb = if (isYouTube) "https://i.ytimg.com/vi/$id/mqdefault.jpg"
        else str("thumbnail").ifBlank { thumbFromList }

        return VideoItem(
            id = id,
            title = str("title").ifBlank { "(untitled)" },
            channel = str("channel").ifBlank { str("uploader") },
            durationSec = num("duration").toLong(),
            views = num("view_count").toLong(),
            url = url,
            thumbnail = thumb,
        )
    }

    /** Search-as-you-type suggestions (same source YouTube's own search box uses). */
    suspend fun suggestions(query: String): List<String> = withContext(Dispatchers.IO) {
        if (query.isBlank() || looksLikeUrl(query)) return@withContext emptyList()
        try {
            val q = URLEncoder.encode(query, "UTF-8")
            val conn = URL(
                "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&ie=utf-8&oe=utf-8&q=$q"
            ).openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()
            val arr = JSONArray(body).getJSONArray(1)
            (0 until arr.length()).map { arr.getString(it) }.take(8)
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ------------------------------------------------------------ Other sites

    private fun httpGet(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 12000
        conn.setRequestProperty("User-Agent", "TubeGrab/1.1 (Android)")
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** Some Archive fields come back as either a string or an array of strings. */
    private fun JSONObject.strOrFirst(key: String): String {
        if (!has(key) || isNull(key)) return ""
        val v = opt(key)
        return if (v is JSONArray) (if (v.length() > 0) v.optString(0) else "") else v.toString()
    }

    /** "1:23:45", "23:45" or "85 minutes" -> seconds; -1 if unknown. */
    private fun parseRuntime(raw: String): Long {
        val t = raw.trim()
        if (t.isEmpty()) return -1
        if (t.contains(":")) {
            val parts = t.split(":").mapNotNull { it.trim().toDoubleOrNull() }
            if (parts.isEmpty()) return -1
            return parts.fold(0.0) { acc, p -> acc * 60 + p }.toLong()
        }
        val n = Regex("(\\d+(?:\\.\\d+)?)").find(t)?.value?.toDoubleOrNull() ?: return -1
        return when {
            t.contains("min", ignoreCase = true) -> (n * 60).toLong()
            t.contains("h", ignoreCase = true) -> (n * 3600).toLong()
            else -> n.toLong()
        }
    }

    private fun searchArchive(query: String, rows: Int = 20): List<VideoItem> {
        val q = URLEncoder.encode("($query) AND mediatype:(movies)", "UTF-8")
        val fields = listOf("identifier", "title", "creator", "downloads", "runtime")
            .joinToString("") { "&fl%5B%5D=$it" }
        val body = httpGet("https://archive.org/advancedsearch.php?q=$q$fields&rows=$rows&page=1&output=json")
        val docs = JSONObject(body).getJSONObject("response").getJSONArray("docs")
        return (0 until docs.length()).mapNotNull { i ->
            val d = docs.optJSONObject(i) ?: return@mapNotNull null
            val id = d.strOrFirst("identifier").ifBlank { return@mapNotNull null }
            VideoItem(
                id = "ia_$id",
                title = d.strOrFirst("title").ifBlank { id },
                channel = d.strOrFirst("creator"),
                durationSec = parseRuntime(d.strOrFirst("runtime")),
                views = d.optLong("downloads", -1),
                url = "https://archive.org/details/$id",
                thumbnail = "https://archive.org/services/img/$id",
                source = SOURCE_ARCHIVE,
            )
        }
    }

    private fun searchDailymotion(query: String, limit: Int = 20): List<VideoItem> {
        val q = URLEncoder.encode(query, "UTF-8")
        val body = httpGet(
            "https://api.dailymotion.com/videos?search=$q&limit=$limit" +
                "&fields=id,title,owner.screenname,duration,views_total,thumbnail_360_url,url"
        )
        val list = JSONObject(body).getJSONArray("list")
        return (0 until list.length()).mapNotNull { i ->
            val v = list.optJSONObject(i) ?: return@mapNotNull null
            val id = v.str("id").ifBlank { return@mapNotNull null }
            VideoItem(
                id = "dm_$id",
                title = v.str("title").ifBlank { "(untitled)" },
                channel = v.str("owner.screenname"),
                durationSec = v.num("duration").toLong(),
                views = v.num("views_total").toLong(),
                url = v.str("url").ifBlank { "https://www.dailymotion.com/video/$id" },
                thumbnail = v.str("thumbnail_360_url"),
                source = SOURCE_DAILYMOTION,
            )
        }
    }

    /**
     * Searches Internet Archive + Dailymotion at the same time and mixes the results.
     * If one site fails the other's results still show; only throws if both fail.
     */
    suspend fun searchOtherSites(query: String): List<VideoItem> = coroutineScope {
        val q = query.trim()
        val ia = async(Dispatchers.IO) { runCatching { searchArchive(q) } }
        val dm = async(Dispatchers.IO) { runCatching { searchDailymotion(q) } }
        val a = ia.await()
        val d = dm.await()
        if (a.isFailure && d.isFailure) {
            throw a.exceptionOrNull() ?: d.exceptionOrNull() ?: IllegalStateException("Search failed")
        }
        val la = a.getOrDefault(emptyList())
        val ld = d.getOrDefault(emptyList())
        // interleave so both sources show near the top
        buildList {
            for (i in 0 until maxOf(la.size, ld.size)) {
                la.getOrNull(i)?.let { add(it) }
                ld.getOrNull(i)?.let { add(it) }
            }
        }
    }

    // ------------------------------------------------------------ Downloads

    private fun workDir(context: Context, key: String) = File(context.cacheDir, "dl/$key")

    /**
     * Download [item] in [format] into a private temp folder and return the finished file.
     * [onProgress] gets (percent 0..100 or -1, raw yt-dlp output line).
     */
    suspend fun download(
        context: Context,
        item: VideoItem,
        format: DlFormat,
        key: String,
        onProgress: (Float, String) -> Unit,
    ): DownloadResult = withContext(Dispatchers.IO) {
        awaitIdle(context)
        // Not wiped first: after a Wi-Fi pause, yt-dlp continues from the partial file
        val dir = workDir(context, key).apply { mkdirs() }
        val partsDir = File(dir, "parts")

        val req = YoutubeDLRequest(item.url).withJs(context).apply {
            addOption("--no-playlist")
            // An Archive item can hold several files (parts, trailers); take the first one
            if (item.source != SOURCE_YOUTUBE) addOption("--playlist-items", "1")
            addOption("--no-mtime")
            addOption("--no-warnings")
            addOption("-o", "${dir.absolutePath}/%(title).120B.%(ext)s")
            when (format) {
                DlFormat.Mp3Split -> {
                    addOption("-f", "ba/b")
                    addOption("-x")
                    addOption("--audio-format", "mp3")
                    addOption("--audio-quality", "0")
                    addOption("--embed-metadata")
                    // Cut at the video's chapters (YouTube chapters or 0:00-style timestamps
                    // in the description) and save each part as its own MP3
                    addOption("--split-chapters")
                    addOption(
                        "--output",
                        "chapter:${partsDir.absolutePath}/%(section_number)02d - %(section_title).100B.%(ext)s"
                    )
                }
                DlFormat.Mp3 -> {
                    addOption("-f", "ba/b")
                    addOption("-x")
                    addOption("--audio-format", "mp3")
                    addOption("--audio-quality", "0")
                    addOption("--embed-metadata")
                }
                DlFormat.M4a -> {
                    addOption("-f", "ba[ext=m4a]/ba/b")
                    addOption("--embed-metadata")
                }
                is DlFormat.Video -> {
                    val h = format.height
                    // Prefer H.264 + AAC so it plays in every phone's gallery/player
                    addOption(
                        "-f",
                        "bv*[height<=$h][vcodec^=avc1]+ba[ext=m4a]/bv*[height<=$h]+ba/b[height<=$h]/b"
                    )
                    addOption("--merge-output-format", "mp4")
                }
            }
        }

        YoutubeDL.getInstance().execute(req, key) { progress, _, line ->
            onProgress(progress, line)
        }

        fun usable(f: File) = f.isFile && !f.name.endsWith(".part") && !f.name.endsWith(".ytdl") &&
            !f.name.endsWith(".temp") && f.length() > 0

        val parts = partsDir.listFiles()
            ?.filter { usable(it) && it.extension.equals("mp3", ignoreCase = true) }
            ?.sortedBy { it.name }
            .orEmpty()
        if (format == DlFormat.Mp3Split && parts.size > 1) {
            return@withContext DownloadResult(parts, split = true)
        }

        val single = dir.listFiles()
            ?.filter { usable(it) }
            ?.maxByOrNull { it.length() }
            ?: error("Download finished but no file was produced")
        DownloadResult(listOf(single), split = false)
    }

    fun cancel(key: String) {
        try { YoutubeDL.getInstance().destroyProcessById(key) } catch (_: Exception) {}
    }

    fun cleanup(context: Context, key: String) {
        scope.launch { workDir(context, key).deleteRecursively() }
    }

    /** Turn yt-dlp's noisy stderr into one readable line. */
    /**
     * Direct audio stream URL for an Echo to play (no download). Prefers AAC/M4A or MP3, the
     * formats Alexa can play. YouTube links are tied to the public IP that asked for them, so the
     * phone and the Echo must share an internet connection (same home Wi-Fi). IPv4 is forced
     * because Echo devices fetch over IPv4.
     */
    suspend fun streamUrl(context: Context, item: VideoItem): String = withContext(Dispatchers.IO) {
        awaitIdle(context)
        val req = YoutubeDLRequest(item.url).withJs(context).apply {
            addOption("-f", "140/bestaudio[ext=m4a]/bestaudio[acodec^=mp4a]/bestaudio[ext=mp3]/best[ext=mp4]")
            addOption("--get-url")
            addOption("--force-ipv4")
            addOption("--no-playlist")
            addOption("--no-warnings")
        }
        val out = YoutubeDL.getInstance().execute(req).out
        out.lines().map { it.trim() }.firstOrNull { it.startsWith("https://") }
            ?: error("No Echo-compatible audio stream found")
    }

    /**
     * Direct stream link(s) for playing [item] inside TubeGrab (no download, no ads).
     * [height] 0 = audio only. YouTube serves HD as separate video + audio streams, so this can
     * return two streams that the player merges. [safe] = fallback after a failed attempt: one
     * combined video+sound stream (YouTube: 360p), which works when the HD streams are blocked.
     */
    suspend fun playStreams(context: Context, item: VideoItem, height: Int, safe: Boolean = false): List<PlayStream> =
        withContext(Dispatchers.IO) {
            awaitIdle(context)
            val fmt = when {
                height <= 0 && safe -> "18/b[acodec!=none]"
                height <= 0 -> "ba[ext=m4a]/ba/b"
                safe -> "18/b[vcodec!=none][acodec!=none]/b"
                else -> "bv*[height<=$height][vcodec^=avc1]+ba[ext=m4a]/bv*[height<=$height]+ba/b[height<=$height]/b"
            }
            val out = try {
                runJson(context, item, fmt)
            } catch (e: Exception) {
                // Asked-for quality not offered: take whatever plays
                if (safe) throw e
                runJson(context, item, "b/bv*+ba")
            }
            val root = JSONObject(out)
            val picked = root.optJSONArray("requested_formats")
                ?.let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } }
                ?.takeIf { it.isNotEmpty() }
                ?: listOf(root)
            picked.mapNotNull { f ->
                val url = f.str("url").ifBlank { return@mapNotNull null }
                val headers = buildMap {
                    f.optJSONObject("http_headers")?.let { h ->
                        h.keys().forEach { k -> put(k, h.optString(k)) }
                    }
                }
                PlayStream(
                    url = url,
                    headers = headers,
                    hls = f.str("protocol").contains("m3u8"),
                    chunkSize = f.optJSONObject("downloader_options")?.optLong("http_chunk_size", 0L) ?: 0L,
                )
            }.ifEmpty { error("Couldn't find a playable stream") }
        }

    private fun runJson(context: Context, item: VideoItem, fmt: String): String {
        val req = YoutubeDLRequest(item.url).withJs(context).apply {
            addOption("-f", fmt)
            addOption("-j")
            addOption("--no-playlist")
            if (item.source != SOURCE_YOUTUBE) addOption("--playlist-items", "1")
            addOption("--no-warnings")
        }
        val out = YoutubeDL.getInstance().execute(req).out
        return out.lines().map { it.trim() }.firstOrNull { it.startsWith("{") }
            ?: error("Couldn't find a playable stream")
    }

    /**
     * "Up next" videos similar to [item], like YouTube's autoplay. For YouTube this is the video's
     * Mix (the radio playlist YouTube itself builds from it); if that's empty, a search on its title.
     */
    suspend fun related(context: Context, item: VideoItem, max: Int = 25): List<VideoItem> =
        withContext(Dispatchers.IO) {
            val found = if (item.source == SOURCE_YOUTUBE) {
                runCatching {
                    awaitIdle(context)
                    val req = YoutubeDLRequest("https://www.youtube.com/watch?v=${item.id}&list=RD${item.id}").apply {
                        addOption("--flat-playlist")
                        addOption("--dump-single-json")
                        addOption("--playlist-end", (max + 1).toString())
                        addOption("--no-warnings")
                    }
                    parse(YoutubeDL.getInstance().execute(req).out)
                }.getOrDefault(emptyList()).filter { it.id != item.id }
            } else emptyList()
            if (found.size >= 3) return@withContext found.take(max)
            // Fallback: search by the first words of the title
            val q = item.title.split(Regex("[\\s|\\-–:(\\[]+")).filter { it.length > 1 }.take(6).joinToString(" ")
            val more = runCatching {
                if (item.source == SOURCE_YOUTUBE) search(context, q, max) else searchOtherSites(q)
            }.getOrDefault(emptyList())
            (found + more).filter { it.id != item.id }.distinctBy { it.id }.take(max)
        }

    /** One link a Chromecast can play by itself (video + sound together). */
    data class CastStream(val url: String, val contentType: String, val label: String)

    /**
     * Stream for a Chromecast / Google TV. It needs video and sound in ONE stream: HLS (up to
     * 1080p) when YouTube offers it, otherwise the combined MP4 (YouTube: 360p). IPv4 is forced
     * because the link is tied to the address that asked for it and the TV uses IPv4.
     */
    suspend fun castStream(context: Context, item: VideoItem): CastStream = withContext(Dispatchers.IO) {
        awaitIdle(context)
        val req = YoutubeDLRequest(item.url).withJs(context).apply {
            addOption(
                "-f",
                "b[protocol^=m3u8][height<=1080][vcodec!=none][acodec!=none]/" +
                    "b[ext=mp4][vcodec!=none][acodec!=none]/b[vcodec!=none][acodec!=none]/b"
            )
            addOption("-j")
            addOption("--force-ipv4")
            addOption("--no-playlist")
            if (item.source != SOURCE_YOUTUBE) addOption("--playlist-items", "1")
            addOption("--no-warnings")
        }
        val out = YoutubeDL.getInstance().execute(req).out
        val line = out.lines().map { it.trim() }.firstOrNull { it.startsWith("{") }
            ?: error("No stream the TV can play")
        val f = JSONObject(line)
        val url = f.str("url").ifBlank { error("No stream the TV can play") }
        val hls = f.str("protocol").contains("m3u8")
        val h = f.num("height").toInt()
        val type = when {
            hls -> "application/x-mpegURL"
            f.str("ext") == "webm" -> "video/webm"
            else -> "video/mp4"
        }
        CastStream(url, type, if (h > 0) "${h}p" else "video")
    }

    fun cleanError(e: Throwable): String {
        val msg = e.message ?: e.javaClass.simpleName
        val lines = msg.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val line = lines.lastOrNull { it.contains("ERROR") } ?: lines.firstOrNull() ?: msg
        return line.substringAfter("ERROR:").trim().take(220)
    }
}
