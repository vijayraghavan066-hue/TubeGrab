package com.vj.tidy

import android.widget.Toast
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val CardBg = Color(0xFF1B2328)
private val Accent = Color(0xFF4FD1C5)
private val Danger = Color(0xFFE5534B)

/* ----------------------------- Home section ----------------------------- */

@Composable
fun CloudSection(vm: TidyVm, filesAllowed: Boolean, onSetup: () -> Unit, onReview: () -> Unit) {
    val ctx = LocalContext.current
    val accounts by CloudAccounts.list.collectAsState()
    val phase by vm.cloudPhase.collectAsState()
    val matches by vm.cloudMatches.collectAsState()
    var removing by remember { mutableStateOf<CloudAccount?>(null) }
    val clientSet = remember(accounts) { GoogleClient.isSet(ctx) }

    Text("☁️ Already in the cloud", fontWeight = FontWeight.Bold, color = Color.White, fontSize = 18.sp)
    Text(
        "Finds phone files that already exist, byte-for-byte, in your cloud accounts — so you can delete the phone copy. " +
            "Read-only: nothing in your cloud accounts is ever changed.",
        color = Color.LightGray, fontSize = 13.sp
    )

    if (!clientSet) {
        Card(colors = CardDefaults.cardColors(containerColor = CardBg)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("One-time setup", color = Color.White, fontWeight = FontWeight.Bold)
                Text("Paste the Google Client ID and secret from your own Google Cloud project.", color = Color.LightGray, fontSize = 13.sp)
                Button(onClick = onSetup) { Text("Set up Google connection") }
            }
        }
        return
    }

    accounts.forEach { a ->
        Card(colors = CardDefaults.cardColors(containerColor = CardBg), modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Google Drive · ${a.email}", color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (a.lastIndexed == 0L) "Not checked yet"
                        else "${"%,d".format(a.fileCount)} files · checked ${dateFmt.format(Date(a.lastIndexed))}",
                        color = Color.Gray, fontSize = 12.sp
                    )
                }
                TextButton(onClick = { removing = a }) { Text("Remove", color = Danger) }
            }
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { vm.addGoogle() }, enabled = phase !is Phase.Scanning, modifier = Modifier.weight(1f)) {
            Text("+ Google account")
        }
        TextButton(onClick = onSetup) { Text("Setup") }
    }

    when (val p = phase) {
        is Phase.Scanning -> {
            Text(p.text, color = Color.White, fontSize = 13.sp)
            LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
        }
        is Phase.Error -> Text(p.message, color = Danger, fontSize = 13.sp)
        else -> Unit
    }

    if (accounts.isNotEmpty()) {
        if (!filesAllowed) {
            Text("Turn on \"All files access\" above so phone files can be compared.", color = Color.Gray, fontSize = 13.sp)
        } else if (phase !is Phase.Scanning) {
            Button(onClick = { vm.checkClouds() }, modifier = Modifier.fillMaxWidth()) {
                Text(if (matches == null) "Compare phone with cloud" else "Compare again")
            }
        }
    }

    matches?.let { m ->
        Card(
            colors = CardDefaults.cardColors(containerColor = CardBg),
            modifier = Modifier.fillMaxWidth().clickable(enabled = m.isNotEmpty(), onClick = onReview)
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("🔗", fontSize = 26.sp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Phone files already in the cloud", color = Color.White, fontWeight = FontWeight.Bold)
                    Text(
                        if (m.isEmpty()) "None found" else "${m.size} files · ${m.sumOf { it.file.size }.prettySize()} could be freed",
                        color = Color.LightGray, fontSize = 13.sp
                    )
                }
                if (m.isNotEmpty()) Text("›", color = Accent, fontSize = 28.sp)
            }
        }
    }

    removing?.let { a ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${a.email}?") },
            text = { Text("Phone Tidy forgets this account and its file list. To fully revoke access, also remove \"Phone Tidy\" at myaccount.google.com → Security → Third-party connections.") },
            confirmButton = { TextButton(onClick = { CloudAccounts.remove(ctx, a); vm.clearCloudMatches(); removing = null }) { Text("Remove", color = Danger) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
}

private val dateFmt = SimpleDateFormat("MMM d", Locale.US)

/* ----------------------------- Setup ----------------------------- */

@Composable
fun CloudSetupScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var id by remember { mutableStateOf(GoogleClient.id(ctx)) }
    var secret by remember { mutableStateOf(GoogleClient.secret(ctx)) }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(onClick = onBack) { Text("‹ Back", fontSize = 16.sp) }
        Text("Google connection setup", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 20.sp)
        Text(
            "Phone Tidy signs in with your own Google Cloud project, so no one else's server is involved. " +
                "Create an OAuth client of type \"Desktop app\" and paste its Client ID and Client secret here. " +
                "They're stored encrypted on this phone only.",
            color = Color.LightGray, fontSize = 14.sp
        )
        OutlinedTextField(
            value = id, onValueChange = { id = it.trim() }, label = { Text("Client ID") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii)
        )
        OutlinedTextField(
            value = secret, onValueChange = { secret = it.trim() }, label = { Text("Client secret") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth()
        )
        Button(
            enabled = id.endsWith(".apps.googleusercontent.com") && secret.isNotBlank(),
            onClick = {
                GoogleClient.set(ctx, id, secret)
                Toast.makeText(ctx, "Saved", Toast.LENGTH_SHORT).show()
                CloudAccounts.load(ctx)
                onBack()
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Save") }
        if (id.isNotBlank() && !id.endsWith(".apps.googleusercontent.com")) {
            Text("The Client ID ends with .apps.googleusercontent.com", color = Danger, fontSize = 13.sp)
        }
    }
}

/* ----------------------------- Review ----------------------------- */

@Composable
fun CloudReviewScreen(vm: TidyVm, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val matches by vm.cloudMatches.collectAsState()
    val list = matches.orEmpty()
    val selected = remember(list) { mutableStateMapOf<String, Boolean>() }
    val chosen = list.filter { selected[it.file.path] == true }
    var confirm by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back", fontSize = 16.sp) }
            Text("🔗 Already in the cloud", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 17.sp)
        }
        Text(
            "Each of these phone files has an identical copy (same fingerprint) in the cloud places listed under it. " +
                "Nothing is selected — pick what you want off the phone. Cloud copies are not touched.",
            color = Color.LightGray, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp)
        )
        Row {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { list.forEach { selected[it.file.path] = true } }) { Text("All") }
            TextButton(onClick = { list.forEach { selected[it.file.path] = false } }) { Text("None") }
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(list, key = { it.file.path }) { m ->
                Row(
                    Modifier.fillMaxWidth().clickable { selected[m.file.path] = selected[m.file.path] != true }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Checkbox(checked = selected[m.file.path] == true, onCheckedChange = { selected[m.file.path] = it })
                    Column(Modifier.weight(1f)) {
                        Row {
                            Text(m.file.name, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Text(m.file.size.prettySize(), color = Color.LightGray, fontSize = 13.sp)
                        }
                        Text("📱 ${m.file.folder}", color = Color.Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        m.locs.take(4).forEach { l ->
                            Text("☁️ ${l.label} · ${l.email} · ${l.path}", color = Accent, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (m.locs.size > 4) Text("+ ${m.locs.size - 4} more copies", color = Accent, fontSize = 12.sp)
                    }
                }
            }
        }
        Button(
            enabled = chosen.isNotEmpty() && !working,
            onClick = { confirm = true },
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
        ) {
            Text(if (chosen.isEmpty()) "Select phone files to remove" else "Move ${chosen.size} to recycle bin · ${chosen.sumOf { it.file.size }.prettySize()}")
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Remove ${chosen.size} files from the phone?") },
            text = { Text("They stay safe in your cloud accounts. The phone copies go to Phone Tidy's recycle bin for 30 days.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    working = true
                    val picked = chosen.map { it.file }
                    scope.launch {
                        val moved = withContext(Dispatchers.IO) { RecycleBin.trash(ctx, picked) }
                        vm.filesRemoved(moved)
                        vm.cloudRemoved(moved)
                        working = false
                        Toast.makeText(ctx, "Moved ${moved.size}", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Move", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}
