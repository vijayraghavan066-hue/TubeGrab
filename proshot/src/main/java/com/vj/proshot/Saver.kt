package com.vj.proshot

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream

/** Saves photos to Pictures/ProShot (shows up in Gallery / Google Photos) and scores sharpness. */
object Saver {
    private const val FOLDER = "Pictures/ProShot"

    fun saveJpeg(ctx: Context, bytes: ByteArray, name: String): Uri? =
        insert(ctx, name, "image/jpeg") { out -> out.write(bytes) }

    fun saveDng(
        ctx: Context, chars: CameraCharacteristics, result: TotalCaptureResult,
        image: Image, jpegOrientation: Int, name: String,
    ): Uri? = insert(ctx, name, "image/x-adobe-dng") { out ->
        DngCreator(chars, result).use { dng ->
            dng.setOrientation(exifOrientation(jpegOrientation))
            dng.writeImage(out, image)
        }
    }

    private fun insert(ctx: Context, name: String, mime: String, write: (java.io.OutputStream) -> Unit): Uri? {
        val r = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            r.openOutputStream(uri)?.use(write) ?: error("Can't write photo")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            r.update(uri, values, null, null)
            return uri
        } catch (e: Exception) {
            r.delete(uri, null, null)
            throw e
        }
    }

    private fun exifOrientation(deg: Int): Int = when (deg) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun decode(bytes: ByteArray, targetWidth: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= targetWidth) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /**
     * Sharpness score = variance of the Laplacian over the middle of the frame.
     * Higher = more fine detail = less motion blur / shake. Used to keep the best of a burst.
     */
    fun sharpness(bytes: ByteArray): Double {
        val bmp = decode(bytes, 900) ?: return 0.0
        val w = bmp.width; val h = bmp.height
        val x0 = w / 5; val y0 = h / 5; val cw = w * 3 / 5; val ch = h * 3 / 5
        val px = IntArray(cw * ch)
        bmp.getPixels(px, 0, cw, x0, y0, cw, ch)
        bmp.recycle()
        val lum = FloatArray(px.size) { k ->
            val c = px[k]
            0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
        }
        var sum = 0.0; var sum2 = 0.0; var n = 0
        for (y in 1 until ch - 1) for (x in 1 until cw - 1) {
            val i = y * cw + x
            val l = (lum[i - 1] + lum[i + 1] + lum[i - cw] + lum[i + cw] - 4 * lum[i]).toDouble()
            sum += l; sum2 += l * l; n++
        }
        if (n == 0) return 0.0
        val m = sum / n
        return sum2 / n - m * m
    }

    fun thumbnail(bytes: ByteArray): Bitmap? {
        val bmp = decode(bytes, 240) ?: return null
        val rot = try {
            ExifInterface(ByteArrayInputStream(bytes)).rotationDegrees
        } catch (_: Exception) { 0 }
        if (rot == 0) return bmp
        val m = Matrix().apply { postRotate(rot.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }
}
