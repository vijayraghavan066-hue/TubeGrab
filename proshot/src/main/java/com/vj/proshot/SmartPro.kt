package com.vj.proshot

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** What this phone's camera can do (read once when the camera opens). */
data class Caps(
    val manualSensor: Boolean,   // can we set shutter + ISO ourselves?
    val manualPost: Boolean,     // can we set colour gains + tone curve ourselves?
    val isoMin: Int,
    val isoMax: Int,
    val expMinNs: Long,
    val expMaxNs: Long,
    val aperture: Float,
    val focalMm: Float,
    val eqFocalMm: Float,        // 35 mm equivalent
    val pixelPitchMm: Float,
    val hasOis: Boolean,
    val minFocusDiopters: Float,
    val raw: Boolean,
    val curvePoints: Int,
    val nrHq: Boolean,
    val edgeHq: Boolean,
    val edgeOff: Boolean,
    val aberrationHq: Boolean,
    val tonemapHq: Boolean,
    val faceMode: Int,
    val awbModes: List<Int>,
    val compMin: Int,
    val compMax: Int,
    val compStep: Float,
    val afContinuous: Boolean,
    val maxAfRegions: Int,
    val maxAeRegions: Int,
    val level: String,
)

enum class Scene(val label: String, val icon: String) {
    STANDARD("Standard", "📷"),
    PORTRAIT("Portrait", "🙂"),
    ACTION("Action", "🏃"),
    LOW_LIGHT("Low light", "🌆"),
    NIGHT("Night · handheld", "🌙"),
    NIGHT_TRIPOD("Night · steady", "🌌"),
    BACKLIT("Backlit / high contrast", "🌅"),
    LANDSCAPE("Bright landscape", "🏞"),
    MACRO("Close-up", "🔍"),
}

/** Live readings that drive the decision. -1 means "not known". */
data class Inputs(
    val aeExpNs: Long,          // what the camera's own meter chose
    val aeIso: Int,
    val aeClamped: Boolean,     // meter ran out of range (too dark for preview limits)
    val shakeRadS: Float,       // hand shake from the gyroscope
    val steadySec: Float,       // how long the phone has been perfectly still
    val subjectMotion: Float,   // 0..1 from frame-to-frame change
    val faceFrac: Float,        // largest face area / frame
    val clipped: Float,         // fraction of blown-out pixels
    val shadows: Float,         // fraction of near-black pixels
    val meanLuma: Float,        // 0..1
    val focusDiopters: Float,   // 0 = infinity, bigger = closer
    val zoom: Float,
    val forceAction: Boolean = false, // user turned on the 🏃 Action lock
)

/** The custom settings Smart Pro picked, and why. */
data class Plan(
    val scene: Scene,
    val expNs: Long,
    val iso: Int,
    val evBias: Float,
    val warmth: Float,      // + warmer / − cooler, applied to the auto white balance gains
    val shadowLift: Float,  // 0..0.15 tone-curve lift for shadows
    val sharpen: Boolean,
    val bestOf: Int,        // burst size; the sharpest frame is kept
    val steady: Boolean,    // on a tripod / surface
    val phonePipeline: Boolean, // shoot with the phone's auto-exposure + Smart's EV (keeps its HDR/colour)
    val reasons: List<String>,
    val tip: String?,
    val ev100: Double,
)

object SmartPro {
    /** Allowed blur from hand shake, in pixels on the sensor. ~1.5 px looks sharp at 100 %. */
    private const val BLUR_PX = 1.5

    private fun log2(x: Double) = ln(x) / ln(2.0)

    fun ev100(expNs: Long, iso: Int, aperture: Float): Double {
        val t = max(expNs, 1L) / 1e9
        return log2(aperture.toDouble().pow(2) / t) - log2(max(iso, 1) / 100.0)
    }

    fun decide(c: Caps, i: Inputs): Plan {
        val reasons = mutableListOf<String>()
        var tip: String? = null
        val ev = ev100(i.aeExpNs, i.aeIso, c.aperture)

        val tripod = i.steadySec >= 1.5f
        val face = i.faceFrac >= 0.02f
        val moving = i.forceAction || i.subjectMotion >= 0.06f
        val fast = i.subjectMotion >= 0.2f
        val someMotion = i.subjectMotion >= 0.03f
        val people = i.faceFrac >= 0.002f   // even small faces in a group shot
        // Bright background (sky, open arches) with the subject in shade
        val highDr = (i.clipped >= 0.04f && i.shadows >= 0.15f) ||
            (people && i.clipped >= 0.015f && i.shadows >= 0.05f)
        val close = c.minFocusDiopters > 0f && i.focusDiopters >= max(4f, c.minFocusDiopters * 0.4f)

        val scene = when {
            i.forceAction -> Scene.ACTION
            ev < 3 && tripod -> Scene.NIGHT_TRIPOD
            ev < 3 -> Scene.NIGHT
            moving -> Scene.ACTION
            face -> Scene.PORTRAIT
            highDr -> Scene.BACKLIT
            close -> Scene.MACRO
            ev < 7 -> Scene.LOW_LIGHT
            ev >= 12 && i.focusDiopters in 0f..0.5f -> Scene.LANDSCAPE
            else -> Scene.STANDARD
        }

        // 1) How much light the photo needs: the camera's meter, corrected
        var target = i.aeExpNs / 1e9 * i.aeIso   // seconds × ISO
        if (i.aeClamped && i.meanLuma in 0.01f..0.35f) {
            val boost = (0.42 / i.meanLuma).pow(2.2).coerceIn(1.0, 4.0)
            target *= boost
            reasons += "Camera meter maxed out in the dark → adding %+.1f EV".format(log2(boost))
        }
        val bias = when (scene) {
            // People in shade: expose for them and let the tone curve hold the bright background
            Scene.BACKLIT -> if (people) 0.3f else -0.7f
            Scene.NIGHT -> -0.5f
            Scene.NIGHT_TRIPOD -> -0.3f
            Scene.LANDSCAPE -> if (i.clipped > 0.02f) -0.3f else 0f
            Scene.PORTRAIT -> if (i.meanLuma in 0f..0.3f) 0.3f else 0f
            else -> if (i.clipped > 0.012f) -0.3f else 0f
        }
        target *= 2.0.pow(bias.toDouble())

        // 2) Slowest shutter speed that still comes out sharp
        val fPx = c.focalMm / c.pixelPitchMm * i.zoom
        val omega = max(i.shakeRadS, 0.012f) / (if (c.hasOis) 3f else 1f)
        val expMaxS = c.expMaxNs / 1e9
        var tMax: Double
        if (tripod) {
            tMax = min(expMaxS, 2.0)
            reasons += "Phone is still (tripod/surface) → long exposure allowed, lowest ISO"
        } else {
            tMax = (BLUR_PX / (omega * fPx)).coerceIn(1.0 / 2000, 0.25)
            reasons += "Hand shake → slowest sharp shutter ${shutterLabel(tMax)}" +
                (if (c.hasOis) " (with lens stabiliser)" else "")
        }
        when (scene) {
            Scene.ACTION -> {
                val lim = if (fast || i.forceAction) 1 / 1000.0 else 1 / 500.0
                if (tMax > lim) tMax = lim
                reasons += (if (i.forceAction) "Action lock on" else "Moving subject") +
                    " → ${shutterLabel(lim)} or faster to freeze it"
            }
            Scene.PORTRAIT -> if (tMax > 1 / 125.0) {
                tMax = 1 / 125.0
                reasons += "Face found → at least 1/125 so people stay sharp"
            }
            Scene.MACRO -> {
                tMax = max(tMax / 2, 1 / 4000.0)
                reasons += "Close-up magnifies shake → shutter twice as fast"
            }
            else -> {}
        }
        if (!tripod && scene != Scene.ACTION) {
            // People and pets rarely stay perfectly still: never go slower than this handheld
            val cap = when {
                someMotion -> 1 / 250.0
                scene == Scene.NIGHT -> 1 / 30.0
                else -> 1 / 60.0
            }
            if (tMax > cap) {
                tMax = cap
                reasons += if (someMotion) "A little movement in the frame → at least ${shutterLabel(cap)}"
                else "Handheld → no slower than ${shutterLabel(cap)}"
            }
        }

        // 3) Lowest ISO that reaches the target brightness
        val night = scene == Scene.NIGHT || scene == Scene.NIGHT_TRIPOD
        // For action a little grain beats a blurry subject, so ISO may go all the way up
        val isoCap = (if (night || scene == Scene.ACTION) c.isoMax else min(c.isoMax, 3200)).toDouble()
        val isoMin = c.isoMin.toDouble()
        var t = target / isoMin
        var iso = isoMin
        if (t > tMax) {
            t = tMax
            iso = target / t
        }
        if (iso > isoCap) {
            iso = isoCap
            val stretch = if (tripod) expMaxS else min(tMax * 2, expMaxS)
            t = min(target / iso, stretch)
            if (target / (t * iso) > 1.4) {
                tip = "Very dark: rest the phone on something steady for a cleaner, brighter shot"
            }
        }
        t = t.coerceIn(c.expMinNs / 1e9, expMaxS)
        iso = iso.coerceIn(isoMin, c.isoMax.toDouble())
        val isoI = iso.roundToInt()
        reasons += if (isoI <= c.isoMin * 1.05) "ISO $isoI (the sensor's base) for the cleanest detail"
        else "ISO $isoI needed for brightness at that shutter"

        if (bias != 0f) reasons += when (scene) {
            Scene.BACKLIT -> if (people) "%+.1f EV for the people in shade, bright background held back by the tone curve".format(bias)
                else "%+.1f EV keeps the bright sky, shadows lifted".format(bias)
            Scene.NIGHT, Scene.NIGHT_TRIPOD -> "%+.1f EV so night looks like night (less noise)".format(bias)
            Scene.PORTRAIT -> "%+.1f EV to brighten faces".format(bias)
            else -> "%+.1f EV to protect highlights".format(bias)
        }

        // 4) Colour and processing
        val warmth = if (!c.manualPost) 0f else when (scene) {
            Scene.PORTRAIT -> 0.04f
            Scene.LANDSCAPE -> 0.02f
            Scene.NIGHT, Scene.NIGHT_TRIPOD -> -0.03f
            else -> 0f
        }
        if (warmth > 0f) reasons += if (scene == Scene.PORTRAIT) "Slightly warmer colour for skin tones" else "Slightly warmer colour"
        if (warmth < 0f) reasons += "Slightly cooler to tame orange street lights"

        val lift = if (c.curvePoints < 16) 0f else when (scene) {
            Scene.BACKLIT -> 0.12f
            Scene.LOW_LIGHT, Scene.NIGHT, Scene.NIGHT_TRIPOD -> 0.04f
            else -> 0f
        }
        val sharpen = isoI <= 1600
        reasons += if (sharpen) "High-quality noise reduction + sharpening"
        else "Sharpening off at high ISO (no crunchy noise)"

        val bestOf = if (tripod) 1 else 3

        // If Smart's shutter is about what the phone's meter picked anyway, there's nothing to gain
        // from full manual, and on many phones (e.g. Samsung) manual turns off the HDR / colour
        // processing. So use the phone's pipeline with Smart's EV bias instead.
        val ratio = t / (i.aeExpNs / 1e9).coerceAtLeast(1e-6)
        val phonePipeline = !tripod && !i.aeClamped && ratio in 0.75..1.3 &&
            scene in setOf(Scene.STANDARD, Scene.LANDSCAPE, Scene.BACKLIT, Scene.PORTRAIT, Scene.LOW_LIGHT)
        if (phonePipeline) reasons += "Shutter ≈ the phone's own pick → keeping the phone's HDR/colour processing, adding Smart's EV"
        return Plan(scene, (t * 1e9).toLong(), isoI, bias, warmth, lift, sharpen, bestOf, tripod, phonePipeline, reasons, tip, ev)
    }

    fun shutterLabel(s: Double): String =
        if (s >= 0.4) "%.1fs".format(s) else "1/${(1 / s).roundToInt()}"

    fun shutterLabelNs(ns: Long): String = shutterLabel(ns / 1e9)

    /** sRGB-shaped tone curve with a gentle shadow lift. Monotonic for lift ≤ 0.16. */
    fun toneCurve(lift: Float, points: Int): FloatArray {
        val n = points.coerceIn(2, 32)
        val out = FloatArray(n * 2)
        for (k in 0 until n) {
            val x = k / (n - 1f)
            val s = srgb(x)
            val y = (s + lift * (1 - s) * exp(-s * 5f)).coerceIn(0f, 1f)
            out[2 * k] = x
            out[2 * k + 1] = y
        }
        return out
    }

    private fun srgb(x: Float): Float =
        if (x <= 0.0031308f) 12.92f * x else (1.055 * x.toDouble().pow(1 / 2.4) - 0.055).toFloat()
}
