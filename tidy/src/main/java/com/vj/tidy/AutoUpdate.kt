package com.vj.tidy

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.WorkManager
import java.io.File

/**
 * Installs a downloaded update through Android's PackageInstaller (so after the first one,
 * updates can install without an extra prompt on Android 12+). Checks only happen when you tap
 * "Check for update" — nothing runs in the background.
 */
object AutoUpdate {
    private const val WORK = "tidy-auto-update"
    private const val CHANNEL = "updates"
    private const val NOTE_ID = 42

    /** Set while the app is on screen, so the install prompt can open directly. */
    @Volatile var appVisible = false

    /**
     * Updates are manual now (tap "Check for update"). Older versions scheduled a background check
     * every 6 hours; this cancels that job on phones that still have it.
     */
    fun cancelBackgroundChecks(c: Context) {
        runCatching { WorkManager.getInstance(c).cancelUniqueWork(WORK) }
    }

    /** Installs through PackageInstaller so later updates can be silent (Android 12+). */
    fun install(c: Context, apk: File) {
        try {
            val pi = c.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(c.packageName)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            val id = pi.createSession(params)
            pi.openSession(id).use { s ->
                s.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    s.fsync(out)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val cb = PendingIntent.getBroadcast(c, id, Intent(c, ResultReceiver::class.java).setPackage(c.packageName), flags)
                s.commit(cb.intentSender)
            }
        } catch (e: Exception) {
            UpdateLog.add(c, "⚠️ Update install failed: ${e.message}")
        }
    }

    class ResultReceiver : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (appVisible) c.startActivity(confirm) else notifyTapToInstall(c, confirm)
                }
                PackageInstaller.STATUS_SUCCESS -> Unit // app restarts on the new version
                else -> UpdateLog.add(c, "⚠️ Update not installed (${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: status})")
            }
        }
    }

    /** Logs "Updated" after any update, and stops the old background checks right away. */
    class UpdatedReceiver : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
            UpdateLog.add(c, "✅ Updated to ${Updater.currentVersionName(c)}")
            cancelBackgroundChecks(c)
            NotificationManagerCompat.from(c).cancel(NOTE_ID)
        }
    }

    private fun notifyTapToInstall(c: Context, confirm: Intent) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
        }
        if (Build.VERSION.SDK_INT >= 33 && !Perms.has(c, Manifest.permission.POST_NOTIFICATIONS)) {
            UpdateLog.add(c, "⬆️ Update ready: open Phone Tidy and tap Install")
            return
        }
        val tap = PendingIntent.getActivity(c, 7, confirm, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Phone Tidy update ready")
            .setContentText("Tap to install the new version")
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTE_ID, n)
    }
}
