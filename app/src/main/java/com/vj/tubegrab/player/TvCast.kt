package com.vj.tubegrab.player

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.common.images.WebImage
import com.vj.tubegrab.Engine
import com.vj.tubegrab.VideoItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Plays a video on a Chromecast / Google TV / "Chromecast built-in" TV on the same Wi-Fi.
 * The phone only finds the stream link; the TV streams it directly (no ads, phone can sleep).
 */
object TvCast {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var appCtx: Context? = null

    /** Status line per video id. */
    val status = mutableStateMapOf<String, String>()

    var showPicker by mutableStateOf(false)
    var deviceName by mutableStateOf<String?>(null)
        private set
    var nowOnTv by mutableStateOf<VideoItem?>(null)
        private set
    private var pending: VideoItem? = null

    fun context(c: Context): CastContext? = try {
        @Suppress("DEPRECATION")
        CastContext.getSharedInstance(c.applicationContext)
    } catch (_: Throwable) {
        null   // no Google Play services on this phone
    }

    /** Call once on app start (main thread). */
    fun init(c: Context) {
        appCtx = c.applicationContext
        val cc = context(c) ?: return
        cc.sessionManager.addSessionManagerListener(listener, CastSession::class.java)
        cc.sessionManager.currentCastSession?.let { deviceName = it.castDevice?.friendlyName }
    }

    private fun session(c: Context): CastSession? =
        context(c)?.sessionManager?.currentCastSession?.takeIf { it.isConnected }

    fun connected(c: Context) = session(c) != null

    /** Play [item] on the TV; opens the device picker first if no TV is connected. */
    fun play(c: Context, item: VideoItem) {
        if (context(c) == null) {
            status[item.id] = "TV: needs Google Play services"
            return
        }
        val s = session(c)
        if (s == null) {
            pending = item
            showPicker = true
        } else {
            load(c.applicationContext, s, item)
        }
    }

    fun togglePause(c: Context) {
        session(c)?.remoteMediaClient?.togglePlayback()
    }

    fun disconnect(c: Context) {
        context(c)?.sessionManager?.endCurrentSession(true)
        nowOnTv = null
    }

    fun cancelPicker() {
        showPicker = false
        pending = null
    }

    private fun load(app: Context, s: CastSession, item: VideoItem) {
        job?.cancel()
        status[item.id] = "Getting video for TV…"
        job = scope.launch {
            try {
                val stream = Engine.castStream(app, item)
                val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                    putString(MediaMetadata.KEY_TITLE, item.title)
                    if (item.channel.isNotBlank()) putString(MediaMetadata.KEY_SUBTITLE, item.channel)
                    if (item.thumbnail.isNotBlank()) addImage(WebImage(Uri.parse(item.thumbnail)))
                }
                val info = MediaInfo.Builder(stream.url)
                    .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                    .setContentType(stream.contentType)
                    .setMetadata(meta)
                    .build()
                val client = s.remoteMediaClient ?: error("TV isn't ready, try again")
                client.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build())
                // Don't play on the phone at the same time
                if (Playback.current != null) Playback.player(app).pause()
                nowOnTv = item
                status[item.id] = "Playing on ${s.castDevice?.friendlyName ?: "TV"} ✓ (${stream.label})"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                status[item.id] = "TV: " + Engine.cleanError(e)
            }
        }
    }

    private val listener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) {
            deviceName = session.castDevice?.friendlyName
            val item = pending ?: return
            pending = null
            appCtx?.let { load(it, session, item) }
        }
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            deviceName = session.castDevice?.friendlyName
        }
        override fun onSessionEnded(session: CastSession, error: Int) {
            deviceName = null
            nowOnTv = null
        }
        override fun onSessionStartFailed(session: CastSession, error: Int) {
            pending?.let { status[it.id] = "TV: couldn't connect (code $error)" }
            pending = null
        }
        override fun onSessionStarting(session: CastSession) {}
        override fun onSessionEnding(session: CastSession) {}
        override fun onSessionResuming(session: CastSession, sessionId: String) {}
        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
        override fun onSessionSuspended(session: CastSession, reason: Int) {}
    }
}
