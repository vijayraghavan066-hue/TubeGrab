package com.vj.proshot

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.util.SizeF
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class Mode { SMART, MANUAL }

/** A face in the preview, 0..1 in portrait coordinates as the photo sees it (not mirrored). w = width / short side. */
data class FaceBox(val cx: Float, val cy: Float, val w: Float, val h: Float)

enum class WbPreset(val label: String, val awbMode: Int) {
    AUTO("Auto", CameraMetadata.CONTROL_AWB_MODE_AUTO),
    DAYLIGHT("☀ Sun", CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("☁ Cloud", CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    SHADE("⛱ Shade", CameraMetadata.CONTROL_AWB_MODE_SHADE),
    TUNGSTEN("💡 Bulb", CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("🔆 Tube", CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT),
}

/** Manual mode settings. focus < 0 = autofocus. */
data class ManualSettings(
    val iso: Int = 100,
    val expNs: Long = 8_000_000L,
    val focus: Float = -1f,
    val wb: WbPreset = WbPreset.AUTO,
)

data class CamUi(
    val opening: Boolean = true,
    val error: String? = null,
    val caps: Caps? = null,
    val mode: Mode = Mode.SMART,
    val manual: ManualSettings = ManualSettings(),
    val plan: Plan? = null,
    val meterEv: Float = 0f,
    val histogram: FloatArray? = null,
    val raw: Boolean = false,
    val bestOf3: Boolean = true,
    val forceAction: Boolean = false,
    val busy: Boolean = false,
    val status: String? = null,
    val thumb: Bitmap? = null,
    val lastUri: Uri? = null,
    val zoomSteps: List<Float> = listOf(1f),
    val zoom: Float = 1f,
    val front: Boolean = false,
    val focusPoint: PointF? = null,
    val roll: Float = 0f,
    val pitch: Float = 0f,
    val hasLevel: Boolean = false,
    val portrait: Boolean = false,
    val blur: Float = 1f,
    val faces: List<FaceBox> = emptyList(),
    val lab: LabUi = LabUi(),
)

/** ProShot Lab test session state. */
data class LabUi(
    val running: Boolean = false,
    val step: Int = 0,
    val total: Int = 0,
    val stepName: String = "",
    val countdown: Int = 0,
    val finishing: Boolean = false,
    val lastZipPath: String? = null,
    val lastZipUri: Uri? = null,
    val error: String? = null,
)

/**
 * Camera2 engine. Everything runs on one camera thread (handler + coroutine scope),
 * so state needs no locking. The preview runs the phone's own auto-exposure as a light
 * meter; at the shutter press Smart Pro turns that reading into custom manual settings.
 */
class CameraEngine(private val ctx: Context) {
    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("ProShotCam").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val scope = CoroutineScope(SupervisorJob() + handler.asCoroutineDispatcher())

    private val _ui = MutableStateFlow(CamUi())
    val ui: StateFlow<CamUi> = _ui.asStateFlow()

    private val motion = MotionSensor(ctx)
    private val stats = FrameStats()

    @Volatile var deviceOrientation = 0

    private var surfaceTexture: SurfaceTexture? = null
    private var running = false
    private var opening = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var chars: CameraCharacteristics? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var noAnalysis = false
    private var previewBuilder: CaptureRequest.Builder? = null
    private var jpegMinFrameNs = 0L
    private var fpsMaxExpNs = 66_000_000L
    private var jpegs = Channel<ByteArray>(Channel.UNLIMITED)
    private var raws = Channel<Image>(Channel.UNLIMITED)

    // Latest readings from the preview
    private var aeExpNs = 10_000_000L
    private var aeIso = 100
    private var aeState = -1
    private var liveAperture = 0f
    private var liveFocal = 0f
    private var focusDiopters = 0f
    private var faceFrac = 0f
    private var awbGains: RggbChannelVector? = null
    private var awbTransform: ColorSpaceTransform? = null
    private var afWaiter: CompletableDeferred<Int>? = null
    private var lastPublish = 0L
    private var tapFocusActive = false
    private var faceBoxes: List<FaceBox> = emptyList()
    private var labJob: kotlinx.coroutines.Job? = null
    private var labShot = 0
    private var labAuto = false
    private var labStep = ""
    private val labUris = mutableListOf<Uri>()

    // ---------------------------------------------------------------- public API (any thread)

    fun surfaceReady(st: SurfaceTexture) {
        scope.launch { surfaceTexture = st; maybeOpen() }
    }

    fun surfaceGone(st: SurfaceTexture) {
        scope.launch {
            closeCamera()
            if (surfaceTexture === st) surfaceTexture = null
            st.release()
        }
    }

    fun start() {
        scope.launch { running = true; motion.start(); maybeOpen() }
    }

    fun stop() {
        scope.launch { running = false; motion.stop(); closeCamera() }
    }

    fun release() {
        scope.launch { closeCamera(); thread.quitSafely() }
    }

    fun setMode(m: Mode) {
        scope.launch {
            val u = _ui.value
            if (u.mode == m) return@launch
            if (m == Mode.MANUAL) {
                // Start manual where Smart Pro was, so you can tweak its choice
                val p = u.plan
                val ms = u.manual.copy(iso = p?.iso ?: aeIso, expNs = p?.expNs ?: aeExpNs)
                _ui.update { it.copy(mode = m, manual = ms) }
            } else {
                _ui.update { it.copy(mode = m) }
            }
            applyModeToPreview(); repeat()
        }
    }

    fun setManual(ms: ManualSettings) {
        scope.launch {
            _ui.update { it.copy(manual = ms) }
            applyModeToPreview(); repeat()
        }
    }

    fun toggleRaw() {
        scope.launch {
            val caps = _ui.value.caps ?: return@launch
            if (!caps.raw) return@launch
            _ui.update { it.copy(raw = !it.raw) }
            closeCamera(); maybeOpen()
        }
    }

    fun togglePortrait() {
        _ui.update { it.copy(portrait = !it.portrait) }
    }

    fun setBlur(b: Float) {
        _ui.update { it.copy(blur = b) }
    }

    fun toggleAction() {
        _ui.update { it.copy(forceAction = !it.forceAction) }
    }

    fun toggleBest() {
        _ui.update { it.copy(bestOf3 = !it.bestOf3) }
    }

    fun flip() {
        scope.launch {
            _ui.update { it.copy(front = !it.front, raw = false, zoom = 1f) }
            closeCamera(); maybeOpen()
        }
    }

    fun setZoom(z: Float) {
        scope.launch {
            _ui.update { it.copy(zoom = z) }
            val b = previewBuilder ?: return@launch
            if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
            repeat()
        }
    }

    fun clearStatus() {
        _ui.update { it.copy(status = null) }
    }

    /** Tap on the preview: focus and meter on that spot. nx, ny are 0..1 in the portrait preview. */
    fun tapFocus(nx: Float, ny: Float) {
        scope.launch {
            val c = chars ?: return@launch
            val b = previewBuilder ?: return@launch
            val s = session ?: return@launch
            val caps = _ui.value.caps ?: return@launch
            if (_ui.value.busy) return@launch
            val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@launch
            val so = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val front = _ui.value.front
            val vx = if (front) 1f - nx else nx
            val (sx, sy) = when (so) {
                90 -> ny to 1f - vx
                180 -> 1f - vx to 1f - ny
                270 -> 1f - ny to vx
                else -> vx to ny
            }
            // With CONTROL_ZOOM_RATIO the active array already means "the zoomed view", so no crop
            val z = 1f
            val cw = active.width().toFloat()
            val ch = active.height().toFloat()
            val left = active.centerX() - cw / 2
            val top = active.centerY() - ch / 2
            val cx = (left + sx * cw).roundToInt()
            val cy = (top + sy * ch).roundToInt()
            val half = (active.width() / 16f / max(z, 1f)).roundToInt()
            val r = Rect(
                (cx - half).coerceIn(active.left, active.right - 1),
                (cy - half).coerceIn(active.top, active.bottom - 1),
                (cx + half).coerceIn(active.left + 1, active.right),
                (cy + half).coerceIn(active.top + 1, active.bottom),
            )
            val regions = arrayOf(MeteringRectangle(r, MeteringRectangle.METERING_WEIGHT_MAX - 1))
            if (caps.maxAfRegions > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, regions)
            if (caps.maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, regions)
            val manualFocus = _ui.value.mode == Mode.MANUAL && _ui.value.manual.focus >= 0f
            try {
                if (!manualFocus) {
                    b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                    s.capture(b.build(), previewCb, handler)
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    s.capture(b.build(), previewCb, handler)
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                    tapFocusActive = true
                }
                repeat()
            } catch (e: Exception) {
                Log.w(TAG, "tap focus", e)
            }
            _ui.update { it.copy(focusPoint = PointF(nx, ny)) }
        }
    }

    fun resetFocus() {
        scope.launch {
            val b = previewBuilder ?: return@launch
            val s = session ?: return@launch
            b.set(CaptureRequest.CONTROL_AF_REGIONS, null)
            b.set(CaptureRequest.CONTROL_AE_REGIONS, null)
            tapFocusActive = false
            applyModeToPreview()
            try {
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                s.capture(b.build(), previewCb, handler)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            } catch (_: Exception) {}
            repeat()
            _ui.update { it.copy(focusPoint = null) }
        }
    }

    fun shoot() {
        scope.launch { shootOnce() }
    }

    private suspend fun shootOnce() {
        if (_ui.value.busy || session == null) {
            if (LabLog.active) LabLog.shot(JSONObject().put("shot", labShot).put("skipped", "camera busy or not ready"))
            return
        }
        _ui.update { it.copy(busy = true, status = null) }
        try {
            doShoot()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "capture", e)
            if (LabLog.active) LabLog.error("capture shot $labShot", e)
            _ui.update { it.copy(status = "Capture failed: ${e.message ?: e.javaClass.simpleName}") }
        } finally {
            restorePreview()
            _ui.update { it.copy(busy = false) }
        }
    }

    // ---------------------------------------------------------------- ProShot Lab

    fun stopLab() {
        labJob?.cancel()
    }

    private data class TestStep(val name: String, val apply: suspend () -> Unit)

    /**
     * Full automatic test: steps through every mode / option this phone supports, shoots each
     * (plus the phone's own auto for comparison), logs everything, then deletes the test photos
     * from the gallery and saves one zip to Download/ProShotLab.
     */
    fun startAutoTest(note: String, rounds: Int, abAuto: Boolean) {
        if (labJob?.isActive == true) return
        labJob = scope.launch {
            val orig = _ui.value
            val caps = orig.caps
            if (caps == null || session == null) {
                _ui.update { it.copy(lab = LabUi(error = "Camera not ready yet")) }
                return@launch
            }
            val steps = buildSteps(caps, orig)
            val total = steps.size * rounds
            val settings = JSONObject()
                .put("rounds", rounds).put("phoneAutoComparison", abAuto)
                .put("steps", LabLog.json(steps.map { it.name }))
                .put("startFlags", JSONObject().put("mode", orig.mode.name).put("zoom", orig.zoom.toDouble())
                    .put("front", orig.front).put("tapFocus", orig.focusPoint?.let { "${it.x},${it.y}" } ?: "none"))
            LabLog.start(ctx, note, settings, chars, caps)
            labAuto = abAuto
            labUris.clear()
            var done = 0
            var cancelled = false
            try {
                for (k in 5 downTo 1) {
                    _ui.update { it.copy(lab = LabUi(running = true, total = total, stepName = "Get ready", countdown = k)) }
                    delay(1000)
                }
                for (r in 1..rounds) for (st in steps) {
                    done++
                    labShot = done
                    labStep = if (rounds > 1) "${st.name} (round $r)" else st.name
                    _ui.update { it.copy(lab = it.lab.copy(step = done, stepName = labStep, countdown = 0)) }
                    try {
                        st.apply()
                        delay(1500) // let exposure / focus settle on the new settings
                        shootOnce()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LabLog.error("step $labStep", e)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled = true
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    _ui.update { it.copy(lab = it.lab.copy(finishing = true, stepName = "Cleaning up…")) }
                    try { restoreSettings(orig) } catch (e: Exception) { LabLog.error("restore", e) }
                    // Delete every photo the test put in the gallery
                    var deleted = 0
                    withContext(Dispatchers.IO) {
                        for (uri in labUris) try { deleted += ctx.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                    }
                    LabLog.shot(JSONObject().put("summary", JSONObject().put("stepsDone", done).put("stepsPlanned", total)
                        .put("cancelled", cancelled).put("galleryPhotosDeleted", deleted).put("galleryPhotosCreated", labUris.size)))
                    labUris.clear()
                    val sessionDir = LabLog.dir
                    LabLog.end()
                    labShot = 0; labStep = ""; labAuto = false
                    val result = try {
                        sessionDir?.let { d -> withContext(Dispatchers.IO) { LabLog.exportToDownloads(ctx, d) } }
                    } catch (e: Exception) {
                        Log.e(TAG, "export", e); null
                    }
                    _ui.update {
                        it.copy(
                            lab = LabUi(
                                lastZipPath = result?.second, lastZipUri = result?.first,
                                error = if (result == null) "Couldn't save the zip" else null,
                            ),
                            status = if (cancelled) "Test stopped, logs saved" else "Test done, logs saved",
                        )
                    }
                }
            }
        }
    }

    private fun buildSteps(caps: Caps, orig: CamUi): List<TestStep> {
        val steps = mutableListOf<TestStep>()
        fun add(name: String, apply: suspend () -> Unit) { steps += TestStep(name, apply) }
        add("smart_default_x3") { cfg() }
        add("smart_single") { cfg(best = false) }
        add("smart_action_lock") { cfg(action = true) }
        add("portrait_light") { cfg(portrait = true, blur = 0.6f) }
        add("portrait_medium") { cfg(portrait = true, blur = 1f) }
        add("portrait_strong") { cfg(portrait = true, blur = 1.6f) }
        if (caps.manualSensor) {
            add("manual_same_as_smart") { cfg(mode = Mode.MANUAL, manual = manualFromSmart(caps, 1.0)) }
            add("manual_plus_1ev") { cfg(mode = Mode.MANUAL, manual = manualFromSmart(caps, 2.0)) }
            add("manual_minus_1ev") { cfg(mode = Mode.MANUAL, manual = manualFromSmart(caps, 0.5)) }
            for (wb in listOf(WbPreset.DAYLIGHT, WbPreset.TUNGSTEN)) if (wb.awbMode in caps.awbModes) {
                add("manual_wb_${wb.name.lowercase()}") {
                    cfg(mode = Mode.MANUAL, manual = manualFromSmart(caps, 1.0).copy(wb = wb))
                }
            }
            if (caps.minFocusDiopters > 0f) {
                add("manual_focus_infinity") { cfg(mode = Mode.MANUAL, manual = manualFromSmart(caps, 1.0).copy(focus = 0f)) }
            }
        }
        for (z in orig.zoomSteps) if (z != 1f) add("smart_zoom_${z}x") { cfg(zoom = z) }
        if (caps.raw) add("smart_raw_dng") { cfg(raw = true, best = false) }
        return steps
    }

    private fun manualFromSmart(caps: Caps, factor: Double): ManualSettings {
        val p = SmartPro.decide(caps, currentInputs())
        val exp = (p.expNs * factor).toLong().coerceIn(caps.expMinNs, min(caps.expMaxNs, 4_000_000_000L))
        return ManualSettings(iso = p.iso, expNs = exp, focus = -1f, wb = WbPreset.AUTO)
    }

    private suspend fun cfg(
        mode: Mode = Mode.SMART, portrait: Boolean = false, blur: Float = 1f, best: Boolean = true,
        action: Boolean = false, zoom: Float = 1f, raw: Boolean = false, manual: ManualSettings? = null,
    ) {
        val reopen = raw != _ui.value.raw
        _ui.update {
            it.copy(mode = mode, portrait = portrait, blur = blur, bestOf3 = best, forceAction = action,
                zoom = zoom, raw = raw, manual = manual ?: it.manual)
        }
        if (reopen) {
            closeCamera(); maybeOpen(); waitReady()
        } else {
            previewBuilder?.let {
                if (Build.VERSION.SDK_INT >= 30 && _ui.value.zoomSteps.size > 1) it.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
            }
            applyModeToPreview(); repeat()
        }
    }

    private suspend fun waitReady() {
        val end = SystemClock.elapsedRealtime() + 8000
        while (SystemClock.elapsedRealtime() < end && (session == null || previewBuilder == null)) delay(100)
    }

    private suspend fun restoreSettings(o: CamUi) {
        cfg(mode = o.mode, portrait = o.portrait, blur = o.blur, best = o.bestOf3, action = o.forceAction,
            zoom = o.zoom, raw = o.raw, manual = o.manual)
    }

    private suspend fun saveTracked(bytes: ByteArray, name: String): Uri? {
        val uri = withContext(Dispatchers.IO) { Saver.saveJpeg(ctx, bytes, name) }
        if (LabLog.active && uri != null) labUris += uri
        return uri
    }


    // ---------------------------------------------------------------- open / close

    @SuppressLint("MissingPermission")
    private fun maybeOpen() {
        if (!running || surfaceTexture == null || device != null || opening) return
        if (ctx.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val front = _ui.value.front
        val id = pickCamera(front)
        if (id == null) {
            _ui.update { it.copy(error = if (front) "No front camera" else "No camera found") }
            return
        }
        val c = mgr.getCameraCharacteristics(id)
        chars = c
        val caps = readCaps(c)
        val steps = zoomSteps(c)
        _ui.update {
            it.copy(
                opening = true, error = null, caps = caps, zoomSteps = steps,
                zoom = if (it.zoom in steps) it.zoom else 1f,
                raw = it.raw && caps.raw, focusPoint = null,
                mode = if (!caps.manualSensor) Mode.SMART else it.mode,
            )
        }
        opening = true
        try {
            mgr.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    opening = false
                    if (!running || surfaceTexture == null) { d.close(); return }
                    device = d
                    createSession()
                }

                override fun onDisconnected(d: CameraDevice) {
                    opening = false
                    d.close()
                    if (device === d) device = null
                }

                override fun onError(d: CameraDevice, error: Int) {
                    opening = false
                    d.close()
                    if (device === d) device = null
                    _ui.update { it.copy(error = "Camera error ($error). Close other camera apps and reopen ProShot.") }
                }
            })
        } catch (e: Exception) {
            opening = false
            _ui.update { it.copy(error = "Can't open camera: ${e.message}") }
        }
    }

    private fun closeCamera() {
        afWaiter?.cancel(); afWaiter = null
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        yuvReader?.close(); yuvReader = null
        previewSurface?.release(); previewSurface = null
        previewBuilder = null
        tapFocusActive = false
        stats.reset()
        jpegs.close(); raws.close()
        jpegs = Channel(Channel.UNLIMITED)
        raws = Channel(Channel.UNLIMITED)
    }

    private fun pickCamera(front: Boolean): String? {
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        return mgr.cameraIdList.firstOrNull {
            mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want
        }
    }

    private fun createSession() {
        val dev = device ?: return
        val c = chars ?: return
        val st = surfaceTexture ?: return
        val caps = _ui.value.caps ?: return
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return

        val pv = pick43(map.getOutputSizes(SurfaceTexture::class.java), maxW = 1440, largest = true)
        st.setDefaultBufferSize(pv.width, pv.height)
        val ps = Surface(st)
        previewSurface = ps

        val jpegSize = pick43(map.getOutputSizes(ImageFormat.JPEG), maxW = Int.MAX_VALUE, largest = true)
        jpegMinFrameNs = map.getOutputMinFrameDuration(ImageFormat.JPEG, jpegSize)
        val jr = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 4)
        val jch = jpegs
        jr.setOnImageAvailableListener({ r ->
            val img = try { r.acquireNextImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            img.use {
                val buf = it.planes[0].buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                jch.trySend(bytes)
            }
        }, handler)
        jpegReader = jr

        val wantRaw = _ui.value.raw && caps.raw
        rawReader = if (wantRaw) {
            val rs = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxBy { it.width.toLong() * it.height }
            val rch = raws
            ImageReader.newInstance(rs.width, rs.height, ImageFormat.RAW_SENSOR, 2).apply {
                setOnImageAvailableListener({ r ->
                    val img = try { r.acquireNextImage() } catch (_: Exception) { null }
                    if (img != null && rch.trySend(img).isFailure) img.close()
                }, handler)
            }
        } else null

        // Small YUV stream for brightness stats + motion. RAW + JPEG + preview + YUV isn't
        // guaranteed on all phones, so it's left out while RAW is on.
        yuvReader = if (!wantRaw && !noAnalysis) {
            val ys = pick43(map.getOutputSizes(ImageFormat.YUV_420_888), maxW = 640, largest = false, minW = 320)
            ImageReader.newInstance(ys.width, ys.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ r ->
                    val img = try { r.acquireLatestImage() } catch (_: Exception) { null }
                    img?.use { stats.update(it, motion.shake) }
                }, handler)
            }
        } else null

        val outs = listOfNotNull(ps, jr.surface, rawReader?.surface, yuvReader?.surface).map { OutputConfiguration(it) }
        val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== dev) { s.close(); return }
                    session = s
                    buildPreview()
                    repeat()
                    _ui.update { it.copy(opening = false) }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (yuvReader != null && !noAnalysis) {
                        // Retry without the analysis stream
                        noAnalysis = true
                        val keep = _ui.value
                        closeCamera()
                        _ui.value = keep
                        maybeOpen()
                    } else {
                        _ui.update { it.copy(error = "This camera setup isn't supported on this phone. Try turning RAW off.") }
                    }
                }
            })
        try {
            dev.createCaptureSession(cfg)
        } catch (e: Exception) {
            _ui.update { it.copy(error = "Camera setup failed: ${e.message}") }
        }
    }

    // ---------------------------------------------------------------- preview

    private fun buildPreview() {
        val dev = device ?: return
        val c = chars ?: return
        val caps = _ui.value.caps ?: return
        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        previewSurface?.let { b.addTarget(it) }
        yuvReader?.let { b.addTarget(it.surface) }
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        if (caps.faceMode != CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF) {
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, caps.faceMode)
        }
        if (caps.hasOis) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
        // Let auto-exposure go down to the lowest fps so its reading stays accurate in the dark
        val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val fps = ranges?.filter { it.upper == 30 }?.minByOrNull { it.lower } ?: ranges?.firstOrNull()
        if (fps != null) {
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
            fpsMaxExpNs = 1_000_000_000L / max(fps.lower, 1)
        }
        if (Build.VERSION.SDK_INT >= 30 && _ui.value.zoomSteps.size > 1) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, _ui.value.zoom)
        }
        previewBuilder = b
        applyModeToPreview()
    }

    private fun applyModeToPreview() {
        val b = previewBuilder ?: return
        val u = _ui.value
        val caps = u.caps ?: return
        val continuousAf = if (caps.afContinuous) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        else CameraMetadata.CONTROL_AF_MODE_AUTO
        if (u.mode == Mode.MANUAL && caps.manualSensor) {
            val m = u.manual
            // Show long exposures at a usable frame rate: cap preview shutter, raise ISO to match
            val pExp = min(m.expNs, 100_000_000L)
            val pIso = (m.iso.toDouble() * m.expNs / pExp).roundToInt().coerceIn(caps.isoMin, caps.isoMax)
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, pExp)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, pIso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(pExp, 33_333_333L))
            if (m.focus >= 0f) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, m.focus)
            } else if (!tapFocusActive) {
                b.set(CaptureRequest.CONTROL_AF_MODE, continuousAf)
            }
            b.set(CaptureRequest.CONTROL_AWB_MODE,
                if (m.wb.awbMode in caps.awbModes) m.wb.awbMode else CameraMetadata.CONTROL_AWB_MODE_AUTO)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0)
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            if (!tapFocusActive) b.set(CaptureRequest.CONTROL_AF_MODE, continuousAf)
        }
    }

    private fun repeat() {
        val s = session ?: return
        val b = previewBuilder ?: return
        try {
            s.setRepeatingRequest(b.build(), previewCb, handler)
        } catch (e: Exception) {
            Log.w(TAG, "repeat", e)
        }
    }

    private val previewCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val aeOn = result.get(CaptureResult.CONTROL_AE_MODE) != CameraMetadata.CONTROL_AE_MODE_OFF
            if (aeOn) {
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { aeExpNs = it }
                result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { aeIso = it }
            }
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { focusDiopters = it }
            aeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: -1
            result.get(CaptureResult.LENS_APERTURE)?.let { liveAperture = it }
            result.get(CaptureResult.LENS_FOCAL_LENGTH)?.let { liveFocal = it }
            if (result.get(CaptureResult.CONTROL_AWB_MODE) == CameraMetadata.CONTROL_AWB_MODE_AUTO) {
                result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { awbGains = it }
                result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { awbTransform = it }
            }
            val faces = result.get(CaptureResult.STATISTICS_FACES)
            val active = chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            var ff = 0f
            val boxes = ArrayList<FaceBox>()
            if (faces != null && faces.isNotEmpty() && active != null) {
                // Face rectangles are reported relative to the zoomed view (CONTROL_ZOOM_RATIO)
                val frame = active.width().toFloat() * active.height()
                val cw = active.width().toFloat(); val ch = active.height().toFloat()
                val left = active.centerX() - cw / 2; val top = active.centerY() - ch / 2
                val so = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                for (f in faces) {
                    ff = max(ff, f.bounds.width().toFloat() * f.bounds.height() / frame)
                    val sx = (f.bounds.exactCenterX() - left) / cw
                    val sy = (f.bounds.exactCenterY() - top) / ch
                    val fw = f.bounds.width() / cw; val fh = f.bounds.height() / ch
                    boxes += when (so) {
                        90 -> FaceBox(1f - sy, sx, fh, fw)
                        270 -> FaceBox(sy, 1f - sx, fh, fw)
                        180 -> FaceBox(1f - sx, 1f - sy, fw, fh)
                        else -> FaceBox(sx, sy, fw, fh)
                    }
                }
            }
            faceFrac = ff
            faceBoxes = boxes
            val af = result.get(CaptureResult.CONTROL_AF_STATE)
            val w = afWaiter
            if (w != null && (af == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    af == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)) {
                w.complete(af)
            }
            publish()
        }
    }

    /** Caps with the lens that's actually active right now (zooming can switch to another camera). */
    private fun liveCaps(c: Caps): Caps = c.copy(
        aperture = if (liveAperture > 0f) liveAperture else c.aperture,
        focalMm = if (liveFocal > 0f) liveFocal else c.focalMm,
    )

    /** Wait until auto-exposure has settled (after a zoom / lens switch or a scene change). */
    private suspend fun waitAeSettled(ms: Long): Boolean {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) {
            if (aeState == CameraMetadata.CONTROL_AE_STATE_CONVERGED ||
                aeState == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED ||
                aeState == CameraMetadata.CONTROL_AE_STATE_LOCKED) return true
            delay(40)
        }
        return false
    }

    private fun currentInputs(): Inputs {
        val caps = _ui.value.caps
        val dark = stats.mean in 0f..0.3f
        val clamped = caps != null && (aeIso >= caps.isoMax * 0.9 || (aeExpNs >= fpsMaxExpNs * 0.9 && dark))
        return Inputs(
            aeExpNs = aeExpNs, aeIso = aeIso, aeClamped = clamped,
            shakeRadS = motion.shake, steadySec = motion.steadySeconds(),
            subjectMotion = stats.motion, faceFrac = faceFrac,
            clipped = stats.clipped, shadows = stats.shadows, meanLuma = stats.mean,
            focusDiopters = focusDiopters, zoom = _ui.value.zoom,
            forceAction = _ui.value.forceAction,
        )
    }

    private fun publish() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPublish < 120) return
        lastPublish = now
        val u = _ui.value
        val caps = u.caps ?: return
        val inputs = currentInputs()
        val plan = if (u.mode == Mode.SMART) SmartPro.decide(liveCaps(caps), inputs) else u.plan
        if (LabLog.active) LabLog.tick(now, inputs, faceBoxes.size, motion.roll, motion.pitch, plan)
        _ui.update {
            it.copy(
                plan = plan, histogram = stats.hist, meterEv = stats.meterEv(),
                roll = motion.roll, pitch = motion.pitch, hasLevel = motion.hasLevel,
                faces = faceBoxes,
            )
        }
    }

    // ---------------------------------------------------------------- capture

    private suspend fun doShoot() {
        val u = _ui.value
        val caps = u.caps ?: return
        val c = chars ?: return
        val s = session ?: return
        val dev = device ?: return
        val jr = jpegReader ?: return
        val smart = u.mode == Mode.SMART
        val t0 = SystemClock.elapsedRealtime()
        // Meter only once auto-exposure has settled (a fresh zoom / lens switch reads ~2 EV dark otherwise)
        val aeSettled = if (smart) waitAeSettled(1500) else true
        val inputs = currentInputs()
        val plan = if (smart) SmartPro.decide(liveCaps(caps), inputs) else null
        val lab = LabLog.active
        val log = JSONObject()
        val times = JSONObject()
        if (lab) {
            log.put("shot", labShot).put("step", labStep).put("time", Date().toString()).put("mode", u.mode.name)
            log.put("inputs", inputs.toString()).put("aeSettled", aeSettled).put("aeWaitMs", SystemClock.elapsedRealtime() - t0)
            log.put("liveLens", "f/$liveAperture ${liveFocal}mm")
            log.put("faces", faceBoxes.toString())
            log.put("shakeAtPress", motion.shake.toDouble()).put("roll", motion.roll.toDouble()).put("pitch", motion.pitch.toDouble())
            log.put("deviceOrientation", deviceOrientation)
            log.put("flags", JSONObject().put("portrait", u.portrait).put("blur", u.blur.toDouble()).put("bestOf3", u.bestOf3)
                .put("actionLock", u.forceAction).put("raw", u.raw).put("zoom", u.zoom.toDouble()).put("front", u.front)
                .put("tapFocus", u.focusPoint?.let { "${it.x},${it.y}" } ?: "none"))
            if (plan != null) log.put("plan", JSONObject()
                .put("scene", plan.scene.name).put("expNs", plan.expNs).put("shutter", SmartPro.shutterLabelNs(plan.expNs))
                .put("iso", plan.iso).put("evBias", plan.evBias.toDouble()).put("warmth", plan.warmth.toDouble())
                .put("shadowLift", plan.shadowLift.toDouble()).put("sharpen", plan.sharpen).put("bestOf", plan.bestOf)
                .put("steady", plan.steady).put("ev100", plan.ev100).put("tip", plan.tip ?: "")
                .put("phonePipeline", plan.phonePipeline)
                .put("reasons", LabLog.json(plan.reasons)))
            else log.put("manual", u.manual.toString())
        }

        // Action: fire immediately. No waiting for a steady hand or a focus lock,
        // continuous autofocus keeps tracking the subject instead.
        val action = plan?.scene == Scene.ACTION
        // 1) Shake guard: wait (briefly) for a steady moment before firing
        if (plan != null && !plan.steady && !action) {
            _ui.update { it.copy(status = "Hold still…") }
            val end = SystemClock.elapsedRealtime() + 700
            while (SystemClock.elapsedRealtime() < end && motion.shake > 0.035f) delay(25)
            if (lab) times.put("shakeGuardMs", SystemClock.elapsedRealtime() - t0)
        }

        // 2) Lock focus (continuous AF / tap focus)
        val pb = previewBuilder ?: return
        val afMode = pb.get(CaptureRequest.CONTROL_AF_MODE) ?: CameraMetadata.CONTROL_AF_MODE_OFF
        if (afMode != CameraMetadata.CONTROL_AF_MODE_OFF && !tapFocusActive && !action) {
            val w = CompletableDeferred<Int>()
            afWaiter = w
            pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            s.capture(pb.build(), previewCb, handler)
            pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            val afRes = withTimeoutOrNull(1200) { w.await() }
            afWaiter = null
            if (lab) log.put("afLock", afRes?.toString() ?: "timeout")
        }

        // 3) Build the still request with custom settings
        while (jpegs.tryReceive().isSuccess) { /* drop stale */ }
        while (true) { raws.tryReceive().getOrNull()?.close() ?: break }

        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        b.addTarget(jr.surface)
        rawReader?.let { b.addTarget(it.surface) }
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        pb.get(CaptureRequest.CONTROL_AF_REGIONS)?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
        pb.get(CaptureRequest.CONTROL_AE_REGIONS)?.let { b.set(CaptureRequest.CONTROL_AE_REGIONS, it) }
        pb.get(CaptureRequest.LENS_FOCUS_DISTANCE)?.let {
            if (afMode == CameraMetadata.CONTROL_AF_MODE_OFF) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, it)
        }
        if (Build.VERSION.SDK_INT >= 30 && u.zoomSteps.size > 1) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, u.zoom)
        val orientation = jpegOrientation(c)
        b.set(CaptureRequest.JPEG_ORIENTATION, orientation)
        b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
        if (caps.hasOis) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        if (caps.faceMode != CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF) b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, caps.faceMode)

        // Best-quality processing
        if (caps.nrHq) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        if (caps.aberrationHq) b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
        if (caps.tonemapHq) b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_HIGH_QUALITY)
        val sharpen = plan?.sharpen ?: true
        when {
            sharpen && caps.edgeHq -> b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            !sharpen && caps.edgeOff -> b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            !sharpen -> b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
        }

        var expNs = 0L
        if (plan != null && plan.phonePipeline) {
            // Smart's choice ≈ the phone's own meter: keep the phone's HDR / colour / detail processing
            // (it switches some of that off in full manual) and just apply Smart's exposure bias.
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            val comp = if (caps.compStep > 0f) (plan.evBias / caps.compStep).roundToInt() else 0
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, comp.coerceIn(caps.compMin, caps.compMax))
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        } else if (plan != null && caps.manualSensor) {
            expNs = plan.expNs
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.expNs)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, plan.iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(plan.expNs, jpegMinFrameNs))
            val g = awbGains; val t = awbTransform
            if (plan.warmth != 0f && caps.manualPost && g != null && t != null) {
                val w = plan.warmth
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                b.set(CaptureRequest.COLOR_CORRECTION_GAINS,
                    RggbChannelVector(g.red * (1 + w), g.greenEven, g.greenOdd, g.blue * (1 - w)))
                b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, t)
            } else {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            }
            if (plan.shadowLift > 0f && caps.curvePoints >= 16) {
                val curve = SmartPro.toneCurve(plan.shadowLift, min(caps.curvePoints, 32))
                b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
                b.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(curve, curve.copyOf(), curve.copyOf()))
            }
        } else if (plan != null) {
            // No manual sensor control on this phone: steer its auto-exposure instead
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            val comp = if (caps.compStep > 0f) (plan.evBias / caps.compStep).roundToInt() else 0
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, comp.coerceIn(caps.compMin, caps.compMax))
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        } else {
            // Manual mode: exactly what you dialled in (full shutter, not the preview's capped one)
            val m = u.manual
            expNs = m.expNs
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, m.expNs)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, m.iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(m.expNs, jpegMinFrameNs))
            b.set(CaptureRequest.CONTROL_AWB_MODE,
                if (m.wb.awbMode in caps.awbModes) m.wb.awbMode else CameraMetadata.CONTROL_AWB_MODE_AUTO)
            b.set(CaptureRequest.EDGE_MODE,
                if (m.iso <= 1600 && caps.edgeHq) CameraMetadata.EDGE_MODE_HIGH_QUALITY else CameraMetadata.EDGE_MODE_FAST)
        }

        // 4) Fire: a burst of 3 (keep the sharpest) or one frame
        val n = if (rawReader != null || !u.bestOf3) 1 else (plan?.bestOf ?: 1)
        val results = Channel<TotalCaptureResult>(Channel.UNLIMITED)
        val failed = CompletableDeferred<Int>()
        val cb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                results.trySend(result)
            }
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                failed.complete(f.reason)
            }
        }
        _ui.update { it.copy(status = if (n > 1) "Shooting 3, keeping the sharpest…" else "Shooting…") }
        val req = b.build()
        val tFire = SystemClock.elapsedRealtime()
        if (lab) times.put("pressToFireMs", tFire - t0)
        if (n == 1) s.capture(req, cb, handler) else s.captureBurst(List(n) { req }, cb, handler)
        val timeout = expNs * n / 1_000_000L + 8000
        val frames = withTimeout(timeout) {
            List(n) {
                if (failed.isCompleted) error("camera dropped the frame")
                jpegs.receive()
            }
        }

        if (lab) times.put("captureMs", SystemClock.elapsedRealtime() - tFire)
        val resList = List(n) { withTimeoutOrNull(3000) { results.receive() } }
        val scores = if (frames.size == 1 && !lab) listOf(0.0) else withContext(Dispatchers.Default) {
            frames.map { Saver.sharpness(it) }
        }
        val bestIdx = scores.indices.maxBy { scores[it] }
        val best = frames[bestIdx]
        val name = "ProShot_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val uri = saveTracked(best, "$name.jpg")
        val tag = "%02d".format(labShot) + (if (labStep.isNotEmpty()) "_$labStep" else "")
        if (lab) {
            log.put("burst", n).put("sharpness", LabLog.json(scores)).put("kept", bestIdx)
            log.put("result", LabLog.resultJson(resList.getOrNull(bestIdx)))
            log.put("saved", name)
            withContext(Dispatchers.IO) { LabLog.saveImage("${tag}_smart.jpg", best) }
        }

        var rawSaved = false
        if (rawReader != null) {
            val img = withTimeoutOrNull(timeout) { raws.receive() }
            val res = resList.firstOrNull()
            if (img != null && res != null) {
                try {
                    val dng = withContext(Dispatchers.IO) { Saver.saveDng(ctx, c, res, img, orientation, "$name.dng") }
                    if (LabLog.active && dng != null) labUris += dng
                    rawSaved = true
                } finally {
                    img.close()
                }
            } else img?.close()
        }
        var shown = best
        var portraitUri: Uri? = null
        var portraitMsg: String? = null
        if (u.portrait && uri != null) {
            _ui.update { it.copy(status = "Blurring the background…") }
            val target = portraitTarget(u)
            val tp = SystemClock.elapsedRealtime()
            val out = try {
                withContext(Dispatchers.Default) {
                    Portrait.render(ctx, best, target, u.blur,
                        debug = if (lab) ({ k: String, bmp: Bitmap -> LabLog.saveBitmap("${tag}_portrait_$k.png", bmp) }) else null)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "portrait", e)
                if (lab) LabLog.shot(JSONObject().put("shot", labShot).put("error", "portrait")
                    .put("exception", Log.getStackTraceString(e)))
                null
            }
            if (lab) {
                log.put("portrait", JSONObject().put("target", target.toString()).put("ms", SystemClock.elapsedRealtime() - tp)
                    .put("found", out != null))
                if (out != null) withContext(Dispatchers.IO) { LabLog.saveImage("${tag}_portrait.jpg", out) }
            }
            if (out != null) {
                portraitUri = saveTracked(out, "${name}_portrait.jpg")
                shown = out
            } else {
                portraitMsg = "No person found to keep sharp. Normal photo saved."
            }
        }
        val thumb = withContext(Dispatchers.Default) { Saver.thumbnail(shown) }
        val msg = when {
            uri == null -> "Couldn't save the photo"
            portraitMsg != null -> portraitMsg
            portraitUri != null -> "Saved portrait + original"
            rawSaved -> "Saved JPEG + RAW (DNG)"
            n > 1 -> "Saved the sharpest of $n"
            else -> "Saved"
        }
        _ui.update { it.copy(thumb = thumb ?: it.thumb, lastUri = portraitUri ?: uri ?: it.lastUri, status = msg) }

        if (lab) {
            times.put("totalMs", SystemClock.elapsedRealtime() - t0)
            log.put("timings", times).put("message", msg)
            // Same moment with the phone's own auto settings, for comparison
            if (labAuto) {
                val wasManual = u.mode == Mode.MANUAL
                try {
                    if (wasManual) {
                        // Manual preview had auto-exposure off; let it settle first or the comparison is wrong
                        _ui.update { it.copy(mode = Mode.SMART) }
                        applyModeToPreview(); repeat()
                        delay(300)
                        log.put("phoneAutoAeSettled", waitAeSettled(2500))
                    }
                    val ab = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    ab.addTarget(jr.surface)
                    ab.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                    ab.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                    ab.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                    ab.set(CaptureRequest.CONTROL_AF_MODE, afMode)
                    if (Build.VERSION.SDK_INT >= 30 && u.zoomSteps.size > 1) ab.set(CaptureRequest.CONTROL_ZOOM_RATIO, u.zoom)
                    ab.set(CaptureRequest.JPEG_ORIENTATION, orientation)
                    ab.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    while (jpegs.tryReceive().isSuccess) { /* drop */ }
                    val abRes = Channel<TotalCaptureResult>(Channel.UNLIMITED)
                    s.capture(ab.build(), object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                            abRes.trySend(result)
                        }
                    }, handler)
                    val jp = withTimeout(8000) { jpegs.receive() }
                    val rr = withTimeoutOrNull(3000) { abRes.receive() }
                    log.put("phoneAuto", JSONObject().put("result", LabLog.resultJson(rr))
                        .put("sharpness", withContext(Dispatchers.Default) { Saver.sharpness(jp) }))
                    withContext(Dispatchers.IO) { LabLog.saveImage("${tag}_phoneauto.jpg", jp) }
                } catch (e: Exception) {
                    log.put("phoneAutoError", Log.getStackTraceString(e))
                } finally {
                    if (wasManual) {
                        _ui.update { it.copy(mode = Mode.MANUAL) }
                        applyModeToPreview()
                    }
                }
            }
            LabLog.shot(log)
        }
    }

    /**
     * Who to keep sharp: the face nearest your tap, else the biggest face, else the tap point /
     * centre. Converted from the portrait preview to the upright photo (phone may be sideways).
     */
    private fun portraitTarget(u: CamUi): Portrait.Target {
        val tap = u.focusPoint?.let { PointF(if (u.front) 1f - it.x else it.x, it.y) }
        val face = if (tap != null) {
            faceBoxes.minByOrNull { (it.cx - tap.x) * (it.cx - tap.x) + (it.cy - tap.y) * (it.cy - tap.y) }
                ?.takeIf { abs(it.cx - tap.x) < 0.15f && abs(it.cy - tap.y) < 0.2f }
        } else faceBoxes.maxByOrNull { it.w * it.h }
        val px = face?.cx ?: tap?.x ?: 0.5f
        val py = face?.cy ?: tap?.y ?: 0.5f
        val (ix, iy) = when (deviceOrientation) {
            90 -> (1f - py) to px
            270 -> py to (1f - px)
            180 -> (1f - px) to (1f - py)
            else -> px to py
        }
        return Portrait.Target(ix, iy, face?.w ?: 0f)
    }

    private fun restorePreview() {
        val s = session ?: return
        val pb = previewBuilder ?: return
        try {
            if (!tapFocusActive) {
                pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                s.capture(pb.build(), previewCb, handler)
                pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            }
        } catch (_: Exception) {}
        repeat()
    }

    private fun jpegOrientation(c: CameraCharacteristics): Int {
        val so = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        var d = deviceOrientation
        if (_ui.value.front) d = -d
        return (so + d + 360) % 360
    }

    // ---------------------------------------------------------------- capabilities

    private fun readCaps(c: CameraCharacteristics): Caps {
        val capsArr = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
        val legacy = level == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
        val manualSensor = !legacy && CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capsArr
        val manualPost = !legacy && CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in capsArr
        val isoR: Range<Int> = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 1600)
        val expR: Range<Long> = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 100_000_000L)
        val maxFrame = c.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: expR.upper
        val ap = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 1.8f
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.5f
        val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: SizeF(5.6f, 4.2f)
        val px = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: Size(4000, 3000)
        val pitch = phys.width / px.width.coerceAtLeast(1)
        val diag = hypot(phys.width, phys.height).coerceAtLeast(1f)
        val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val raw = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in capsArr &&
            (map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true)
        val tone = c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
        val curvePts = if (manualPost && CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE in tone)
            (c.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0) else 0
        val nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
        val edge = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        val ab = c.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES) ?: intArrayOf()
        val faceModes = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) ?: intArrayOf()
        val faceMode = when {
            CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE in faceModes -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE
            CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL in faceModes -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_FULL
            else -> CameraMetadata.STATISTICS_FACE_DETECT_MODE_OFF
        }
        val awb = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList() ?: listOf(CameraMetadata.CONTROL_AWB_MODE_AUTO)
        val compR: Range<Int> = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        val compStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
        val af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val levelName = when (level) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "Legacy"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "Limited"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "Full"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "Level 3"
            else -> "External"
        }
        return Caps(
            manualSensor = manualSensor,
            manualPost = manualPost,
            isoMin = isoR.lower,
            isoMax = isoR.upper,
            expMinNs = expR.lower,
            expMaxNs = min(expR.upper, maxFrame),
            aperture = ap,
            focalMm = focal,
            eqFocalMm = focal * 43.27f / diag,
            pixelPitchMm = pitch,
            hasOis = ois,
            minFocusDiopters = minFocus,
            raw = raw,
            curvePoints = curvePts,
            nrHq = CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in nr,
            edgeHq = CameraMetadata.EDGE_MODE_HIGH_QUALITY in edge,
            edgeOff = CameraMetadata.EDGE_MODE_OFF in edge,
            aberrationHq = CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY in ab,
            tonemapHq = CameraMetadata.TONEMAP_MODE_HIGH_QUALITY in tone,
            faceMode = faceMode,
            awbModes = awb,
            compMin = compR.lower,
            compMax = compR.upper,
            compStep = compStep,
            afContinuous = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE in af,
            maxAfRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0,
            maxAeRegions = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0,
            level = levelName,
        )
    }

    private fun zoomSteps(c: CameraCharacteristics): List<Float> {
        if (Build.VERSION.SDK_INT < 30) return listOf(1f)
        val r = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: return listOf(1f)
        if (r.upper <= 1.01f && r.lower >= 0.99f) return listOf(1f)
        val out = mutableListOf<Float>()
        if (r.lower < 0.95f) out += ((r.lower * 10).roundToInt() / 10f).coerceAtLeast(r.lower)
        out += 1f
        for (z in listOf(2f, 3f, 5f, 10f)) if (z <= r.upper + 0.01f) out += z
        return out.distinct()
    }

    private fun pick43(sizes: Array<Size>?, maxW: Int, largest: Boolean, minW: Int = 0): Size {
        val all = sizes?.toList().orEmpty()
        if (all.isEmpty()) return Size(1280, 960)
        val ok = all.filter { it.width * 3 == it.height * 4 && it.width <= maxW && it.width >= minW }
            .ifEmpty { all.filter { it.width <= maxW && it.width >= minW } }
            .ifEmpty { all }
        return if (largest) ok.maxBy { it.width.toLong() * it.height } else ok.minBy { it.width.toLong() * it.height }
    }

    companion object { private const val TAG = "ProShot" }
}
