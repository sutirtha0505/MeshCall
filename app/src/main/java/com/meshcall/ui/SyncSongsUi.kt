package com.meshcall.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMade
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.meshcall.music.LibrarySync
import com.meshcall.music.Transfer

/** A phone joined and the song libraries differ: offer to sync everyone. */
@Composable
fun SyncPromptDialog(prompt: LibrarySync.Prompt, onSyncNow: () -> Unit, onLater: () -> Unit) {
    val who = when (prompt.names.size) {
        1 -> prompt.names[0]
        2 -> "${prompt.names[0]} and ${prompt.names[1]}"
        else -> "${prompt.names[0]} and ${prompt.names.size - 1} others"
    }
    AlertDialog(
        onDismissRequest = onLater,
        icon = { Icon(Icons.Rounded.Sync, contentDescription = null) },
        title = { Text("Sync songs?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("$who joined the mesh. Sync so every phone has every song?")
                if (prompt.toReceive > 0) Text("• ${prompt.toReceive} song${if (prompt.toReceive == 1) "" else "s"} will come to this phone")
                if (prompt.toSend > 0) Text("• ${prompt.toSend} song${if (prompt.toSend == 1) "" else "s"} will go from this phone to $who")
                Text(
                    "Every phone in the mesh syncs at once, over Wi-Fi Direct. No internet needed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { Button(onClick = onSyncNow) { Text("Sync Now") } },
        dismissButton = { TextButton(onClick = onLater) { Text("Not now") } },
    )
}

/** Live progress: each song, which phone it's coming from, and what we're sending to whom. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncSheet(
    session: LibrarySync.Session,
    transfers: Map<String, Transfer>,
    art: (String) -> Any?,
    onHide: () -> Unit,
    onStop: () -> Unit,
    onClose: () -> Unit,
) {
    val running = session.phase != LibrarySync.Session.Phase.DONE
    ModalBottomSheet(
        onDismissRequest = if (running) onHide else onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Sync, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Syncing songs", style = MaterialTheme.typography.titleLarge)
                    Text("Started by ${session.startedBy}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.size(12.dp))
            Text(session.status, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Spacer(Modifier.size(6.dp))
            when {
                session.phase == LibrarySync.Session.Phase.PREPARING -> LinearProgressIndicator(Modifier.fillMaxWidth())
                session.items.isNotEmpty() -> {
                    val done = (session.received + session.failed).toFloat() / session.items.size
                    LinearProgressIndicator(progress = { done }, modifier = Modifier.fillMaxWidth())
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (session.items.isNotEmpty()) {
                item(key = "in-h") { SectionLabel("Coming to this phone", Icons.AutoMirrored.Rounded.CallReceived) }
                items(session.items, key = { "in-" + it.song.id }) { item ->
                    IncomingRow(item, transfers[item.song.id], art(item.song.id))
                }
            }
            if (session.sending.isNotEmpty()) {
                item(key = "out-h") { SectionLabel("Sending to other phones", Icons.AutoMirrored.Rounded.CallMade) }
                items(session.sending, key = { "out-" + it.song.id + it.to }) { o ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SongArt(art(o.song.id), size = 40.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(o.song.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            Text("to ${o.to}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (o.done) Icon(Icons.Rounded.CheckCircle, contentDescription = "Sent", tint = MaterialTheme.colorScheme.primary)
                        else CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
        ) {
            if (running) {
                OutlinedButton(onClick = onStop) { Text("Stop") }
                Button(onClick = onHide) { Text("Hide") }
            } else {
                Button(onClick = onClose) { Text("Close") }
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun IncomingRow(item: LibrarySync.Item, transfer: Transfer?, art: Any?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SongArt(art, size = 40.dp, dim = item.state == LibrarySync.Item.State.WAITING)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(item.song.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            val line = when (item.state) {
                LibrarySync.Item.State.WAITING -> "from ${item.from} · waiting"
                LibrarySync.Item.State.RECEIVING -> transfer?.takeIf { it.active }?.note?.let { "from ${item.from} · $it" } ?: "from ${item.from}"
                LibrarySync.Item.State.DONE -> "from ${item.from} · done"
                LibrarySync.Item.State.FAILED -> item.note ?: "failed"
            }
            Text(
                line,
                style = MaterialTheme.typography.bodySmall,
                color = if (item.state == LibrarySync.Item.State.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.state == LibrarySync.Item.State.RECEIVING) {
                Spacer(Modifier.size(4.dp))
                val p = transfer?.progress
                if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
            }
        }
        Spacer(Modifier.width(8.dp))
        when (item.state) {
            LibrarySync.Item.State.WAITING -> Icon(Icons.Rounded.Schedule, contentDescription = "Waiting", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            LibrarySync.Item.State.RECEIVING -> Text(
                transfer?.progress?.let { "${(it * 100).toInt()}%" } ?: "",
                style = MaterialTheme.typography.labelMedium,
            )
            LibrarySync.Item.State.DONE -> Icon(Icons.Rounded.CheckCircle, contentDescription = "Done", tint = MaterialTheme.colorScheme.primary)
            LibrarySync.Item.State.FAILED -> Icon(Icons.Rounded.ErrorOutline, contentDescription = "Failed", tint = MaterialTheme.colorScheme.error)
        }
    }
}

/** While a sync runs with the sheet hidden. */
@Composable
fun SyncBanner(session: LibrarySync.Session, onShow: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onShow),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(12.dp))
            Text(
                "Syncing songs · ${session.status}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("Show", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}
