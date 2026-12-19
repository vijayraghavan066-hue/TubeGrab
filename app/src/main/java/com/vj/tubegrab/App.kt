package com.vj.tubegrab

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // yt-dlp hands YouTube's JS puzzles to QuickJS through temp files; give it a writable temp dir.
        // Must run before anything starts a process, so child processes inherit it.
        try { android.system.Os.setenv("TMPDIR", cacheDir.absolutePath, true) } catch (_: Exception) {}
        // Unpack yt-dlp + ffmpeg and refresh yt-dlp in the background on every launch.
        // YouTube changes often; a fresh yt-dlp keeps search and downloads working.
        AppSettings.init(this)
        NetworkMonitor.start(this)
        Engine.warmUp(this)
        com.vj.tubegrab.player.TvCast.init(this)
        // Temporary downloads: delete expired files now and once a day in the background
        ExpiryStore.init(this)
        ExpiryStore.scheduleDailyCleanup(this)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { ExpiryStore.cleanUp(this@App) }
    }
}
