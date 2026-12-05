package com.vj.proshot

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.Image
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/** Hand shake from the gyroscope (rad/s, smoothed) and how long the phone has been still. */
class MotionSensor(ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val gyro: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gravity: Sensor? = sm?.getDefaultSensor(Sensor.TYPE_GRAVITY)
        ?: sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    /** Side-to-side tilt from level, degrees (works in portrait and landscape). */
    @Volatile var roll = 0f
        private set
    /** + = camera pointing up, − = pointing down, degrees. */
    @Volatile var pitch = 0f
        private set
    @Volatile var hasLevel = false
        private set

    @Volatile var shake = 0.03f
        private set
    @Volatile private var stillSince = SystemClock.elapsedRealtime()

    fun start() {
        gravity?.let { sm?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        val g = gyro ?: return
        stillSince = SystemClock.elapsedRealtime()
        sm?.registerListener(this, g, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        sm?.unregisterListener(this)
    }

    /** Seconds the phone has been resting still. Always 0 without a gyroscope (assume handheld). */
    fun steadySeconds(): Float =
        if (gyro == null) 0f else (SystemClock.elapsedRealtime() - stillSince) / 1000f

    override fun onSensorChanged(e: SensorEvent) {
        val x = e.values[0]; val y = e.values[1]; val z = e.values[2]
        if (e.sensor.type != Sensor.TYPE_GYROSCOPE) {
            val a = Math.toDegrees(kotlin.math.atan2(x.toDouble(), y.toDouble())).toFloat()
            val snapped = Math.round(a / 90f) * 90f
            val r = a - snapped
            val pz = Math.toDegrees(kotlin.math.atan2(z.toDouble(), sqrt((x * x + y * y).toDouble()))).toFloat()
            roll = roll * 0.7f + r * 0.3f
            pitch = pitch * 0.7f + pz * 0.3f
            hasLevel = true
            return
        }
        val m = sqrt(x * x + y * y + z * z)
        shake = shake * 0.85f + m * 0.15f
        if (shake > 0.012f) stillSince = SystemClock.elapsedRealtime()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

/**
 * Brightness statistics from a small preview frame: histogram, blown highlights, deep
 * shadows, and how much the picture changes between frames (moving subject).
 */
class FrameStats {
    @Volatile var mean = -1f
        private set
    @Volatile var clipped = -1f
        private set
    @Volatile var shadows = -1f
        private set
    @Volatile var motion = -1f
        private set
    @Volatile var hist: FloatArray? = null
        private set

    private var prev: FloatArray? = null

    fun reset() {
        mean = -1f; clipped = -1f; shadows = -1f; motion = -1f; hist = null; prev = null
    }

    fun update(img: Image, handShake: Float) {
        val plane = img.planes[0]
        val buf = plane.buffer
        val rs = plane.rowStride
        val ps = plane.pixelStride
        val w = img.width
        val h = img.height
        val counts = IntArray(64)
        var sum = 0L; var n = 0; var clip = 0; var dark = 0
        val gw = 48; val gh = 36
        val grid = FloatArray(gw * gh)
        val gc = IntArray(gw * gh)
        var y = 0
        while (y < h) {
            val row = y * rs
            val gy = y * gh / h
            var x = 0
            while (x < w) {
                val v = buf.get(row + x * ps).toInt() and 0xFF
                counts[v shr 2]++
                sum += v; n++
                if (v >= 250) clip++
                if (v <= 16) dark++
                val gi = gy * gw + x * gw / w
                grid[gi] += v.toFloat(); gc[gi]++
                x += 2
            }
            y += 2
        }
        if (n == 0) return
        mean = sum / (n * 255f)
        clipped = clip / n.toFloat()
        shadows = dark / n.toFloat()
        val mx = counts.max().coerceAtLeast(1)
        hist = FloatArray(64) { counts[it] / mx.toFloat() }

        for (k in grid.indices) if (gc[k] > 0) grid[k] /= gc[k]
        val p = prev
        if (p != null) {
            // Per-cell change. The median = whole picture moving (hand shake / panning);
            // the top 10 % above the median = a subject moving within the frame.
            val d = FloatArray(grid.size) { abs(grid[it] - p[it]) / 255f }
            d.sort()
            val median = d[d.size / 2]
            val p90 = d[(d.size * 9) / 10]
            val local = p90 - median
            val m = ((local - 0.012f) * 6f).coerceIn(0f, 1f)
            val old = if (motion < 0) 0f else motion
            // React fast when motion starts, relax slowly when it stops
            motion = if (m > old) old * 0.3f + m * 0.7f else old * 0.85f + m * 0.15f
        }
        prev = grid
    }

    /** Light-meter reading against mid-grey: 0 = correct, + = brighter than mid-grey. */
    fun meterEv(): Float {
        val m = mean
        if (m <= 0f) return 0f
        val lin = m.toDouble().pow(2.2)
        return (ln(lin / 0.18) / ln(2.0)).toFloat()
    }
}
