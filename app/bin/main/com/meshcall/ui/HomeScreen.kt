package com.meshcall.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.LocationOff
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.meshcall.core.Protocol
import com.meshcall.mesh.LinkKind
import com.meshcall.mesh.MeshNode
import com.meshcall.core.Radios
import com.meshcall.core.KnownDevice
import com.meshcall.ble.Peer
import android.text.format.DateUtils
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    myName: String,
    myId: String,
    peers: List<MeshNode>,
    connecting: List<Peer>,
    history: List<KnownDevice>,
    radios: Radios,
    discovering: Boolean,
    onCall: (MeshNode) -> Unit,
    onCallGroup: (List<MeshNode>) -> Unit,
    onRename: (String) -> Unit,
    onEnableBluetooth: () -> Unit,
    onEnableWifi: () -> Unit,
    onEnableLocation: () -> Unit,
    onRescan: () -> Unit,
    onForget: (String) -> Unit,
    onClearHistory: () -> Unit,
) {
    var renaming by rememberSaveable { mutableStateOf(false) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    val maxPick = Protocol.MAX_PARTICIPANTS - 1
    val picked = peers.filter { it.idHex in selected } // people who left the mesh drop out of the selection
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val reachableIds = peers.map { it.idHex }.toSet()
    // Seen over Bluetooth in the last 10 s but not linked into the mesh yet.
    val pending = connecting.filter { it.id !in reachableIds }
    val nearbyIds = reachableIds + pending.map { it.id }
    val previous = history.filter { it.id !in nearbyIds }
    var confirmClear by remember { mutableStateOf(false) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            now = System.currentTimeMillis()
        }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text("MeshCall") },
                scrollBehavior = scrollBehavior,
            )
        },
        floatingActionButton = {
            if (selecting && picked.isNotEmpty()) {
                ExtendedFloatingActionButton(
                    onClick = {
                        onCallGroup(picked)
                        selecting = false
                        selected = emptyList()
                    },
                    icon = { Icon(Icons.Rounded.Call, contentDescription = null) },
                    text = { Text(if (picked.size == 1) "Call ${picked[0].name}" else "Call ${picked.size} people") },
                    expanded = true,
                )
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 4.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "me") { MyCard(myName, myId, radios.ready && discovering) { renaming = true } }

            if (!radios.bluetoothOn) item(key = "bt") {
                RadioWarning(Icons.Rounded.BluetoothDisabled, "Bluetooth is off", "The mesh runs on Bluetooth: it finds people and carries calls hop by hop.", "Turn on", onEnableBluetooth)
            }
            if (radios.locationMissing) item(key = "location") {
                RadioWarning(
                    Icons.Rounded.LocationOff, "Location is off",
                    if (radios.bleNeedsLocation) "On this Android version Bluetooth can't find anyone with Location off. Nothing is tracked or sent."
                    else "On this Android version the Wi-Fi fast lane only works with Location on. Calls still work over Bluetooth.",
                    "Turn on", onEnableLocation,
                )
            }
            if (!radios.wifiOn) item(key = "wifi") {
                RadioWarning(Icons.Rounded.WifiOff, "Wi-Fi is off", "Calls still work over the Bluetooth mesh. Wi-Fi adds a faster, clearer lane. No router needed.", "Open Wi-Fi", onEnableWifi)
            }

            item(key = "header") {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 8.dp, start = 4.dp),
                ) {
                    Text("Nearby", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.width(8.dp))
                    if (discovering) ScanningDot()
                    if (!selecting) {
                        IconButton(onClick = onRescan, enabled = discovering, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Scan again", modifier = Modifier.size(20.dp))
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    if (selecting) {
                        Text("${picked.size}/$maxPick", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = { selecting = false; selected = emptyList() }) { Text("Cancel") }
                    } else if (peers.isNotEmpty()) {
                        Text("${peers.size} reachable", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (peers.size >= 2) {
                            TextButton(onClick = { selecting = true }, enabled = radios.ready) {
                                Icon(Icons.Rounded.Groups, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Group call")
                            }
                        }
                    }
                }
            }
            if (selecting) item(key = "pick-hint") {
                Text(
                    "Pick up to $maxPick people. Every phone relays for the others, so anyone who loses signal is back as soon as they're near any phone in the mesh.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            if (discovering && !selecting) item(key = "scan-hint") {
                Text(
                    "Scans every 10 s. Phones not heard from for 10 s leave this list.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            if (peers.isEmpty() && pending.isEmpty()) {
                item(key = "empty") { EmptyNearby(discovering) }
            } else {
                items(peers, key = { it.id }) { peer ->
                    val checked = peer.idHex in selected
                    PeerRow(
                        peer,
                        enabled = radios.ready,
                        selecting = selecting,
                        checked = checked,
                        canCheckMore = picked.size < maxPick,
                        onCall = { onCall(peer) },
                        onToggle = { selected = if (checked) selected - peer.idHex else selected + peer.idHex },
                    )
                }
                items(pending, key = { "c-" + it.id }) { p -> ConnectingRow(p) }
            }

            if (previous.isNotEmpty() && !selecting) {
                item(key = "prev-header") {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 16.dp, start = 4.dp)) {
                        Text("Previously connected", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { confirmClear = true }) { Text("Clear") }
                    }
                }
                items(previous, key = { "h-" + it.id }) { d -> PreviousRow(d, now) { onForget(d.id) } }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear the list?") },
            text = { Text("Forgets every phone you've connected to before. They come back the next time they're nearby.") },
            confirmButton = { TextButton(onClick = { onClearHistory(); confirmClear = false }) { Text("Clear") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }

    if (renaming) RenameDialog(myName, onDismiss = { renaming = false }) {
        onRename(it)
        renaming = false
    }
}

@Composable
private fun MyCard(name: String, id: String, live: Boolean, onEdit: () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(name, id, size = 56.dp)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleLarge)
                Text(
                    if (live) "In the mesh · relaying · ID ${id.take(4).uppercase()}" else "Not in the mesh",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (live) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onEdit) { Icon(Icons.Rounded.Edit, contentDescription = "Change name") }
        }
    }
}

@Composable
private fun RadioWarning(icon: ImageVector, title: String, body: String, action: String, onAction: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(body, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(onClick = onAction) { Text(action) }
        }
    }
}

@Composable
private fun PeerRow(
    peer: MeshNode,
    enabled: Boolean,
    selecting: Boolean,
    checked: Boolean,
    canCheckMore: Boolean,
    onCall: () -> Unit,
    onToggle: () -> Unit,
) {
    val routeIcon = when {
        peer.hops > 1 -> Icons.Rounded.Hub
        peer.link == LinkKind.WIFI -> Icons.Rounded.Wifi
        else -> Icons.Rounded.Bluetooth
    }
    val toggleEnabled = selecting && (checked || canCheckMore)
    Card(
        onClick = onToggle,
        enabled = toggleEnabled,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (checked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            disabledContentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Transparent),
            leadingContent = { Avatar(peer.name, peer.idHex) },
            headlineContent = { Text(peer.name, style = MaterialTheme.typography.titleMedium) },
            supportingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(routeIcon, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(peer.route)
                }
            },
            trailingContent = {
                if (selecting) {
                    Checkbox(checked = checked, onCheckedChange = { onToggle() }, enabled = toggleEnabled)
                } else {
                    FilledIconButton(
                        onClick = onCall,
                        enabled = enabled,
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(),
                        modifier = Modifier.size(48.dp),
                    ) { Icon(Icons.Rounded.Call, contentDescription = "Call ${peer.name}") }
                }
            },
        )
    }
}

/** Advertising nearby, but no mesh link yet (a second or two normally). Can't be called until it's linked. */
@Composable
private fun ConnectingRow(peer: Peer) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Transparent),
            leadingContent = { Avatar(peer.name, peer.id) },
            headlineContent = { Text(peer.name, style = MaterialTheme.typography.titleMedium) },
            supportingContent = { Text("Connecting… · ${signalLabel(peer.rssi)}") },
            trailingContent = { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) },
        )
    }
}

@Composable
private fun PreviousRow(d: KnownDevice, now: Long, onForget: () -> Unit) {
    val seen = if (now - d.lastSeen < 60_000) "Just now"
    else DateUtils.getRelativeTimeSpanString(d.lastSeen, now, DateUtils.MINUTE_IN_MILLIS).toString()
    val calls = when (d.calls) {
        0 -> null
        1 -> "1 call"
        else -> "${d.calls} calls"
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Transparent),
            leadingContent = { Avatar(d.name, d.id, modifier = Modifier.alpha(0.55f)) },
            headlineContent = { Text(d.name, color = MaterialTheme.colorScheme.onSurfaceVariant) },
            supportingContent = { Text(listOfNotNull("Last seen ${seen.replaceFirstChar { it.lowercase() }}", calls).joinToString(" · ")) },
            trailingContent = {
                IconButton(onClick = onForget) { Icon(Icons.Rounded.Close, contentDescription = "Forget ${d.name}") }
            },
        )
    }
}

@Composable
private fun EmptyNearby(discovering: Boolean) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 48.dp, horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            if (discovering) Icons.Rounded.Radar else Icons.Rounded.Bluetooth,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            if (discovering) "Looking for nearby phones…" else "Discovery is paused",
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "Open MeshCall on another phone within Bluetooth range. Phones further away show up too, once someone in between joins the mesh.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ScanningDot() {
    val t = rememberInfiniteTransition(label = "scan")
    val a by t.animateFloat(
        initialValue = 0.25f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Reverse),
        label = "alpha",
    )
    Box(
        Modifier
            .size(8.dp)
            .alpha(a)
            .background(MaterialTheme.colorScheme.primary, CircleShape),
    )
}

@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Your name") },
        text = {
            Column {
                Text(
                    "Shown to nearby phones. Keep it short, only the first ~20 bytes are broadcast.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(24) },
                    singleLine = true,
                    label = { Text("Name") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }, enabled = text.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
