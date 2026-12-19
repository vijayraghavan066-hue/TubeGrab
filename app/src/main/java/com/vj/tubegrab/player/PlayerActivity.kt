package com.vj.tubegrab.player

import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color as AColor
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material3.Switch
import com.vj.tubegrab.VideoItem
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.material3.Slider
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.media3.common.C
import androidx.media3.common.Player
import com.vj.tubegrab.formatDuration
import kotlinx.coroutines.delay
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.google.common.util.concurrent.ListenableFuture
import com.vj.tubegrab.formatViews
import com.vj.tubegrab.ui.TubeGrabTheme

/** Full-screen in-app player: no ads, background play, picture-in-picture. */
@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    private var controller: ListenableFuture<MediaController>? = null
    private var inPip by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = close()
        })
        setContent { TubeGrabTheme { PlayerScreen(); TvPicker() } }
    }

    override fun onStart() {
        super.onStart()
        // Binding to the service creates the media session (notification + lock-screen controls)
        controller = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java)))
            .buildAsync()
    }

    override fun onStop() {
        Playback.savePosition(this)
        controller?.let { MediaController.releaseFuture(it) }
        controller = null
        super.onStop()
    }

    /** Back: audio keeps playing (controls stay in the notification); video stops. */
    private fun close() {
        val p = Playback.player(this)
        if (!(Playback.audioOnly && p.playWhenReady)) Playback.stop(this)
        setFullscreen(false)
        finish()
    }

    private fun pipSupported() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    /** Home button / switching apps while a video plays: shrink to a floating window. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val p = Playback.player(this)
        if (pipSupported() && !Playback.audioOnly && p.isPlaying) {
            try {
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()
                )
            } catch (_: Exception) { /* PiP turned off for this app in settings */ }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        // Floating window closed with ✕ (activity is no longer visible): stop like YouTube does
        if (!isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            Playback.player(this).pause()
        }
    }

    private fun setFullscreen(on: Boolean) {
        requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    private fun hideSystemBars(hide: Boolean) {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (hide) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    @Composable
    private fun PlayerScreen() {
        val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        val full = landscape || inPip
        val hideBars = landscape && !inPip
        SideEffect { hideSystemBars(hideBars) }
        val item = Playback.current

        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (full) {
                VideoArea(Modifier.fillMaxSize())
            } else {
                Column(Modifier.fillMaxSize().systemBarsPadding()) {
                    Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { close() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                        }
                        Text(
                            "TubeGrab player", color = Color.White,
                            style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { Playback.current?.let { TvCast.play(this@PlayerActivity, it) } }) {
                            Text("📺 TV", color = Color.White)
                        }
                        QualityButton()
                    }
                    VideoArea(Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                    Controls()
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)
                    ) {
                        Text(
                            item?.title ?: "", color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 3, overflow = TextOverflow.Ellipsis,
                        )
                        val meta = listOfNotNull(
                            item?.channel?.takeIf { it.isNotBlank() },
                            item?.views?.let { formatViews(it) }?.takeIf { it.isNotBlank() },
                        ).joinToString(" • ")
                        if (meta.isNotEmpty()) {
                            Text(meta, color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.height(16.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = {
                                Playback.changeQuality(this@PlayerActivity, if (Playback.audioOnly) 720 else 0)
                            }) { Text(if (Playback.audioOnly) "Show video" else "Audio only") }
                            OutlinedButton(onClick = { setFullscreen(true) }, enabled = !Playback.audioOnly) {
                                Text("Full screen", color = Color.White)
                            }
                        }
                        val tvItem = TvCast.nowOnTv
                        if (tvItem != null) {
                            Spacer(Modifier.height(12.dp))
                            Text(
                                "📺 On ${TvCast.deviceName ?: "TV"}: ${tvItem.title}",
                                color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 2,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilledTonalButton(onClick = { TvCast.togglePause(this@PlayerActivity) }) { Text("Pause / Play on TV") }
                                OutlinedButton(onClick = { TvCast.disconnect(this@PlayerActivity) }) { Text("Stop TV", color = Color.White) }
                            }
                        }
                        item?.let { TvCast.status[it.id] }?.let { st ->
                            Text(st, color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall)
                        }
                        UpNextSection()
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Keeps playing when you leave the app or lock the screen — use the notification to pause. " +
                                "Videos shrink to a floating window when you press Home." +
                                if (Playback.audioOnly) " Back keeps the audio playing." else "",
                            color = Color.White.copy(alpha = 0.6f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun VideoArea(modifier: Modifier) {
        val item = Playback.current
        Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
            if (Playback.audioOnly && item != null) {
                AsyncImage(
                    model = item.thumbnail, contentDescription = null,
                    contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize(),
                )
            }
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        player = Playback.player(ctx)
                        setShutterBackgroundColor(AColor.TRANSPARENT)
                        setBackgroundColor(AColor.TRANSPARENT)
                        setShowNextButton(false)
                        setShowPreviousButton(false)
                        keepScreenOn = true
                        setFullscreenButtonClickListener { on -> setFullscreen(on) }
                    }
                },
                update = { view ->
                    view.useController = !inPip
                    if (Playback.audioOnly) view.controllerShowTimeoutMs = 0 else view.controllerShowTimeoutMs = 3000
                    if (Playback.audioOnly) view.showController()
                },
            )
            if (Playback.loading && !inPip) {
                CircularProgressIndicator(color = Color.White)
            }
            val err = Playback.error
            if (err != null && !inPip) {
                Column(
                    Modifier.background(Color.Black.copy(alpha = 0.8f)).padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(err, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { Playback.retry(this@PlayerActivity) }) { Text("Retry") }
                }
            }
            val next = Playback.nextItem
            if (Playback.countdown >= 0 && next != null && !inPip) {
                Column(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.8f)).padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text("Up next in ${Playback.countdown}", color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        next.title, color = Color.White, style = MaterialTheme.typography.titleSmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { Playback.cancelCountdown() }) { Text("Cancel", color = Color.White) }
                        FilledTonalButton(onClick = { Playback.playNext(this@PlayerActivity) }) { Text("Play now") }
                    }
                }
            }
        }
    }

    /** Autoplay switch + the list of similar videos that play next, like YouTube. */
    @Composable
    private fun UpNextSection() {
        val cur = Playback.current ?: return
        Spacer(Modifier.height(20.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Up next", color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Text("Autoplay", color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.width(8.dp))
            Switch(checked = Playback.autoplay, onCheckedChange = { Playback.setAutoplay(this@PlayerActivity, it) })
        }
        val list = Playback.upNext.filter { it.id != cur.id }
        val next = Playback.nextItem
        when {
            list.isEmpty() && Playback.upNextLoading -> Text(
                "Finding similar videos…", color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall,
            )
            list.isEmpty() -> Text(
                "No similar videos found.", color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall,
            )
        }
        list.forEach { v -> UpNextRow(v, isNext = v.id == next?.id) }
    }

    @Composable
    private fun UpNextRow(v: VideoItem, isNext: Boolean) {
        Row(
            Modifier.fillMaxWidth()
                .clickable { Playback.playFromUpNext(this@PlayerActivity, v) }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                AsyncImage(
                    model = v.thumbnail, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.width(120.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)),
                )
                val d = formatDuration(v.durationSec)
                if (d.isNotEmpty()) {
                    Text(
                        d, color = Color.White, style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                            .background(Color.Black.copy(alpha = 0.75f)).padding(horizontal = 3.dp),
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                if (isNext && Playback.autoplay) {
                    Text("Plays next", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                }
                Text(v.title, color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (v.channel.isNotBlank()) {
                    Text(v.channel, color = Color.White.copy(alpha = 0.6f), style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
            }
        }
    }

    /** Always-visible controls under the video: seek bar, -10s, play/pause, +10s. */
    @Composable
    private fun Controls() {
        val p = remember { Playback.player(this) }
        var playing by remember { mutableStateOf(p.playWhenReady) }
        var pos by remember { mutableLongStateOf(0L) }
        var dur by remember { mutableLongStateOf(0L) }
        var dragging by remember { mutableStateOf<Float?>(null) }
        DisposableEffect(p) {
            val l = object : Player.Listener {
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { playing = playWhenReady }
            }
            p.addListener(l)
            onDispose { p.removeListener(l) }
        }
        LaunchedEffect(p) {
            while (true) {
                pos = p.currentPosition.coerceAtLeast(0L)
                dur = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
                delay(500)
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Slider(
                value = dragging ?: if (dur > 0) pos.toFloat() / dur else 0f,
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    dragging?.let { if (dur > 0) p.seekTo((it * dur).toLong()) }
                    dragging = null
                },
                enabled = dur > 0,
            )
            Row(Modifier.fillMaxWidth()) {
                val shown = dragging?.let { (it * dur).toLong() } ?: pos
                Text(formatDuration(shown / 1000).ifEmpty { "0:00" }, color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.weight(1f))
                Text(if (dur > 0) formatDuration(dur / 1000) else "", color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { Playback.playPrevious(this@PlayerActivity) }, enabled = Playback.hasPrevious) {
                    Text("⏮", color = if (Playback.hasPrevious) Color.White else Color.White.copy(alpha = 0.3f), style = MaterialTheme.typography.titleLarge)
                }
                TextButton(onClick = { p.seekTo((p.currentPosition - 10_000).coerceAtLeast(0)) }) {
                    Text("⏪ 10s", color = Color.White, style = MaterialTheme.typography.titleMedium)
                }
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(
                    onClick = { Playback.cancelCountdown(); if (playing) p.pause() else { if (p.playbackState == Player.STATE_ENDED) p.seekTo(0); p.play() } },
                    modifier = Modifier.size(width = 80.dp, height = 56.dp),
                ) { Text(if (playing) "❚❚" else "▶", style = MaterialTheme.typography.titleLarge) }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { p.seekTo(p.currentPosition + 10_000) }) {
                    Text("10s ⏩", color = Color.White, style = MaterialTheme.typography.titleMedium)
                }
                val hasNext = Playback.nextItem != null
                TextButton(onClick = { Playback.playNext(this@PlayerActivity) }, enabled = hasNext) {
                    Text("⏭", color = if (hasNext) Color.White else Color.White.copy(alpha = 0.3f), style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }

    @Composable
    private fun QualityButton() {
        var open by remember { mutableStateOf(false) }
        Box {
            TextButton(onClick = { open = true }) {
                Text(Playback.qualityLabel(Playback.quality), color = Color.White)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                Playback.qualities.forEach { q ->
                    DropdownMenuItem(
                        text = { Text(Playback.qualityLabel(q) + if (q == Playback.quality) "  ✓" else "") },
                        onClick = { open = false; Playback.changeQuality(this@PlayerActivity, q) },
                    )
                }
            }
        }
    }
}
