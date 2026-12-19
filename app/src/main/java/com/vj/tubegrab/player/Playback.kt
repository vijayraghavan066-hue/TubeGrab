package com.vj.tubegrab.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.vj.tubegrab.Engine
import com.vj.tubegrab.PlayStream
import com.vj.tubegrab.VideoItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The one shared player. Lives in the app process so it keeps going when you leave the screen;
 * [PlaybackService] wraps it in a media session for the notification / lock-screen controls.
 */
@OptIn(UnstableApi::class)
object Playback {
    /** 0 = audio only. */
    val qualities = listOf(0, 360, 720, 1080)
    fun qualityLabel(q: Int) = if (q <= 0) "Audio only" else "${q}p"

    private const val PREFS = "player"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var player: ExoPlayer? = null
    private var loadJob: Job? = null
    /** Failed tries for the current video: 1 = fetched fresh links, 2 = fell back to the safe stream. */
    private var attempts = 0
    private var safeMode = false

    // ---- Autoplay: roll on to a similar video when one ends, like YouTube
    const val COUNTDOWN_SEC = 5
    var autoplay by mutableStateOf(true)
        private set
    /** Similar videos for the one playing (YouTube's Mix for it). */
    var upNext by mutableStateOf<List<VideoItem>>(emptyList())
        private set
    var upNextLoading by mutableStateOf(false)
        private set
    /** Seconds left before the next video starts; -1 = no countdown. */
    var countdown by mutableIntStateOf(-1)
        private set
    private var upNextFor: String? = null
    private var upNextJob: Job? = null
    private var countdownJob: Job? = null
    private var appContext: Context? = null
    /** Played this session, so autoplay doesn't loop back to them. */
    private val played = LinkedHashSet<String>()
    private val history = ArrayList<VideoItem>()

    /** The first up-next video not played yet. */
    val nextItem: VideoItem? get() = upNext.firstOrNull { it.id !in played }

    var current by mutableStateOf<VideoItem?>(null)
        private set
    var quality by mutableIntStateOf(720)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    val audioOnly: Boolean get() = quality <= 0

    fun player(context: Context): ExoPlayer {
        player?.let { return it }
        val app = context.applicationContext
        appContext = app
        val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        quality = sp.getInt("quality", 720)
        autoplay = sp.getBoolean("autoplay", true)
        val p = ExoPlayer.Builder(app)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)   // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_NETWORK)    // keep streaming with the screen off
            .build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    attempts = 0
                    error = null
                }
                if (state == Player.STATE_ENDED) {
                    current?.let { forgetPosition(app, it.id) }
                    if (autoplay) startCountdown(app)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) savePosition(app)
            }

            override fun onPlayerError(e: PlaybackException) {
                val item = current ?: return
                attempts++
                when (attempts) {
                    // Stream links expire after a few hours (e.g. paused overnight): fetch fresh ones
                    1 -> load(app, item, quality, startMs = p.currentPosition, autoPlay = true, keepAttempts = true)
                    // Still failing: YouTube may be blocking the HD streams; try the single combined stream
                    2 -> load(app, item, quality, startMs = p.currentPosition, autoPlay = true, keepAttempts = true, safe = true)
                    else -> error = "Couldn't play this video (${describe(e)})"
                }
            }
        })
        player = p
        return p
    }

    /** Open the full-screen player and start [item]. [height] null = last used quality. */
    fun open(context: Context, item: VideoItem, height: Int? = null) {
        val q = height ?: player(context).let { quality }
        if (current?.id != item.id || q != quality || player(context).playbackState == Player.STATE_IDLE) {
            current?.let { savePosition(context) }
            // Picked by hand: a fresh autoplay chain starts from this video
            if (current?.id != item.id && item.id !in upNext.map { it.id }) {
                played.clear()
                history.clear()
            }
            load(context.applicationContext, item, q, startMs = null, autoPlay = true)
        }
        context.startActivity(
            Intent(context, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** Same video, different quality (keeps the position). */
    fun changeQuality(context: Context, height: Int) {
        val item = current ?: return
        if (height == quality) return
        val p = player(context)
        load(context.applicationContext, item, height, startMs = p.currentPosition, autoPlay = p.playWhenReady)
    }

    fun retry(context: Context) {
        val item = current ?: return
        attempts = 0
        load(context.applicationContext, item, quality, startMs = player(context).currentPosition, autoPlay = true)
    }

    // ---- Up next / autoplay

    fun setAutoplay(context: Context, on: Boolean) {
        autoplay = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("autoplay", on).apply()
        if (!on) cancelCountdown()
    }

    /** Play the next similar video now (⏭, notification / headphone "next"). */
    fun playNext(context: Context) {
        cancelCountdown()
        val next = nextItem ?: return
        savePosition(context)
        load(context.applicationContext, next, quality, startMs = null, autoPlay = true)
    }

    /** Back to the video played before this one. */
    fun playPrevious(context: Context): Boolean {
        cancelCountdown()
        val cur = current ?: return false
        val i = history.indexOfFirst { it.id == cur.id }
        val prev = if (i > 0) history[i - 1] else return false
        savePosition(context)
        load(context.applicationContext, prev, quality, startMs = null, autoPlay = true)
        return true
    }

    val hasPrevious: Boolean get() = current?.let { c -> history.indexOfFirst { it.id == c.id } > 0 } == true

    /** Tap on a video in the Up next list. */
    fun playFromUpNext(context: Context, item: VideoItem) {
        cancelCountdown()
        savePosition(context)
        load(context.applicationContext, item, quality, startMs = null, autoPlay = true)
    }

    fun cancelCountdown() {
        countdownJob?.cancel()
        countdownJob = null
        countdown = -1
    }

    private fun startCountdown(app: Context) {
        cancelCountdown()
        countdownJob = scope.launch {
            // The list may still be loading when a short video ends
            while (nextItem == null && upNextLoading) delay(300)
            if (nextItem == null) return@launch
            for (s in COUNTDOWN_SEC downTo 1) {
                countdown = s
                delay(1000)
            }
            countdown = -1
            playNext(app)
        }
    }

    private fun loadUpNext(app: Context, item: VideoItem) {
        if (upNextFor == item.id) return
        // Keep rolling through the same list while it still has unplayed videos; refill when it runs low
        val remaining = upNext.count { it.id !in played && it.id != item.id }
        if (item.id in upNext.map { it.id } && remaining >= 3) {
            upNextFor = item.id
            return
        }
        upNextFor = item.id
        upNextJob?.cancel()
        upNextLoading = true
        upNextJob = scope.launch {
            try {
                val list = Engine.related(app, item)
                    .filter { it.id !in played }
                    // Skip live streams / very long uploads (> 3 h) for autoplay
                    .filter { it.durationSec < 3 * 3600L }
                if (current?.id == item.id) upNext = list
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            } finally {
                upNextLoading = false
            }
        }
    }

    /**
     * What the notification, lock screen and headphones control: the player plus ⏮ / ⏭ buttons
     * that move through the Up next list.
     */
    fun sessionPlayer(context: Context): Player = object : ForwardingPlayer(player(context)) {
        private val app = context.applicationContext
        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()
        override fun isCommandAvailable(command: Int): Boolean = when (command) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
            else -> super.isCommandAvailable(command)
        }
        override fun hasNextMediaItem() = nextItem != null
        override fun hasPreviousMediaItem() = hasPrevious
        override fun seekToNext() = playNext(app)
        override fun seekToNextMediaItem() = playNext(app)
        override fun seekToPrevious() {
            // Like YouTube: restart the video, or go back if we're at the very start
            if (currentPosition > 3000 || !playPrevious(app)) seekTo(0)
        }
        override fun seekToPreviousMediaItem() { playPrevious(app) }
    }

    fun stop(context: Context) {
        cancelCountdown()
        savePosition(context)
        loadJob?.cancel()
        loading = false
        player?.stop()
        player?.clearMediaItems()
        current = null
    }

    private fun load(
        app: Context, item: VideoItem, height: Int, startMs: Long?, autoPlay: Boolean,
        keepAttempts: Boolean = false, safe: Boolean = false,
    ) {
        val p = player(app)
        loadJob?.cancel()
        cancelCountdown()
        if (!keepAttempts) attempts = 0
        // A new video starts with the normal (HD) streams again
        safeMode = safe || (keepAttempts && safeMode && current?.id == item.id)
        current = item
        if (item.id !in played) {
            played.add(item.id)
            history.add(item)
        }
        loadUpNext(app, item)
        quality = height
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("quality", height).apply()
        error = null
        loading = true
        p.stop()
        loadJob = scope.launch {
            try {
                val streams = Engine.playStreams(app, item, height, safe = safeMode)
                val source = buildSource(item, streams)
                p.setMediaSource(source)
                val resume = startMs ?: savedPosition(app, item.id)
                if (resume > 0) p.seekTo(resume)
                p.prepare()
                p.playWhenReady = autoPlay
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                error = Engine.cleanError(e)
            } finally {
                loading = false
            }
        }
    }

    private fun buildSource(item: VideoItem, streams: List<PlayStream>): MediaSource {
        val meta = MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.channel)
            .setArtworkUri(item.thumbnail.takeIf { it.isNotBlank() }?.let(Uri::parse))
            .build()
        val sources = streams.mapIndexed { i, s ->
            val http = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(20_000)
            val ua = s.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
            if (ua != null) http.setUserAgent(ua)
            http.setDefaultRequestProperties(s.headers.filterKeys { !it.equals("User-Agent", true) })
            val factory: DataSource.Factory =
                if (s.chunkSize > 0 && !s.hls) ChunkedDataSource.Factory(http, s.chunkSize) else http
            val mi = MediaItem.Builder()
                .setUri(s.url)
                .setMediaId(item.id)
                .apply { if (i == 0) setMediaMetadata(meta) }
                .apply { if (s.hls) setMimeType(MimeTypes.APPLICATION_M3U8) }
                .build()
            if (s.hls) HlsMediaSource.Factory(factory).createMediaSource(mi)
            else ProgressiveMediaSource.Factory(factory).createMediaSource(mi)
        }
        return if (sources.size == 1) sources[0]
        else MergingMediaSource(/* adjustPeriodTimeOffsets = */ true, /* clipDurations = */ true, *sources.toTypedArray())
    }

    /** Short reason for a playback failure, e.g. "blocked by YouTube (HTTP 403)". */
    private fun describe(e: PlaybackException): String {
        var c: Throwable? = e
        while (c != null) {
            if (c is HttpDataSource.InvalidResponseCodeException) {
                return when (c.responseCode) {
                    403 -> "blocked by the site (HTTP 403). Tap Update engine in Downloads, then Retry"
                    else -> "HTTP ${c.responseCode}"
                }
            }
            c = c.cause
        }
        return e.errorCodeName
    }

    // ---- resume where you left off

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("$PREFS-resume", Context.MODE_PRIVATE)

    fun savePosition(context: Context) {
        val item = current ?: return
        val p = player ?: return
        if (p.playbackState == Player.STATE_IDLE || p.playbackState == Player.STATE_ENDED) return
        val pos = p.currentPosition
        val dur = p.duration
        // Only worth remembering for longer videos, and not right at the start or end
        if (dur == C.TIME_UNSET || dur < 5 * 60_000 || pos < 15_000 || pos > dur - 20_000) {
            forgetPosition(context, item.id)
        } else {
            prefs(context).edit().putLong(item.id, pos).apply()
        }
    }

    private fun savedPosition(c: Context, id: String) = prefs(c).getLong(id, 0L)

    private fun forgetPosition(c: Context, id: String) = prefs(c).edit().remove(id).apply()
}
