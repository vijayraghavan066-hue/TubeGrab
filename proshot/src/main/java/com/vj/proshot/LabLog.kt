package com.vj.proshot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.os.Build
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * ProShot Lab test logging. Each test session gets a folder in the app's private storage:
 *   session.json   phone, camera hardware dump, session settings, your note
 *   shots.jsonl    one line per shot: what the app saw, what it chose and why, the camera's
 *                  actual result metadata, timings, burst sharpness scores, errors
 *   timeline.csv   scene readings twice a second during the session
 *   img/           downscaled copies: smart shot, phone-auto shot, portrait, portrait mask
 * "Share report" zips the folder (plus this app's logcat) for attaching to the chat.
 */
object LabLog {
    private const val TAG = "ProShotLab"
    @Volatile var dir: File? = null
        private set
    private var lastTick = 0L
    private val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    val active: Boolean get() = dir != null

    @Synchronized
    fun start(ctx: Context, note: String, settings: JSONObject, chars: CameraCharacteristics?, caps: Caps?): File {
        val d = File(ctx.filesDir, "sessions/" + stamp.format(Date())).apply { mkdirs() }
        File(d, "img").mkdirs()
        val s = JSONObject()
        s.put("note", note)
        s.put("started", Date().toString())
        s.put("app", Updater.currentVersionName(ctx))
        s.put("phone", JSONObject().apply {
            put("manufacturer", Build.MANUFACTURER); put("model", Build.MODEL)
            put("device", Build.DEVICE); put("android", Build.VERSION.RELEASE); put("sdk", Build.VERSION.SDK_INT)
        })
        s.put("settings", settings)
        s.put("caps", caps?.toString())
        if (chars != null) {
            val cj = JSONObject()
            for (k in chars.keys) {
                try { cj.put(k.name, str(chars.get(k))) } catch (_: Exception) {}
            }
            s.put("camera_characteristics", cj)
        }
        File(d, "session.json").writeText(s.toString(2))
        File(d, "timeline.csv").writeText(
            "t_ms,aeExpNs,aeIso,shake,steadySec,subjectMotion,faceFrac,faces,clipped,shadows,meanLuma,focusDiopters,zoom,roll,pitch,scene,planExpNs,planIso,evBias\n"
        )
        dir = d
        lastTick = 0L
        return d
    }

    @Synchronized
    fun end() {
        dir?.let { d ->
            try {
                val s = JSONObject(File(d, "session.json").readText())
                s.put("ended", Date().toString())
                File(d, "session.json").writeText(s.toString(2))
            } catch (_: Exception) {}
        }
        dir = null
    }

    @Synchronized
    fun tick(t: Long, i: Inputs, faces: Int, roll: Float, pitch: Float, plan: Plan?) {
        val d = dir ?: return
        if (t - lastTick < 500) return
        lastTick = t
        val row = listOf(
            t, i.aeExpNs, i.aeIso, i.shakeRadS, i.steadySec, i.subjectMotion, i.faceFrac, faces, i.clipped,
            i.shadows, i.meanLuma, i.focusDiopters, i.zoom, roll, pitch, plan?.scene?.name ?: "",
            plan?.expNs ?: "", plan?.iso ?: "", plan?.evBias ?: "",
        ).joinToString(",")
        try { File(d, "timeline.csv").appendText(row + "\n") } catch (_: Exception) {}
    }

    @Synchronized
    fun shot(j: JSONObject) {
        val d = dir ?: return
        try { File(d, "shots.jsonl").appendText(j.toString() + "\n") } catch (e: Exception) { Log.w(TAG, "log", e) }
    }

    fun error(where: String, t: Throwable) {
        Log.e(TAG, where, t)
        shot(JSONObject().put("error", where).put("exception", Log.getStackTraceString(t)))
    }

    /** Saves a downscaled, upright copy of a JPEG into the session (keeps the zip small). */
    fun saveImage(name: String, jpeg: ByteArray, maxSide: Int = 1024) {
        val d = dir ?: return
        try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
            var sample = 1
            while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= maxSide) sample *= 2
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return
            val rot = try { ExifInterface(ByteArrayInputStream(jpeg)).rotationDegrees } catch (_: Exception) { 0 }
            val up = if (rot == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height,
                Matrix().apply { postRotate(rot.toFloat()) }, true)
            File(d, "img/$name").outputStream().use { up.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            if (up !== bmp) up.recycle()
            bmp.recycle()
        } catch (e: Exception) {
            Log.w(TAG, "saveImage", e)
        }
    }

    fun saveBitmap(name: String, bmp: Bitmap) {
        val d = dir ?: return
        try { File(d, "img/$name").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } } catch (_: Exception) {}
    }

    /** All capture-result metadata the camera reported for a frame. */
    fun resultJson(r: CaptureResult?): JSONObject {
        val j = JSONObject()
        if (r == null) return j
        for (k in r.keys) {
            try { j.put(k.name, str(r.get(k))) } catch (_: Exception) {}
        }
        return j
    }

    fun str(v: Any?): String = when (v) {
        null -> "null"
        is IntArray -> v.contentToString()
        is LongArray -> v.contentToString()
        is FloatArray -> v.contentToString()
        is DoubleArray -> v.contentToString()
        is BooleanArray -> v.contentToString()
        is ByteArray -> if (v.size > 64) "bytes[${v.size}]" else v.contentToString()
        is Array<*> -> v.joinToString(prefix = "[", postfix = "]") { str(it) }
        else -> v.toString()
    }

    fun json(list: List<Any?>): JSONArray = JSONArray().apply { list.forEach { put(it) } }

    fun sessions(ctx: Context): List<File> =
        File(ctx.filesDir, "sessions").listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }.orEmpty()

    /**
     * Saves the zip to Download/ProShotLab (visible in the Files app) and returns its Uri and a
     * readable path. The private session folder is removed afterwards.
     */
    fun exportToDownloads(ctx: Context, session: File): Pair<android.net.Uri, String> {
        val zip = exportZip(ctx, session)
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, zip.name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip")
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/ProShotLab")
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Can't create the zip in Downloads")
        r.openOutputStream(uri)?.use { out -> zip.inputStream().use { it.copyTo(out) } } ?: error("Can't write the zip")
        values.clear()
        values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
        r.update(uri, values, null, null)
        session.deleteRecursively()
        zip.delete()
        return uri to "Internal storage/Download/ProShotLab/${zip.name}"
    }

    /** Zips one session plus this app's recent logcat into the share folder. */
    fun exportZip(ctx: Context, session: File): File {
        val outDir = File(ctx.cacheDir, "exports").apply { deleteRecursively(); mkdirs() }
        val zip = File(outDir, "ProShotLab_${session.name}.zip")
        val logcat = try {
            val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "--pid", android.os.Process.myPid().toString()))
            p.inputStream.bufferedReader().use { it.readText() }.takeLast(400_000)
        } catch (e: Exception) { "logcat unavailable: ${e.message}" }
        ZipOutputStream(zip.outputStream().buffered()).use { z ->
            session.walkTopDown().filter { it.isFile }.forEach { f ->
                z.putNextEntry(ZipEntry(session.name + "/" + f.relativeTo(session).path))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
            z.putNextEntry(ZipEntry(session.name + "/logcat.txt"))
            z.write(logcat.toByteArray())
            z.closeEntry()
        }
        return zip
    }
}
