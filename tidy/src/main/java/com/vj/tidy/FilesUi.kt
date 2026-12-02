package com.vj.tidy

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val CardBg = Color(0xFF1B2328)
private val Accent = Color(0xFF4FD1C5)
private val Danger = Color(0xFFE5534B)
private val Warn = Color(0xFFFFC857)

/* ----------------------------- Home section ----------------------------- */

@Composable
fun FilesSection(vm: TidyVm, allowed: Boolean, onOpen: (FileCategory) -> Unit, onBin: () -> Unit) {
    val ctx = LocalContext.current
    val phase by vm.filePhase.collectAsState()
    val result by vm.fileResult.collectAsState()

    Text("📂 All files", fontWeight = FontWeight.Bold, color = Color.White, fontSize = 18.sp)

    if (!allowed) {
        Card(colors = CardDefaults.cardColors(containerColor = CardBg)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Scan every folder, not just photos", fontWeight = FontWeight.Bold, color = Color.White)
                Text(
                    "Finds old APKs, old downloads, big files, duplicate files, WhatsApp voice notes & docs, and empty folders. " +
                        "Needs \"All files access\" — turn on the switch for Phone Tidy on the next screen. Everything stays on this phone.",
                    color = Color.LightGray, fontSize = 14.sp
                )
                Button(onClick = { openAllFilesSettings(ctx) }) { Text("Allow all files access") }
            }
        }
        return
    }

    when (val p = phase) {
        is Phase.Scanning -> Card(colors = CardDefaults.cardColors(containerColor = CardBg)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(p.text, color = Color.White)
                LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
            }
        }
        is Phase.Error -> Text(p.message, color = Danger)
        else -> Unit
    }

    val r = result
    if (r != null) {
        FileCategory.entries.forEach { cat ->
            val count = if (cat == FileCategory.DUP_FILES) r.dupGroups.size else r.items(cat).size
            val size = r.savings(cat)
            val sub = when {
                count == 0 -> "Nothing found"
                cat == FileCategory.EMPTY_FOLDERS -> "$count folders"
                cat == FileCategory.DUP_FILES -> "$count groups · ${size.prettySize()} can be freed"
                else -> "$count files · ${size.prettySize()}"
            }
            NavCard(cat.emoji, cat.title, sub, count > 0) { onOpen(cat) }
        }
        val binSize = r.bin.sumOf { it.size }
        NavCard(
            "♻️", "Phone Tidy recycle bin",
            if (r.bin.isEmpty()) "Empty" else "${r.bin.size} files · ${binSize.prettySize()} · auto-deleted after 30 days",
            r.bin.isNotEmpty(), onBin
        )
    }

    if (phase !is Phase.Scanning) {
        OutlinedButton(onClick = { vm.scanFiles() }, modifier = Modifier.fillMaxWidth()) {
            Text(if (result == null) "Scan all files" else "Rescan files")
        }
    }
}

fun openAllFilesSettings(ctx: Context) {
    runCatching {
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}")))
    }.onFailure {
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
    }
}

@Composable
private fun NavCard(emoji: String, title: String, sub: String, enabled: Boolean, onClick: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardBg),
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(emoji, fontSize = 26.sp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = Color.White, fontWeight = FontWeight.Bold)
                Text(sub, color = if (enabled) Color.LightGray else Color.Gray, fontSize = 13.sp)
            }
            if (enabled) Text("›", color = Accent, fontSize = 28.sp)
        }
    }
}

/* ----------------------------- Review ----------------------------- */

@Composable
fun FileReviewScreen(vm: TidyVm, cat: FileCategory, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val result by vm.fileResult.collectAsState()
    val r = result ?: return
    val list = remember(r, cat) { r.items(cat) }
    val keep = remember(r) { r.keepPaths() }
    val selected = remember(r, cat) {
        mutableStateMapOf<String, Boolean>().apply { list.forEach { put(it.path, cat.preselect && it.path !in keep) } }
    }
    val chosen = list.filter { selected[it.path] == true }
    var confirm by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back", fontSize = 16.sp) }
            Text("${cat.emoji} ${cat.title}", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(cat.help, color = Color.LightGray, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Tap to select · long-press to open", color = Color.Gray, fontSize = 12.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = { list.forEach { selected[it.path] = it.path !in keep || cat != FileCategory.DUP_FILES } }) { Text("All") }
            TextButton(onClick = { list.forEach { selected[it.path] = false } }) { Text("None") }
        }

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (cat == FileCategory.DUP_FILES) {
                r.dupGroups.forEach { g ->
                    item(key = "h:" + g.keep) {
                        Text("${g.items.size} identical copies · ${g.items.first().size.prettySize()} each",
                            color = Color.Gray, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
                    }
                    items(g.items, key = { it.path }) { f ->
                        FileRow(f, selected[f.path] == true, kept = f.path == g.keep) { selected[f.path] = selected[f.path] != true }
                    }
                }
            } else {
                items(list, key = { it.path }) { f ->
                    FileRow(f, selected[f.path] == true, kept = false) { selected[f.path] = selected[f.path] != true }
                }
            }
        }

        Button(
            enabled = chosen.isNotEmpty() && !working,
            onClick = { confirm = true },
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        ) {
            Text(
                when {
                    working -> "Moving…"
                    chosen.isEmpty() -> "Select files to clean up"
                    cat == FileCategory.EMPTY_FOLDERS -> "Remove ${chosen.size} empty folders"
                    else -> "Move ${chosen.size} to recycle bin · ${chosen.sumOf { it.size }.prettySize()}"
                }
            )
        }
    }

    if (confirm) {
        val folders = cat == FileCategory.EMPTY_FOLDERS
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(if (folders) "Remove ${chosen.size} empty folders?" else "Move ${chosen.size} files to the recycle bin?") },
            text = {
                Text(
                    if (folders) "They have no files inside."
                    else "${chosen.sumOf { it.size }.prettySize()} will be freed. You can restore them from Phone Tidy's recycle bin for 30 days."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    working = true
                    val picked = chosen
                    scope.launch {
                        val moved = withContext(Dispatchers.IO) { RecycleBin.trash(ctx, picked) }
                        vm.filesRemoved(moved)
                        working = false
                        val failed = picked.size - moved.size
                        Toast.makeText(ctx, "Moved ${moved.size}" + if (failed > 0) " · $failed couldn't be moved" else "", Toast.LENGTH_SHORT).show()
                    }
                }) { Text(if (folders) "Remove" else "Move", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileRow(f: FileItem, selected: Boolean, kept: Boolean, onToggle: () -> Unit) {
    val ctx = LocalContext.current
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(onClick = onToggle, onLongClick = { openFile(ctx, f.file) })
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = selected, onCheckedChange = { onToggle() })
        Text(iconFor(f), fontSize = 22.sp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(f.name, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${f.folder} · ${date(f.modified)}" + if (kept) " · ✔ kept" else "",
                color = if (kept) Accent else Color.Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        if (f.size > 0) Text(f.size.prettySize(), color = Color.LightGray, fontSize = 13.sp)
    }
}

/* ----------------------------- Recycle bin ----------------------------- */

@Composable
fun BinScreen(vm: TidyVm, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val result by vm.fileResult.collectAsState()
    val bin = result?.bin.orEmpty()
    val selected = remember(bin) { mutableStateMapOf<String, Boolean>() }
    val chosen = bin.filter { selected[it.binPath] == true }
    var confirmDelete by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back", fontSize = 16.sp) }
            Text("♻️ Recycle bin", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        }
        Text("Files you cleaned up. Restore puts them back where they were. Each is deleted for good after 30 days.",
            color = Color.LightGray, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp))
        Row {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { bin.forEach { selected[it.binPath] = true } }) { Text("All") }
            TextButton(onClick = { bin.forEach { selected[it.binPath] = false } }) { Text("None") }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(bin, key = { it.binPath }) { e ->
                Row(
                    Modifier.fillMaxWidth().clickable { selected[e.binPath] = selected[e.binPath] != true }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = selected[e.binPath] == true, onCheckedChange = { selected[e.binPath] = it })
                    Column(Modifier.weight(1f)) {
                        Text(e.name, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${e.daysLeft} days left · was in ${e.original.removePrefix(FileScanner.root.path + "/").substringBeforeLast('/', "")}/",
                            color = Color.Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Text(e.size.prettySize(), color = Color.LightGray, fontSize = 13.sp)
                }
            }
        }
        Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = chosen.isNotEmpty(), modifier = Modifier.weight(1f), onClick = {
                scope.launch {
                    val n = withContext(Dispatchers.IO) { RecycleBin.restore(ctx, chosen) }
                    Toast.makeText(ctx, "Restored $n", Toast.LENGTH_SHORT).show()
                    vm.refreshBin(); vm.scanFiles()
                }
            }) { Text("Restore ${if (chosen.isEmpty()) "" else chosen.size}") }
            OutlinedButton(enabled = chosen.isNotEmpty(), modifier = Modifier.weight(1f), onClick = { confirmDelete = true }) {
                Text("Delete forever", color = if (chosen.isEmpty()) Color.Gray else Danger)
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${chosen.size} files forever?") },
            text = { Text("${chosen.sumOf { it.size }.prettySize()} will be freed. This can't be undone.", color = Warn) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    val picked = chosen
                    scope.launch {
                        withContext(Dispatchers.IO) { RecycleBin.deleteForever(picked) }
                        vm.refreshBin()
                    }
                }) { Text("Delete", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

/* ----------------------------- Helpers ----------------------------- */

private fun iconFor(f: FileItem): String = when {
    f.name.endsWith("/") -> "📁"
    f.ext in FileItem.APK_EXT -> "📦"
    f.ext in FileItem.AUDIO_EXT -> "🎵"
    f.ext in FileItem.VIDEO_EXT -> "🎬"
    f.ext in FileItem.IMAGE_EXT -> "🖼"
    f.ext in FileItem.ARCHIVE_EXT -> "🗜"
    f.ext in FileItem.DOC_EXT -> "📄"
    else -> "📎"
}

private val dateFmt = SimpleDateFormat("MMM d, yyyy", Locale.US)
private fun date(ms: Long) = dateFmt.format(Date(ms))

private fun openFile(ctx: Context, f: File) {
    if (f.isDirectory) return
    runCatching {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        )
    }.onFailure { Toast.makeText(ctx, "No app can open this file", Toast.LENGTH_SHORT).show() }
}
