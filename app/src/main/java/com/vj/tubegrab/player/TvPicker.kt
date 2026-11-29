package com.vj.tubegrab.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.mediarouter.media.MediaRouter

/** "Play on TV" device list: Chromecasts / Google TVs found on this Wi-Fi. */
@Composable
fun TvPicker() {
    if (!TvCast.showPicker) return
    val context = LocalContext.current
    val router = remember { MediaRouter.getInstance(context) }
    val selector = remember { TvCast.context(context)?.mergedSelector }
    var routes by remember { mutableStateOf<List<MediaRouter.RouteInfo>>(emptyList()) }

    DisposableEffect(router, selector) {
        fun refresh() {
            routes = if (selector == null) emptyList()
            else router.routes.filter { !it.isDefault && it.isEnabled && it.matchesSelector(selector) }
        }
        val cb = object : MediaRouter.Callback() {
            override fun onRouteAdded(r: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
            override fun onRouteRemoved(r: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
            override fun onRouteChanged(r: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        }
        if (selector != null) router.addCallback(selector, cb, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        refresh()
        onDispose { router.removeCallback(cb) }
    }

    AlertDialog(
        onDismissRequest = { TvCast.cancelPicker() },
        title = { Text("Play on TV") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                when {
                    selector == null -> Text("This phone doesn't have Google Play services, so it can't cast.")
                    routes.isEmpty() -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Looking for Chromecast / Google TV on your Wi-Fi…")
                    }
                    else -> routes.forEach { r ->
                        TextButton(
                            onClick = { router.selectRoute(r) ; TvCast.showPicker = false },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("📺  " + r.name, modifier = Modifier.fillMaxWidth()) }
                    }
                }
                Spacer(Modifier.size(8.dp))
                Text(
                    "Phone and TV must be on the same Wi-Fi.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = { TvCast.cancelPicker() }) { Text("Cancel") } },
    )
}
