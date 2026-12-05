package com.vj.proshot

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val Amber = Color(0xFFFFC107)
private val Dim = Color(0xFFB0B0B0)

class MainActivity : ComponentActivity() {
    private lateinit var engine: CameraEngine
    private lateinit var orientation: OrientationEventListener

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        engine = CameraEngine(applicationContext)
        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o != ORIENTATION_UNKNOWN) engine.deviceOrientation = ((o + 45) / 90 * 90) % 360
            }
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Amber, onPrimary = Color.Black)) {
                Root(engine)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        orientation.enable()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) engine.start()
    }

    override fun onPause() {
        orientation.disable()
        engine.stop()
        super.onPause()
    }

    override fun onDestroy() {
        engine.release()
        super.onDestroy()
    }
}

@Composable
private fun Root(engine: CameraEngine) {
    val ctx = LocalContext.current
    var granted by remember {
        mutableStateOf(ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        if (ok) engine.start()
    }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }
    if (!granted) {
        Column(
            Modifier.fillMaxSize().background(Color.Black).padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("📷", fontSize = 48.sp)
            Text("ProShot needs the camera", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(
                "Photos stay on your phone in Pictures/ProShot. Nothing is uploaded.",
                color = Dim, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 12.dp),
            )
            Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
        }
        return
    }
    CameraScreen(engine)
}

@Composable
private fun CameraScreen(engine: CameraEngine) {
    val ui by engine.ui.collectAsState()
    val ctx = LocalContext.current
    var showWhy by remember { mutableStateOf(false) }
    var showGrid by remember { mutableStateOf(true) }
    var showAbout by remember { mutableStateOf(false) }
    val caps = ui.caps

    LaunchedEffect(ui.status) {
        val s = ui.status ?: return@LaunchedEffect
        if (s.endsWith("…")) return@LaunchedEffect
        delay(2500)
        engine.clearStatus()
    }

    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
        // ---- top bar
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Chip("SMART", ui.mode == Mode.SMART) { engine.setMode(Mode.SMART) }
            Spacer(Modifier.width(6.dp))
            Chip("MANUAL", ui.mode == Mode.MANUAL, enabled = caps?.manualSensor == true) { engine.setMode(Mode.MANUAL) }
            Spacer(Modifier.width(14.dp))
            Chip("👤 Portrait", ui.portrait) { engine.togglePortrait() }
            Spacer(Modifier.width(4.dp))
            if (caps?.raw == true) {
                Chip("RAW", ui.raw) { engine.toggleRaw() }
                Spacer(Modifier.width(4.dp))
            }
            if (ui.mode == Mode.SMART) {
                Chip("🏃", ui.forceAction) { engine.toggleAction() }
                Spacer(Modifier.width(4.dp))
            }
            Chip("×3", ui.bestOf3 && !ui.raw, enabled = !ui.raw) { engine.toggleBest() }
            Spacer(Modifier.width(4.dp))
            Chip("#", showGrid) { showGrid = !showGrid }
            Spacer(Modifier.width(4.dp))
            Chip("ⓘ", false) { showAbout = true }
        }

        // ---- preview
        Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f)) {
            AndroidView(
                factory = { c ->
                    TextureView(c).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                engine.surfaceReady(st)
                            }
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                engine.surfaceGone(st)
                                return false // the engine releases it after the camera closes
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            // tap to focus, double tap to go back to auto focus
            Canvas(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { o -> engine.tapFocus(o.x / size.width, o.y / size.height) },
                        onDoubleTap = { engine.resetFocus() },
                    )
                }
            ) {
                if (showGrid) {
                    val c = Color.White.copy(alpha = 0.35f)
                    for (k in 1..2) {
                        drawLine(c, Offset(size.width * k / 3, 0f), Offset(size.width * k / 3, size.height), 1.5f)
                        drawLine(c, Offset(0f, size.height * k / 3), Offset(size.width, size.height * k / 3), 1.5f)
                    }
                }
                // Level guide: line turns green when the phone is straight
                if (showGrid && ui.hasLevel && kotlin.math.abs(ui.pitch) < 45f) {
                    val level = kotlin.math.abs(ui.roll) < 1f
                    val col = if (level) Color(0xFF66BB6A) else Color.White.copy(alpha = 0.8f)
                    val cx = size.width / 2; val cy = size.height / 2
                    val len = size.width * 0.18f
                    val rad = Math.toRadians(-ui.roll.toDouble())
                    val dx = (kotlin.math.cos(rad) * len).toFloat(); val dy = (kotlin.math.sin(rad) * len).toFloat()
                    drawLine(col, Offset(cx - dx, cy - dy), Offset(cx + dx, cy + dy), if (level) 4f else 3f)
                    if (!level) {
                        drawLine(Color.White.copy(alpha = 0.35f), Offset(cx - len, cy), Offset(cx + len, cy), 1.5f)
                    }
                }
                if (ui.portrait) {
                    val tap = ui.focusPoint
                    val front = ui.front
                    fun vx(f: FaceBox) = if (front) 1f - f.cx else f.cx
                    val target = if (tap != null) ui.faces.minByOrNull {
                        (vx(it) - tap.x) * (vx(it) - tap.x) + (it.cy - tap.y) * (it.cy - tap.y)
                    } else ui.faces.maxByOrNull { it.w * it.h }
                    ui.faces.forEach { f ->
                        val chosen = f === target
                        val w = f.w * size.width * 1.2f; val h = f.h * size.height * 1.2f
                        drawRect(
                            if (chosen) Amber else Color.White.copy(alpha = 0.4f),
                            topLeft = Offset(vx(f) * size.width - w / 2, f.cy * size.height - h / 2),
                            size = androidx.compose.ui.geometry.Size(w, h),
                            style = Stroke(if (chosen) 4f else 2f),
                        )
                    }
                }
                ui.focusPoint?.let { p ->
                    drawCircle(Amber, radius = 44f, center = Offset(p.x * size.width, p.y * size.height), style = Stroke(3f))
                }
            }
            // histogram
            ui.histogram?.let { h ->
                Canvas(
                    Modifier.align(Alignment.TopEnd).padding(8.dp).size(96.dp, 44.dp)
                        .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
                ) {
                    val bw = size.width / h.size
                    h.forEachIndexed { i, v ->
                        val bh = v * size.height
                        drawRect(
                            if (i >= h.size - 2 && v > 0.05f) Color(0xFFFF5252) else Color.White.copy(alpha = 0.8f),
                            topLeft = Offset(i * bw, size.height - bh),
                            size = androidx.compose.ui.geometry.Size(bw, bh),
                        )
                    }
                }
            }
            if (ui.hasLevel && ui.pitch > 10f && ui.pitch < 45f) {
                Text(
                    "Pointing up ${ui.pitch.roundToInt()}° · walls and poles will lean. Hold the phone upright (step back or zoom out).",
                    color = Color.White, fontSize = 11.sp,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp)
                        .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp)).padding(5.dp),
                )
            }
            if (ui.focusPoint != null) {
                Text(
                    "AF/AE locked · double-tap to reset",
                    color = Amber, fontSize = 11.sp,
                    modifier = Modifier.align(Alignment.TopStart).padding(8.dp)
                        .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(4.dp)).padding(4.dp),
                )
            }
            ui.status?.let { s ->
                Text(
                    s, color = Color.White, fontSize = 14.sp,
                    modifier = Modifier.align(Alignment.Center)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp)).padding(10.dp),
                )
            }
            if (ui.error != null) {
                Text(
                    ui.error ?: "", color = Color.White, textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center).padding(24.dp)
                        .background(Color(0xCC8B0000), RoundedCornerShape(8.dp)).padding(12.dp),
                )
            }
        }

        // ---- info / controls
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            if (BuildConfig.LAB) LabPanel(ui, engine)
            if (ui.portrait) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Blur", color = Color.White, fontSize = 13.sp, modifier = Modifier.width(40.dp))
                    listOf("Light" to 0.6f, "Medium" to 1f, "Strong" to 1.6f).forEach { (l, v) ->
                        Chip(l, ui.blur == v) { engine.setBlur(v) }
                        Spacer(Modifier.width(6.dp))
                    }
                }
                Text(
                    if (ui.faces.isEmpty()) "Tap the person to keep sharp. Everything else gets blurred."
                    else "Amber box = person kept sharp. Tap someone else to switch.",
                    color = Dim, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            if (ui.mode == Mode.SMART) SmartPanel(ui, showWhy) { showWhy = !showWhy }
            else ManualPanel(ui, engine)

            if (ui.zoomSteps.size > 1) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    ui.zoomSteps.forEach { z ->
                        val label = if (z < 1f) "%.1f×".format(z) else "${z.roundToInt()}×"
                        Chip(label, ui.zoom == z) { engine.setZoom(z) }
                        Spacer(Modifier.width(6.dp))
                    }
                }
            }
        }

        // ---- bottom bar
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(
                Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFF222222))
                    .clickable(enabled = ui.lastUri != null) {
                        ui.lastUri?.let { uri ->
                            try {
                                ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/*")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                            } catch (_: Exception) {}
                        }
                    }
            ) {
                ui.thumb?.let {
                    Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
            }
            Box(
                Modifier.size(78.dp).border(4.dp, Color.White, CircleShape).padding(8.dp).clip(CircleShape)
                    .background(if (ui.busy) Amber else Color.White)
                    .clickable(enabled = !ui.busy && ui.error == null) { engine.shoot() }
            )
            Box(
                Modifier.size(56.dp).clip(CircleShape).background(Color(0xFF222222))
                    .clickable(enabled = !ui.busy) { engine.flip() },
                contentAlignment = Alignment.Center,
            ) { Text("⟲", color = Color.White, fontSize = 26.sp) }
        }
    }

    if (showAbout) AboutDialog(ui) { showAbout = false }
}

@Composable
private fun LabPanel(ui: CamUi, engine: CameraEngine) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var count by remember { mutableStateOf(10) }
    var interval by remember { mutableStateOf(3) }
    var ab by remember { mutableStateOf(true) }
    var note by remember { mutableStateOf("") }
    var sharing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { engine.refreshLab() }
    val lab = ui.lab
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)
            .border(1.dp, Color(0xFF4CAF50), RoundedCornerShape(10.dp)).padding(10.dp)
    ) {
        Text("🧪 Test session", color = Color(0xFF81C784), fontWeight = FontWeight.Bold)
        if (lab.running) {
            Text(
                when {
                    lab.shot == 0 -> "Starting in ${lab.countdown}… aim at the scene"
                    lab.countdown > 0 -> "Shot ${lab.shot}/${lab.total} done · next in ${lab.countdown}s"
                    else -> "Shot ${lab.shot}/${lab.total}…"
                },
                color = Color.White, fontSize = 16.sp, modifier = Modifier.padding(vertical = 6.dp),
            )
            Button(onClick = { engine.stopLab() }) { Text("Stop") }
            return@Column
        }
        androidx.compose.material3.OutlinedTextField(
            value = note, onValueChange = { note = it },
            label = { Text("What are you shooting? (e.g. kids running indoors)") },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Shots", color = Color.White, fontSize = 13.sp, modifier = Modifier.width(56.dp))
            listOf(5, 10, 20, 30).forEach { c -> Chip("$c", count == c) { count = c }; Spacer(Modifier.width(6.dp)) }
        }
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Every", color = Color.White, fontSize = 13.sp, modifier = Modifier.width(56.dp))
            listOf(2, 3, 5, 10).forEach { c -> Chip("${c}s", interval == c) { interval = c }; Spacer(Modifier.width(6.dp)) }
        }
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Chip(if (ab) "✓ Also shoot phone-auto to compare" else "Also shoot phone-auto to compare", ab) { ab = !ab }
        }
        Text(
            "Uses the current mode and chips (Smart/Manual, 👤, 🏃, ×3, zoom). 5 s countdown first.",
            color = Dim, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp),
        )
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { engine.startLab(count, interval, ab, note) }) { Text("▶ Start test") }
            Spacer(Modifier.width(10.dp))
            TextButton(
                enabled = lab.sessions > 0 && !sharing,
                onClick = {
                    sharing = true
                    scope.launch {
                        try {
                            val latest = LabLog.sessions(ctx).firstOrNull() ?: return@launch
                            val zip = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                LabLog.exportZip(ctx, latest)
                            }
                            val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", zip)
                            val send = Intent(Intent.ACTION_SEND).setType("application/zip")
                                .putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            ctx.startActivity(Intent.createChooser(send, "Share test report"))
                        } catch (e: Exception) {
                            android.widget.Toast.makeText(ctx, "Export failed: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                        } finally {
                            sharing = false
                        }
                    }
                },
            ) { Text(if (sharing) "Packing…" else "Share report (${lab.sessions})") }
        }
    }
}

@Composable
private fun SmartPanel(ui: CamUi, showWhy: Boolean, toggleWhy: () -> Unit) {
    val p = ui.plan
    val caps = ui.caps
    Column(Modifier.fillMaxWidth().clickable { toggleWhy() }.padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (p == null) {
            Text(if (ui.opening) "Starting camera…" else "Reading the scene…", color = Dim)
            return@Column
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${p.scene.icon} ${p.scene.label}", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Text(if (showWhy) "hide why ▲" else "why? ▼", color = Amber, fontSize = 13.sp)
        }
        val ev = if (p.evBias != 0f) "  %+.1f EV".format(p.evBias) else ""
        val ap = caps?.let { "  f/%.1f".format(it.aperture) } ?: ""
        Text(
            if (caps?.manualSensor == true) "${SmartPro.shutterLabelNs(p.expNs)}   ISO ${p.iso}$ev$ap"
            else "Auto exposure$ev (this camera has no manual control)",
            color = Amber, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 2.dp),
        )
        p.tip?.let { Text("💡 $it", color = Color(0xFFFFE082), fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
        if (showWhy) {
            p.reasons.forEach { r -> Text("• $r", color = Dim, fontSize = 13.sp, modifier = Modifier.padding(top = 3.dp)) }
        }
    }
}

@Composable
private fun ManualPanel(ui: CamUi, engine: CameraEngine) {
    val caps = ui.caps ?: return
    if (!caps.manualSensor) {
        Text(
            "This camera doesn't allow manual control. Smart Pro will steer its auto mode instead.",
            color = Dim, modifier = Modifier.padding(16.dp),
        )
        return
    }
    val m = ui.manual
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${SmartPro.shutterLabelNs(m.expNs)}   ISO ${m.iso}", color = Amber, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            val meter = ui.meterEv
            Text(
                "Meter %+.1f EV".format(meter),
                color = if (kotlin.math.abs(meter) <= 0.7f) Color(0xFF8BC34A) else Color(0xFFFF8A65), fontSize = 13.sp,
            )
        }
        // ISO (log scale)
        LogSlider("ISO", m.iso.toDouble(), caps.isoMin.toDouble(), caps.isoMax.toDouble()) { v ->
            engine.setManual(m.copy(iso = v.roundToInt()))
        }
        // Shutter (log scale), up to 4 s
        val sMin = maxOf(caps.expMinNs, 125_000L).toDouble()
        val sMax = minOf(caps.expMaxNs, 4_000_000_000L).toDouble()
        LogSlider("Shutter", m.expNs.toDouble().coerceIn(sMin, sMax), sMin, sMax) { v ->
            engine.setManual(m.copy(expNs = v.roundToLong()))
        }
        // Focus
        if (caps.minFocusDiopters > 0f) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Focus", color = Color.White, fontSize = 13.sp, modifier = Modifier.width(56.dp))
                Chip("AF", m.focus < 0f) { engine.setManual(m.copy(focus = if (m.focus < 0f) 0f else -1f)) }
                Spacer(Modifier.width(8.dp))
                Slider(
                    value = if (m.focus < 0f) 0f else m.focus / caps.minFocusDiopters,
                    onValueChange = { engine.setManual(m.copy(focus = it * caps.minFocusDiopters)) },
                    enabled = m.focus >= 0f,
                    colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber),
                    modifier = Modifier.weight(1f),
                )
            }
            if (m.focus >= 0f) Text("∞ far  ←→  close", color = Dim, fontSize = 11.sp, modifier = Modifier.padding(start = 56.dp))
        }
        // White balance presets
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("WB", color = Color.White, fontSize = 13.sp, modifier = Modifier.width(40.dp))
            WbPreset.entries.filter { it.awbMode in caps.awbModes }.forEach { wb ->
                Chip(wb.label, m.wb == wb) { engine.setManual(m.copy(wb = wb)) }
                Spacer(Modifier.width(6.dp))
            }
        }
    }
}

@Composable
private fun LogSlider(label: String, value: Double, min: Double, max: Double, onChange: (Double) -> Unit) {
    val span = ln(max / min).coerceAtLeast(1e-6)
    val pos = (ln(value.coerceIn(min, max) / min) / span).toFloat()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color.White, fontSize = 13.sp, modifier = Modifier.width(56.dp))
        Slider(
            value = pos,
            onValueChange = { p -> onChange(min * (max / min).pow(p.toDouble())) },
            colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(14.dp))
            .background(if (selected) Amber else Color(0xFF262626))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(
            text, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            color = when {
                !enabled -> Color(0xFF555555)
                selected -> Color.Black
                else -> Color.White
            },
        )
    }
}

@Composable
private fun AboutDialog(ui: CamUi, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val up by Updater.state.collectAsState()
    val caps = ui.caps
    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        title = { Text("ProShot ${Updater.currentVersionName(ctx)}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Smart Pro reads light, hand shake, motion, faces and contrast, then sets its own shutter, ISO, colour and processing instead of the phone's default auto.")
                Spacer(Modifier.height(10.dp))
                if (caps != null) {
                    Text("This camera", fontWeight = FontWeight.Bold)
                    Text(
                        "Control level: ${caps.level}\n" +
                            "Manual shutter/ISO: ${if (caps.manualSensor) "yes" else "no"}\n" +
                            "ISO ${caps.isoMin}–${caps.isoMax} · shutter ${SmartPro.shutterLabelNs(caps.expMinNs)}–${SmartPro.shutterLabelNs(caps.expMaxNs)}\n" +
                            "Lens f/%.1f · %.0f mm equiv. · OIS: %s\n".format(caps.aperture, caps.eqFocalMm, if (caps.hasOis) "yes" else "no") +
                            "RAW (DNG): ${if (caps.raw) "yes" else "no"} · Custom colour/tone: ${if (caps.manualPost) "yes" else "no"}",
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                }
                Text("Tips", fontWeight = FontWeight.Bold)
                Text(
                    "• Tap the preview to focus + expose on that spot; double-tap to go back to auto.\n" +
                        "• Tap the scene card to see why each setting was chosen.\n" +
                        "• ×3 shoots a quick burst and keeps the sharpest frame.\n" +
                        "• 👤 Portrait: keeps one person sharp and blurs the background and other people (runs on the phone). The original is saved too.\n" +
                        "• 🏃 Action lock: for kids, pets, sports or cars. Forces a 1/1000 s shutter and fires instantly.\n" +
                        "• Rest the phone on something for night shots: Smart Pro switches to long exposure at base ISO.\n" +
                        "• Photos are saved to Pictures/ProShot. Nothing is uploaded.",
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(12.dp))
                when (val s = up) {
                    is Updater.State.Idle, is Updater.State.UpToDate, is Updater.State.Error -> {
                        if (s is Updater.State.UpToDate) Text("You're on the latest version.", color = Color(0xFF8BC34A))
                        if (s is Updater.State.Error) Text(s.message, color = Color(0xFFFF8A65), fontSize = 12.sp)
                        TextButton(onClick = { scope.launch { Updater.check(ctx, silent = false) } }) { Text("Check for update") }
                    }
                    is Updater.State.Checking -> Text("Checking…")
                    is Updater.State.Available -> TextButton(onClick = { scope.launch { Updater.download(ctx, s.release) } }) {
                        Text("Download build ${s.release.build}")
                    }
                    is Updater.State.Downloading -> Text("Downloading… ${s.percent}%")
                    is Updater.State.ReadyToInstall -> TextButton(onClick = { Updater.install(ctx, s.file) }) { Text("Install update") }
                }
            }
        },
    )
}
