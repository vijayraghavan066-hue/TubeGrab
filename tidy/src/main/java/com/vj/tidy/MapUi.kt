package com.vj.tidy

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

private val CardBg = Color(0xFF1B2328)
private val Accent = Color(0xFF4FD1C5)
private val Warn = Color(0xFFFFC857)

/* ----------------------------- Home card ----------------------------- */

@Composable
fun MapCard(vm: TidyVm, onOpen: () -> Unit) {
    val files by vm.fileResult.collectAsState()
    val apps by vm.apps.collectAsState()
    val b = remember(files, apps) { StorageMap.breakdown(files, apps) }
    Card(
        colors = CardDefaults.cardColors(containerColor = CardBg),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("🗺 Storage map", color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Text("›", color = Accent, fontSize = 26.sp)
            }
            Text("${b.used.prettySize()} of ${b.total.prettySize()} used", color = Color.LightGray, fontSize = 13.sp)
            StackBar(b)
            b.parts.take(4).forEach { p -> LegendRow(p, b.used) }
            Text("Tap for apps, every folder and the biggest files", color = Color.Gray, fontSize = 12.sp)
        }
    }
}

@Composable
private fun StackBar(b: Breakdown) {
    Row(Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp)).background(Color(0xFF263038))) {
        b.parts.forEach { p ->
            val w = p.bytes.toFloat() / b.total.coerceAtLeast(1)
            if (w > 0.002f) Box(Modifier.weight(w).fillMaxHeight().background(Color(p.color)))
        }
        val free = (b.total - b.used).toFloat() / b.total.coerceAtLeast(1)
        if (free > 0.002f) Spacer(Modifier.weight(free))
    }
}

@Composable
private fun LegendRow(p: Breakdown.Part, used: Long) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(RoundedCornerShape(3.dp)).background(Color(p.color)))
        Spacer(Modifier.width(8.dp))
        Text("${p.emoji} ${p.label}", color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Text("${p.bytes.prettySize()} · ${pct(p.bytes, used)}", color = Color.LightGray, fontSize = 13.sp)
    }
}

/* ----------------------------- Map screen ----------------------------- */

@Composable
fun StorageMapScreen(vm: TidyVm, filesAllowed: Boolean, usageAllowed: Boolean, onBack: () -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    val path = remember { mutableStateListOf<DirNode>() }

    BackHandler {
        if (tab == 2 && path.size > 1) path.removeAt(path.lastIndex) else onBack()
    }
    LaunchedEffect(usageAllowed) { if (usageAllowed) vm.loadApps() }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 8.dp)) {
            TextButton(onClick = onBack) { Text("‹ Back", fontSize = 16.sp) }
            Text("🗺 Storage map", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        }
        TabRow(selectedTabIndex = tab, containerColor = Color.Transparent) {
            listOf("Overview", "Apps", "Folders", "Biggest").forEachIndexed { i, t ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t, fontSize = 13.sp) })
            }
        }
        Box(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            when (tab) {
                0 -> OverviewTab(vm, filesAllowed, usageAllowed)
                1 -> AppsTab(vm, usageAllowed)
                2 -> FoldersTab(vm, filesAllowed, path)
                else -> BiggestTab(vm, filesAllowed)
            }
        }
    }
}

@Composable
private fun OverviewTab(vm: TidyVm, filesAllowed: Boolean, usageAllowed: Boolean) {
    val ctx = LocalContext.current
    val files by vm.fileResult.collectAsState()
    val apps by vm.apps.collectAsState()
    val b = remember(files, apps) { StorageMap.breakdown(files, apps) }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Spacer(Modifier.height(8.dp))
            Text("${b.used.prettySize()} used · ${(b.total - b.used).prettySize()} free", color = Color.White, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            StackBar(b)
        }
        items(b.parts) { p -> LegendRow(p, b.used) }
        if (!usageAllowed) item {
            NeedPermission(
                "Show how much each app uses",
                "Turn on \"Usage access\" for Phone Tidy. It only lets Android tell us app sizes — it can't read any app's data.",
                "Allow usage access"
            ) { ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
        }
        if (!filesAllowed) item {
            NeedPermission("Map every file and folder", "Needs \"All files access\".", "Allow all files access") { openAllFilesSettings(ctx) }
        }
        item {
            Text(
                "Android system = space used by Android itself and anything no app can measure. Apps' own data (like WhatsApp chats " +
                    "and offline downloads) is counted under Apps.",
                color = Color.Gray, fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun AppsTab(vm: TidyVm, usageAllowed: Boolean) {
    val ctx = LocalContext.current
    val apps by vm.apps.collectAsState()
    var showSystem by remember { mutableStateOf(false) }
    if (!usageAllowed) {
        Column(Modifier.padding(top = 12.dp)) {
            NeedPermission(
                "Show how much each app uses",
                "Turn on \"Usage access\" for Phone Tidy. It only lets Android tell us app sizes — it can't read any app's data.",
                "Allow usage access"
            ) { ctx.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
        }
        return
    }
    val list = apps.filter { showSystem || !it.system }
    val max = list.maxOfOrNull { it.total } ?: 1L
    LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                Text("${list.size} apps · ${list.sumOf { it.total }.prettySize()} · tap one to clear its cache",
                    color = Color.Gray, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { showSystem = !showSystem }) { Text(if (showSystem) "Hide system" else "Show system") }
            }
        }
        items(list, key = { it.pkg }) { a ->
            Column(
                Modifier.fillMaxWidth().clickable {
                    // Android's own app page: Storage → Clear cache / Clear storage
                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${a.pkg}")))
                }.padding(vertical = 6.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(a.label, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(a.total.prettySize(), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                }
                SizeBar(a.total.toFloat() / max)
                Text(
                    "App ${a.app.prettySize()} · Data ${(a.data - a.cache).coerceAtLeast(0).prettySize()} · Cache ${a.cache.prettySize()}",
                    color = Color.Gray, fontSize = 12.sp
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FoldersTab(vm: TidyVm, filesAllowed: Boolean, path: MutableList<DirNode>) {
    val ctx = LocalContext.current
    val files by vm.fileResult.collectAsState()
    val phase by vm.filePhase.collectAsState()
    val r = files
    if (!filesAllowed || r == null) {
        Column(Modifier.padding(top = 12.dp)) {
            if (!filesAllowed) NeedPermission("Map every file and folder", "Needs \"All files access\".", "Allow all files access") { openAllFilesSettings(ctx) }
            else Text(if (phase is Phase.Scanning) (phase as Phase.Scanning).text else "Scan files first", color = Color.LightGray)
        }
        return
    }
    // Start at the top, and go back there if a rescan replaced the tree
    LaunchedEffect(r.tree) { if (path.firstOrNull() !== r.tree) { path.clear(); path.add(r.tree) } }
    if (path.firstOrNull() !== r.tree) return
    val node = path.last()

    LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                path.forEachIndexed { i, d ->
                    Text(
                        if (i == 0) "Internal storage" else d.name,
                        color = if (i == path.lastIndex) Color.White else Accent, fontSize = 14.sp,
                        modifier = Modifier.clickable { while (path.size > i + 1) path.removeAt(path.lastIndex) }
                    )
                    if (i < path.lastIndex) Text("  ›  ", color = Color.Gray)
                }
            }
            Text("${node.size.prettySize()} · ${"%,d".format(node.fileCount)} files", color = Color.Gray, fontSize = 12.sp)
            if (node.locked) Text(
                "🔒 Android doesn't let any app look inside this folder. It holds apps' own data — see the Apps tab for each app's size.",
                color = Warn, fontSize = 13.sp, modifier = Modifier.padding(vertical = 8.dp)
            )
        }
        items(node.dirs, key = { "d:" + it.path }) { d ->
            Column(
                Modifier.fillMaxWidth().clickable { path.add(d) }.padding(vertical = 6.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (d.locked) "🔒" else if (d.hidden) "👻" else "📁", fontSize = 18.sp)
                    Spacer(Modifier.width(8.dp))
                    Text(d.name, color = Color.White, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (d.locked) "locked" else d.size.prettySize(), color = Color.White, fontSize = 14.sp)
                    Text("  ›", color = Accent)
                }
                SizeBar(d.size.toFloat() / node.size.coerceAtLeast(1))
                Text("${pct(d.size, node.size)} · ${"%,d".format(d.fileCount)} files", color = Color.Gray, fontSize = 12.sp)
            }
        }
        items(node.files, key = { "f:" + it.path }) { f ->
            Row(
                Modifier.fillMaxWidth().combinedClickable(onClick = {}, onLongClick = { openFileFromMap(ctx, f.file) }).padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("📄", fontSize = 16.sp)
                Spacer(Modifier.width(8.dp))
                Text(f.name, color = Color.LightGray, fontSize = 14.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(f.size.prettySize(), color = Color.LightGray, fontSize = 13.sp)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BiggestTab(vm: TidyVm, filesAllowed: Boolean) {
    val ctx = LocalContext.current
    val files by vm.fileResult.collectAsState()
    val r = files
    if (!filesAllowed || r == null) {
        Column(Modifier.padding(top = 12.dp)) {
            if (!filesAllowed) NeedPermission("Find the biggest files", "Needs \"All files access\".", "Allow all files access") { openAllFilesSettings(ctx) }
            else Text("Scan files first", color = Color.LightGray)
        }
        return
    }
    val top = remember(r) { r.tree.allFiles().sortedByDescending { it.size }.take(300).toList() }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        item { Text("Top ${top.size} files on the phone · long-press to open", color = Color.Gray, fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp)) }
        items(top, key = { it.path }) { f ->
            Row(
                Modifier.fillMaxWidth().combinedClickable(onClick = {}, onLongClick = { openFileFromMap(ctx, f.file) }).padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(f.name, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text((if (f.hidden) "👻 " else "") + f.folder, color = Color.Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(f.size.prettySize(), color = Color.White, fontSize = 13.sp)
            }
        }
    }
}

/* ----------------------------- Helpers ----------------------------- */

@Composable
private fun NeedPermission(title: String, body: String, button: String, onClick: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = CardBg)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, color = Color.White, fontWeight = FontWeight.Bold)
            Text(body, color = Color.LightGray, fontSize = 13.sp)
            Button(onClick = onClick) { Text(button) }
        }
    }
}

@Composable
private fun SizeBar(fraction: Float) {
    Box(Modifier.fillMaxWidth().padding(vertical = 3.dp).height(5.dp).clip(RoundedCornerShape(3.dp)).background(Color(0xFF263038))) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).fillMaxHeight().background(Accent))
    }
}

private fun pct(part: Long, whole: Long): String {
    if (whole <= 0) return "0%"
    val p = part * 100.0 / whole
    return if (p < 1) "<1%" else String.format(Locale.US, "%.0f%%", p)
}

private fun openFileFromMap(ctx: Context, f: File) {
    runCatching {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }.onFailure { Toast.makeText(ctx, "No app can open this file", Toast.LENGTH_SHORT).show() }
}
