package com.vj.tidy

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.os.storage.StorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One installed app's storage, as Android reports it. */
data class AppSize(
    val pkg: String,
    val label: String,
    val app: Long,    // the app itself (APK + libraries)
    val data: Long,   // its data, incl. Android/data/<pkg> on shared storage (WhatsApp chats, offline downloads…)
    val cache: Long,  // part of data that can be cleared safely
    val system: Boolean,
) {
    val total get() = app + data
}

/** Where all the used space goes. */
data class Breakdown(val parts: List<Part>, val used: Long, val total: Long) {
    data class Part(val emoji: String, val label: String, val bytes: Long, val color: Long)
}

object StorageMap {
    /** "Usage access" lets Android tell us each app's size. It doesn't let us read any app's data. */
    fun hasUsageAccess(c: Context): Boolean {
        val ops = c.getSystemService(AppOpsManager::class.java)
        val mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    suspend fun appSizes(c: Context): List<AppSize> = withContext(Dispatchers.IO) {
        if (!hasUsageAccess(c)) return@withContext emptyList()
        val ssm = c.getSystemService(StorageStatsManager::class.java)
        val pm = c.packageManager
        val user = Process.myUserHandle()
        pm.getInstalledApplications(0).mapNotNull { ai ->
            runCatching {
                val st = ssm.queryStatsForPackage(StorageManager.UUID_DEFAULT, ai.packageName, user)
                AppSize(
                    pkg = ai.packageName,
                    label = pm.getApplicationLabel(ai).toString(),
                    app = st.appBytes,
                    data = st.dataBytes,
                    cache = st.cacheBytes,
                    system = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                        (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0,
                )
            }.getOrNull()
        }.filter { it.total > 0 }.sortedByDescending { it.total }
    }

    fun breakdown(files: FileScanResult?, apps: List<AppSize>): Breakdown {
        val stat = StatFs(Environment.getDataDirectory().path)
        val total = stat.totalBytes
        val used = total - stat.availableBytes
        val parts = ArrayList<Breakdown.Part>()
        var known = 0L
        fun add(emoji: String, label: String, bytes: Long, color: Long) {
            if (bytes <= 0) return
            parts += Breakdown.Part(emoji, label, bytes, color)
            known += bytes
        }
        if (apps.isNotEmpty()) {
            add("📱", "Apps & app data", apps.sumOf { it.total }, 0xFF7C83FD)
        }
        if (files != null) {
            var img = 0L; var vid = 0L; var aud = 0L; var doc = 0L; var apk = 0L; var zip = 0L; var hid = 0L; var other = 0L
            for (f in files.tree.allFiles()) {
                when {
                    f.hidden -> hid += f.size
                    f.ext in FileItem.IMAGE_EXT -> img += f.size
                    f.ext in FileItem.VIDEO_EXT -> vid += f.size
                    f.ext in FileItem.AUDIO_EXT -> aud += f.size
                    f.ext in FileItem.DOC_EXT -> doc += f.size
                    f.ext in FileItem.APK_EXT -> apk += f.size
                    f.ext in FileItem.ARCHIVE_EXT -> zip += f.size
                    else -> other += f.size
                }
            }
            add("🖼", "Photos & images", img, 0xFF4FD1C5)
            add("🎬", "Videos", vid, 0xFFFFC857)
            add("🎵", "Audio", aud, 0xFFF78FB3)
            add("📄", "Documents", doc, 0xFF8BD17C)
            add("📦", "APK installers", apk, 0xFFE5534B)
            add("🗜", "Archives (zip…)", zip, 0xFFB388FF)
            add("👻", "Hidden app files", hid, 0xFF90A4AE)
            add("📎", "Other files", other, 0xFF64B5F6)
        }
        // Whatever is left: Android itself, plus anything we couldn't measure
        add("⚙️", if (apps.isEmpty() || files == null) "System & not yet measured" else "Android system", used - known, 0xFF546E7A)
        return Breakdown(parts.sortedByDescending { it.bytes }, used, total)
    }
}
