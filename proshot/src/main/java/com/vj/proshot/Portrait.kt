package com.vj.proshot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import org.tensorflow.lite.Interpreter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Portrait mode: keeps one person sharp and blurs everything else, including other people.
 * Runs fully on the phone (MediaPipe selfie-segmentation model, Apache 2.0, via TensorFlow Lite).
 *
 * 1. Crop around the chosen person (sized from their face) so far-away people still work.
 * 2. The model finds people in that crop; keep only the one touching the chosen point.
 * 3. Refine the edge with a guided filter (follows hair / clothing edges in the photo).
 * 4. Blur the background without the person bleeding into it, lighter near the person's
 *    feet and stronger farther away (a rough stand-in for real depth).
 * 5. Blend at full resolution.
 */
object Portrait {
    private const val SIZE = 256
    private const val WORK = 1024
    private var interp: Interpreter? = null

    /** x, y = 0..1 in the upright photo. faceSize = face width / photo short side (0 = unknown). */
    data class Target(val x: Float, val y: Float, val faceSize: Float)

    @Synchronized
    private fun interpreter(ctx: Context): Interpreter {
        interp?.let { return it }
        val bytes = ctx.assets.open("selfie_segmentation.tflite").use { it.readBytes() }
        val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buf.put(bytes); buf.rewind()
        return Interpreter(buf, Interpreter.Options().setNumThreads(4)).also { interp = it }
    }

    /** Returns the portrait as JPEG bytes (EXIF copied from the original), or null if no person found. */
    @Synchronized
    fun render(
        ctx: Context, jpeg: ByteArray, target: Target, strength: Float,
        debug: ((String, Bitmap) -> Unit)? = null,
    ): ByteArray? {
        val full = decodeUpright(jpeg) ?: return null
        try {
            val fw = full.width; val fh = full.height
            val sc = WORK.toFloat() / max(fw, fh)
            val ww = max(1, (fw * sc).roundToInt()); val wh = max(1, (fh * sc).roundToInt())
            val n = ww * wh
            val work = Bitmap.createScaledBitmap(full, ww, wh, true)
            val px = IntArray(n)
            work.getPixels(px, 0, ww, 0, 0, ww, wh)
            work.recycle()
            val rr = FloatArray(n); val gg = FloatArray(n); val bb = FloatArray(n); val gray = FloatArray(n)
            for (i in 0 until n) {
                val c = px[i]
                rr[i] = ((c shr 16) and 0xFF) / 255f
                gg[i] = ((c shr 8) and 0xFF) / 255f
                bb[i] = (c and 0xFF) / 255f
                gray[i] = 0.299f * rr[i] + 0.587f * gg[i] + 0.114f * bb[i]
            }

            // 1) region around the person
            val fx = target.x * ww; val fy = target.y * wh
            val fs = target.faceSize * min(ww, wh)
            var rx0 = 0; var ry0 = 0; var rx1 = ww; var ry1 = wh
            if (fs > 4f) {
                val bw = fs * 4.5f; val bh = fs * 8.5f
                val cx = fx; val cy = fy - fs * 0.8f + bh / 2
                val side = max(bw, bh) * 1.05f
                rx0 = (cx - side / 2).toInt().coerceIn(0, ww - 1)
                ry0 = (cy - side / 2).toInt().coerceIn(0, wh - 1)
                rx1 = (cx + side / 2).toInt().coerceIn(rx0 + 1, ww)
                ry1 = (cy + side / 2).toInt().coerceIn(ry0 + 1, wh)
            }

            // 2) segmentation on that region
            val mask = FloatArray(n)
            segment(ctx, rr, gg, bb, ww, rx0, ry0, rx1, ry1, mask)

            val keep = keepComponent(mask, ww, wh, fx.toInt(), fy.toInt()) ?: return null
            var top = wh; var foot = 0
            for (y in 0 until wh) for (x in 0 until ww) if (keep[y * ww + x]) {
                if (y < top) top = y
                if (y > foot) foot = y
            }
            val kf = FloatArray(n) { if (keep[it]) 1f else 0f }
            val near = box(kf, ww, wh, 4)
            for (i in 0 until n) if (near[i] <= 0f) mask[i] = 0f

            // 3) edge refinement
            val m = guided(gray, mask, ww, wh, 6, 1e-3f)
            for (i in 0 until n) m[i] = ((m[i] - 0.5f) * 1.6f + 0.5f).coerceIn(0f, 1f)
            if (debug != null) {
                // Final cut-out (white = kept sharp) and the raw model output, for tuning
                val vis = IntArray(n) { val v = (m[it] * 255).toInt(); (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
                val raw = IntArray(n) { val v = (mask[it] * 255).toInt(); (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
                for ((k, arr) in listOf("mask" to vis, "model" to raw)) {
                    val b = Bitmap.createBitmap(arr, ww, wh, Bitmap.Config.ARGB_8888)
                    debug(k, b); b.recycle()
                }
            }

            // 4) background blur (masked), two strengths mixed by a depth guess
            val r = max(2, (min(ww, wh) / 70f * strength).toInt())
            val r2 = max(1, r / 3)
            val bgw = FloatArray(n) { 1f - m[it] }
            val denS = blur3(bgw, ww, wh, r); val denL = blur3(bgw, ww, wh, r2)
            val hgt = max(1, foot - top).toFloat()
            val outR = FloatArray(n); val outG = FloatArray(n); val outB = FloatArray(n)
            val chans = arrayOf(rr to outR, gg to outG, bb to outB)
            for ((src, dst) in chans) {
                val t = FloatArray(n) { src[it] * bgw[it] }
                val s = blur3(t, ww, wh, r); val l = blur3(t, ww, wh, r2)
                for (y in 0 until wh) {
                    var w = (abs(y - foot) / (hgt * 0.9f)).coerceIn(0f, 1f)
                    w = w * w * (3 - 2 * w)
                    val row = y * ww
                    for (x in 0 until ww) {
                        val i = row + x
                        val bs = s[i] / (denS[i] + 1e-4f)
                        val bl = l[i] / (denL[i] + 1e-4f)
                        dst[i] = bl * (1 - w) + bs * w
                    }
                }
            }

            // 5) blend at full resolution, a strip at a time
            val out = if (full.isMutable) full else full.copy(Bitmap.Config.ARGB_8888, true)
            val strip = 64
            val line = IntArray(fw * strip)
            val x0s = IntArray(fw); val fxs = FloatArray(fw)
            for (x in 0 until fw) {
                val wx = ((x + 0.5f) * ww / fw - 0.5f).coerceIn(0f, ww - 1f)
                x0s[x] = min(wx.toInt(), ww - 2).coerceAtLeast(0); fxs[x] = wx - x0s[x]
            }
            var y0 = 0
            while (y0 < fh) {
                val rows = min(strip, fh - y0)
                out.getPixels(line, 0, fw, 0, y0, fw, rows)
                for (dy in 0 until rows) {
                    val wy = ((y0 + dy + 0.5f) * wh / fh - 0.5f).coerceIn(0f, wh - 1f)
                    val yA = min(wy.toInt(), wh - 2).coerceAtLeast(0)
                    val yB = min(yA + 1, wh - 1)
                    val fyv = wy - yA
                    for (x in 0 until fw) {
                        val xA = x0s[x]; val xB = min(xA + 1, ww - 1); val fxv = fxs[x]
                        val iA = yA * ww; val iB = yB * ww
                        val mv = lerp2(m, iA + xA, iA + xB, iB + xA, iB + xB, fxv, fyv)
                        if (mv >= 0.999f) continue
                        val br = lerp2(outR, iA + xA, iA + xB, iB + xA, iB + xB, fxv, fyv)
                        val bg = lerp2(outG, iA + xA, iA + xB, iB + xA, iB + xB, fxv, fyv)
                        val bbv = lerp2(outB, iA + xA, iA + xB, iB + xA, iB + xB, fxv, fyv)
                        val k = dy * fw + x
                        val c = line[k]
                        val nr = (((c shr 16) and 0xFF) * mv + br * 255f * (1 - mv)).toInt().coerceIn(0, 255)
                        val ng = (((c shr 8) and 0xFF) * mv + bg * 255f * (1 - mv)).toInt().coerceIn(0, 255)
                        val nb = ((c and 0xFF) * mv + bbv * 255f * (1 - mv)).toInt().coerceIn(0, 255)
                        line[k] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                    }
                }
                out.setPixels(line, 0, fw, 0, y0, fw, rows)
                y0 += rows
            }

            val bos = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, 95, bos)
            if (out !== full) out.recycle()
            return copyExif(ctx, jpeg, bos.toByteArray())
        } finally {
            full.recycle()
        }
    }

    // ------------------------------------------------------------------ model

    private fun segment(
        ctx: Context, rr: FloatArray, gg: FloatArray, bb: FloatArray, ww: Int,
        rx0: Int, ry0: Int, rx1: Int, ry1: Int, mask: FloatArray,
    ) {
        val rw = rx1 - rx0; val rh = ry1 - ry0
        val s = max(rw, rh).toFloat()
        val ox = (s - rw) / 2f; val oy = (s - rh) / 2f
        val input = ByteBuffer.allocateDirect(SIZE * SIZE * 3 * 4).order(ByteOrder.nativeOrder())
        for (v in 0 until SIZE) for (u in 0 until SIZE) {
            // letterboxed square → region pixel (black padding outside)
            val qx = (u + 0.5f) * s / SIZE - ox
            val qy = (v + 0.5f) * s / SIZE - oy
            if (qx < 0 || qy < 0 || qx >= rw || qy >= rh) {
                input.putFloat(0f); input.putFloat(0f); input.putFloat(0f)
            } else {
                val i = (ry0 + qy.toInt()) * ww + rx0 + qx.toInt()
                input.putFloat(rr[i]); input.putFloat(gg[i]); input.putFloat(bb[i])
            }
        }
        input.rewind()
        val output = ByteBuffer.allocateDirect(SIZE * SIZE * 4).order(ByteOrder.nativeOrder())
        interpreter(ctx).run(input, output)
        output.rewind()
        val out = FloatArray(SIZE * SIZE)
        output.asFloatBuffer().get(out)
        for (y in ry0 until ry1) for (x in rx0 until rx1) {
            val u = ((x - rx0 + ox) * SIZE / s - 0.5f).coerceIn(0f, SIZE - 1f)
            val v = ((y - ry0 + oy) * SIZE / s - 0.5f).coerceIn(0f, SIZE - 1f)
            val u0 = min(u.toInt(), SIZE - 2); val v0 = min(v.toInt(), SIZE - 2)
            mask[y * ww + x] = lerp2(out, v0 * SIZE + u0, v0 * SIZE + u0 + 1, (v0 + 1) * SIZE + u0,
                (v0 + 1) * SIZE + u0 + 1, u - u0, v - v0).coerceIn(0f, 1f)
        }
    }

    /** The person under (sx, sy), or the closest one. Null if the model found nobody. */
    private fun keepComponent(mask: FloatArray, w: Int, h: Int, sx0: Int, sy0: Int): BooleanArray? {
        val n = w * h
        var sx = sx0.coerceIn(0, w - 1); var sy = sy0.coerceIn(0, h - 1)
        if (mask[sy * w + sx] <= 0.5f) {
            var best = -1; var bd = Long.MAX_VALUE
            for (i in 0 until n) if (mask[i] > 0.5f) {
                val dx = (i % w - sx).toLong(); val dy = (i / w - sy).toLong()
                val d = dx * dx + dy * dy
                if (d < bd) { bd = d; best = i }
            }
            if (best < 0) return null
            sx = best % w; sy = best / w
        }
        val keep = BooleanArray(n)
        val queue = IntArray(n)
        var head = 0; var tail = 0
        val start = sy * w + sx
        keep[start] = true; queue[tail++] = start
        while (head < tail) {
            val i = queue[head++]
            val x = i % w; val y = i / w
            if (x > 0) tail = visit(i - 1, mask, keep, queue, tail)
            if (x < w - 1) tail = visit(i + 1, mask, keep, queue, tail)
            if (y > 0) tail = visit(i - w, mask, keep, queue, tail)
            if (y < h - 1) tail = visit(i + w, mask, keep, queue, tail)
        }
        return keep
    }

    private fun visit(j: Int, mask: FloatArray, keep: BooleanArray, queue: IntArray, tail: Int): Int {
        if (keep[j] || mask[j] <= 0.5f) return tail
        keep[j] = true
        queue[tail] = j
        return tail + 1
    }

    // ------------------------------------------------------------------ filters

    /** Edge-normalised box filter (separable running sums). */
    private fun box(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            var sum = 0.0
            for (x in 0..min(r, w - 1)) sum += src[row + x]
            for (x in 0 until w) {
                val a = x - r; val b = x + r
                tmp[row + x] = (sum / (min(b, w - 1) - max(a, 0) + 1)).toFloat()
                if (b + 1 < w) sum += src[row + b + 1]
                if (a >= 0) sum -= src[row + a]
            }
        }
        for (x in 0 until w) {
            var sum = 0.0
            for (y in 0..min(r, h - 1)) sum += tmp[y * w + x]
            for (y in 0 until h) {
                val a = y - r; val b = y + r
                out[y * w + x] = (sum / (min(b, h - 1) - max(a, 0) + 1)).toFloat()
                if (b + 1 < h) sum += tmp[(b + 1) * w + x]
                if (a >= 0) sum -= tmp[a * w + x]
            }
        }
        return out
    }

    private fun blur3(src: FloatArray, w: Int, h: Int, r: Int): FloatArray =
        box(box(box(src, w, h, r), w, h, r), w, h, r)

    private fun guided(g: FloatArray, p: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val n = w * h
        val mI = box(g, w, h, r)
        val mP = box(p, w, h, r)
        val mIP = box(FloatArray(n) { g[it] * p[it] }, w, h, r)
        val mII = box(FloatArray(n) { g[it] * g[it] }, w, h, r)
        val a = FloatArray(n); val b = FloatArray(n)
        for (i in 0 until n) {
            val cov = mIP[i] - mI[i] * mP[i]
            val v = mII[i] - mI[i] * mI[i]
            a[i] = cov / (v + eps)
            b[i] = mP[i] - a[i] * mI[i]
        }
        val ma = box(a, w, h, r); val mb = box(b, w, h, r)
        return FloatArray(n) { (ma[it] * g[it] + mb[it]).coerceIn(0f, 1f) }
    }

    private fun lerp2(a: FloatArray, i00: Int, i10: Int, i01: Int, i11: Int, fx: Float, fy: Float): Float {
        val top = a[i00] + (a[i10] - a[i00]) * fx
        val bot = a[i01] + (a[i11] - a[i01]) * fx
        return top + (bot - top) * fy
    }

    // ------------------------------------------------------------------ io

    private fun decodeUpright(jpeg: ByteArray): Bitmap? {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size,
            BitmapFactory.Options().apply { inMutable = true }) ?: return null
        val rot = try { ExifInterface(ByteArrayInputStream(jpeg)).rotationDegrees } catch (_: Exception) { 0 }
        if (rot == 0) return bmp
        val m = Matrix().apply { postRotate(rot.toFloat()) }
        val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (r !== bmp) bmp.recycle()
        return r
    }

    /** Keeps date, camera and exposure info on the portrait (pixels are already upright). */
    private fun copyExif(ctx: Context, original: ByteArray, portrait: ByteArray): ByteArray {
        return try {
            val src = ExifInterface(ByteArrayInputStream(original))
            val tmp = File(ctx.cacheDir, "portrait_tmp.jpg")
            tmp.writeBytes(portrait)
            val dst = ExifInterface(tmp.absolutePath)
            for (tag in listOf(
                ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
                ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
                ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
                ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_WHITE_BALANCE,
            )) src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            dst.setAttribute(ExifInterface.TAG_SOFTWARE, "ProShot portrait")
            dst.saveAttributes()
            tmp.readBytes().also { tmp.delete() }
        } catch (_: Exception) {
            portrait
        }
    }
}
