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
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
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
    private var autoRetried = false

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
        quality = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("quality", 720)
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
                    autoRetried = false
                    error = null
                }
                if (state == Player.STATE_ENDED) current?.let { forgetPosition(app, it.id) }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) savePosition(app)
            }

            override fun onPlayerError(e: PlaybackException) {
                val item = current ?: return
                // Stream links expire after a few hours (e.g. paused overnight): fetch a fresh one once
                if (!autoRetried) {
                    autoRetried = true
                    load(app, item, quality, startMs = p.currentPosition, autoPlay = true)
                } else {
                    error = "Couldn't play this video (${e.errorCodeName})"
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
        autoRetried = false
        load(context.applicationContext, item, quality, startMs = player(context).currentPosition, autoPlay = true)
    }

    fun stop(context: Context) {
        savePosition(context)
        loadJob?.cancel()
        loading = false
        player?.stop()
        player?.clearMediaItems()
        current = null
    }

    private fun load(app: Context, item: VideoItem, height: Int, startMs: Long?, autoPlay: Boolean) {
        val p = player(app)
        loadJob?.cancel()
        current = item
        quality = height
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("quality", height).apply()
        error = null
        loading = true
        p.stop()
        loadJob = scope.launch {
            try {
                val streams = Engine.playStreams(app, item, height)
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
