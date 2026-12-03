package com.meshcall.ui

import android.os.SystemClock
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Headset
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.SignalWifiStatusbarConnectedNoInternet4
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.meshcall.mesh.MeshNode
import com.meshcall.audio.AudioRoute
import com.meshcall.call.CallState
import com.meshcall.call.CallStats
import com.meshcall.call.Participant
import com.meshcall.call.callTitle
import com.meshcall.core.Protocol
import com.meshcall.ui.theme.CallColors
import kotlinx.coroutines.delay

@Composable
fun CallScreen(
    state: CallState,
    stats: CallStats?,
    nearby: List<MeshNode>,
    onAccept: () -> Unit,
    onReject: () -> Unit,
    onHangUp: () -> Unit,
    onToggleMute: () -> Unit,
    audioRoutes: List<AudioRoute>,
    audioRoute: AudioRoute?,
    onSelectAudioRoute: (String) -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onAddPeople: (List<MeshNode>) -> Unit,
) {
    val participants = when (state) {
        is CallState.Outgoing -> state.participants
        is CallState.Active -> state.participants
        else -> emptyList()
    }
    val isGroup = participants.size >= 2 || state is CallState.Incoming && state.others.isNotEmpty()
    val (name, seed) = when (state) {
        is CallState.Outgoing, is CallState.Active ->
            if (participants.size == 1) participants[0].name to participants[0].id else participants.callTitle() to "group"
        is CallState.Incoming -> state.from.name to state.from.id
        is CallState.Ended -> (state.peer?.name ?: "MeshCall") to (state.peer?.id ?: "ended")
        CallState.Idle -> "" to ""
    }
    var adding by remember { mutableStateOf(false) }
    var pickingAudio by remember { mutableStateOf(false) }

    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.surface),
                    )
                )
                .systemBarsPadding()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.fillMaxWidth().weight(1f).padding(top = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    when (state) {
                        is CallState.Incoming -> if (isGroup) "Incoming group call" else "Incoming offline call"
                        is CallState.Outgoing -> if (isGroup) "Outgoing group call" else "Outgoing call"
                        is CallState.Active -> (if (isGroup) "Group call · " else "") + if (state.wifiBoost) "Mesh + Wi-Fi" else "Bluetooth mesh"
                        else -> "MeshCall"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(Modifier.height(24.dp))
                val pulsing = state is CallState.Incoming || state is CallState.Outgoing
                val avatarSize = if (participants.size >= 2) 96.dp else 128.dp
                if (participants.size >= 2) {
                    GroupAvatar(avatarSize, pulsing)
                } else {
                    PulsingAvatar(name, seed, avatarSize, pulsing)
                }
                Spacer(Modifier.height(20.dp))
                Text(name, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
                if (state is CallState.Incoming && (state.others.isNotEmpty() || state.rejoin)) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        when {
                            state.rejoin -> "Calling you back into the call"
                            else -> "with ${state.others.joinToString()}"
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(Modifier.height(8.dp))
                StatusLine(state)
                if (state is CallState.Active && state.cutOff) {
                    Spacer(Modifier.height(12.dp))
                    ReconnectingBanner()
                }
                val notice = (state as? CallState.Active)?.notice
                if (notice != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(notice, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, textAlign = TextAlign.Center)
                }
                if (state is CallState.Active && stats != null && !state.cutOff) {
                    Spacer(Modifier.height(12.dp))
                    AssistChip(
                        onClick = {},
                        label = {
                            Text("Loss %.1f%% · FEC %d · buffer %d ms".format(stats.lossPercent, stats.recoveredFec, stats.bufferMs))
                        },
                        colors = AssistChipDefaults.assistChipColors(),
                    )
                }
                if (state is CallState.Outgoing && state.phase != CallState.Outgoing.Phase.RINGING) {
                    Spacer(Modifier.height(20.dp))
                    LinearProgressIndicator(modifier = Modifier.size(width = 160.dp, height = 4.dp))
                }
                if (participants.size >= 2) {
                    Spacer(Modifier.height(16.dp))
                    LazyColumn(
                        Modifier.fillMaxWidth().weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(participants, key = { it.id }) { ParticipantRow(it) }
                    }
                }
            }

            Box(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 16.dp)) {
                when (state) {
                    is CallState.Incoming -> Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        RoundAction(Icons.Rounded.CallEnd, "Decline", CallColors.hangUp, onReject)
                        RoundAction(Icons.Rounded.Call, "Answer", CallColors.answer, onAccept)
                    }
                    is CallState.Outgoing -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        RoundAction(Icons.Rounded.CallEnd, "Cancel", CallColors.hangUp, onHangUp)
                    }
                    is CallState.Active -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            ToggleAction(
                                checked = state.muted,
                                icon = if (state.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                                label = if (state.muted) "Unmute" else "Mute",
                                onToggle = onToggleMute,
                            )
                            ToggleAction(
                                checked = audioRoute != null && audioRoute.type != AudioRoute.Type.EARPIECE,
                                icon = audioRoute.icon(),
                                label = audioRoute?.name ?: "Audio",
                                onToggle = {
                                    // Just phone + speaker: flip like a dialer. Anything more: show the list.
                                    val simple = audioRoutes.size <= 2 && audioRoutes.none { it.isHeadset }
                                    val other = audioRoutes.firstOrNull { it.key != audioRoute?.key }
                                    if (simple && other != null) onSelectAudioRoute(other.key) else pickingAudio = true
                                },
                            )
                            PlainAction(
                                icon = Icons.Rounded.PersonAdd,
                                label = "Add",
                                enabled = participants.size < Protocol.MAX_PARTICIPANTS - 1 && !state.cutOff,
                                onClick = { adding = true },
                            )
                        }
                        Spacer(Modifier.height(28.dp))
                        RoundAction(Icons.Rounded.CallEnd, if (isGroup) "Leave" else "Hang up", CallColors.hangUp, onHangUp)
                    }
                    else -> Unit
                }
            }
        }
    }

    if (pickingAudio && state is CallState.Active) {
        AudioRouteSheet(
            routes = audioRoutes,
            current = audioRoute,
            onSelect = {
                onSelectAudioRoute(it)
                pickingAudio = false
            },
            onOpenBluetoothSettings = onOpenBluetoothSettings,
            onDismiss = { pickingAudio = false },
        )
    }

    if (adding && state is CallState.Active) {
        val inCall = participants.map { it.id }.toSet()
        AddPeopleDialog(
            candidates = nearby.filter { it.idHex !in inCall },
            maxPick = Protocol.MAX_PARTICIPANTS - 1 - participants.size,
            onDismiss = { adding = false },
            onAdd = {
                onAddPeople(it)
                adding = false
            },
        )
    }
}

@Composable
private fun StatusLine(state: CallState) {
    val single = (state as? CallState.Active)?.participants?.singleOrNull()
    val text = when (state) {
        is CallState.Outgoing -> when (state.phase) {
            CallState.Outgoing.Phase.CALLING -> "Calling through the mesh…"
            CallState.Outgoing.Phase.RINGING -> "Ringing…"
        }
        is CallState.Incoming -> "Ringing"
        is CallState.Active -> {
            var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(state.startedAtElapsed) {
                while (true) {
                    now = SystemClock.elapsedRealtime()
                    delay(500)
                }
            }
            val duration = formatDuration((now - state.startedAtElapsed).coerceAtLeast(0) / 1000)
            when {
                state.participants.isEmpty() -> "$duration · waiting for people"
                single?.status == Participant.Status.RECONNECTING -> "$duration · ${single.name} lost signal, waiting for them"
                else -> duration
            }
        }
        is CallState.Ended -> state.reason
        CallState.Idle -> ""
    }
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        color = if (state is CallState.Ended) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun ReconnectingBanner() {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.SignalWifiStatusbarConnectedNoInternet4, contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Nobody in range", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Move towards anyone in the mesh, in the call or not. You're back as soon as any phone can relay for you.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ParticipantRow(p: Participant) {
    val (label, color) = when (p.status) {
        Participant.Status.CALLING -> "Calling…" to MaterialTheme.colorScheme.onSurfaceVariant
        Participant.Status.RINGING -> "Ringing…" to MaterialTheme.colorScheme.onSurfaceVariant
        Participant.Status.CONNECTED -> (p.route ?: "Connected") to MaterialTheme.colorScheme.primary
        Participant.Status.RECONNECTING -> "Lost signal · back when in range" to MaterialTheme.colorScheme.error
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.7f)),
        modifier = Modifier.fillMaxWidth().alpha(if (p.status == Participant.Status.CONNECTED) 1f else 0.7f),
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Transparent),
            leadingContent = { Avatar(p.name, p.id, size = 40.dp) },
            headlineContent = { Text(p.name, style = MaterialTheme.typography.titleSmall) },
            supportingContent = { Text(label, color = color, style = MaterialTheme.typography.bodySmall) },
        )
    }
}

private fun AudioRoute?.icon(): ImageVector = when (this?.type) {
    AudioRoute.Type.SPEAKER -> Icons.AutoMirrored.Rounded.VolumeUp
    AudioRoute.Type.WIRED -> Icons.Rounded.Headset
    AudioRoute.Type.USB -> Icons.Rounded.Usb
    AudioRoute.Type.BLUETOOTH -> Icons.Rounded.BluetoothAudio
    AudioRoute.Type.HEARING_AID -> Icons.Rounded.Hearing
    AudioRoute.Type.EARPIECE, null -> Icons.Rounded.PhoneInTalk
}

private fun AudioRoute.kind(): String = when (type) {
    AudioRoute.Type.EARPIECE -> "Earpiece"
    AudioRoute.Type.SPEAKER -> "Loudspeaker"
    AudioRoute.Type.WIRED -> "Wired"
    AudioRoute.Type.USB -> "USB"
    AudioRoute.Type.BLUETOOTH -> "Bluetooth"
    AudioRoute.Type.HEARING_AID -> "Hearing aid"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioRouteSheet(
    routes: List<AudioRoute>,
    current: AudioRoute?,
    onSelect: (String) -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Text(
                "Audio",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            routes.forEach { r ->
                val selected = r.key == current?.key
                ListItem(
                    colors = ListItemDefaults.colors(
                        containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else Transparent,
                    ),
                    leadingContent = { Icon(r.icon(), contentDescription = null) },
                    headlineContent = { Text(r.name) },
                    supportingContent = { Text(r.kind()) },
                    trailingContent = { if (selected) Icon(Icons.Rounded.Check, contentDescription = "In use") },
                    modifier = Modifier.clickable { onSelect(r.key) },
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Bluetooth headsets, earbuds, car kits and hearing aids show up here once they're connected to this phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            TextButton(onClick = onOpenBluetoothSettings, modifier = Modifier.padding(horizontal = 12.dp)) {
                Text("Pair a Bluetooth device")
            }
        }
    }
}

@Composable
private fun AddPeopleDialog(candidates: List<MeshNode>, maxPick: Int, onDismiss: () -> Unit, onAdd: (List<MeshNode>) -> Unit) {
    var picked by remember { mutableStateOf(setOf<String>()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to call") },
        text = {
            if (candidates.isEmpty()) {
                Text("Nobody else in the mesh right now. Phones show up here once they, or someone between you, are in Bluetooth range.")
            } else {
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(candidates, key = { it.id }) { peer ->
                        val checked = peer.idHex in picked
                        val enabled = checked || picked.size < maxPick
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Transparent),
                            leadingContent = { Avatar(peer.name, peer.idHex, size = 36.dp) },
                            headlineContent = { Text(peer.name) },
                            supportingContent = { Text(peer.route) },
                            trailingContent = {
                                Checkbox(
                                    checked = checked,
                                    enabled = enabled,
                                    onCheckedChange = { picked = if (checked) picked - peer.idHex else picked + peer.idHex },
                                )
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onAdd(candidates.filter { it.idHex in picked }) }, enabled = picked.isNotEmpty()) {
                Text(if (picked.size > 1) "Call ${picked.size}" else "Call")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun pulseScale(pulsing: Boolean): Modifier {
    val t = rememberInfiniteTransition(label = "pulse")
    val s by t.animateFloat(
        initialValue = 1f, targetValue = 1.08f,
        animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse),
        label = "scale",
    )
    return if (pulsing) Modifier.scale(s) else Modifier
}

@Composable
private fun PulsingAvatar(name: String, seed: String, size: Dp, pulsing: Boolean) {
    Avatar(name, seed, size = size, modifier = pulseScale(pulsing))
}

@Composable
private fun GroupAvatar(size: Dp, pulsing: Boolean) {
    Box(
        pulseScale(pulsing).size(size).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Rounded.Groups,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.size(size * 0.5f),
        )
    }
}

@Composable
private fun RoundAction(icon: ImageVector, label: String, color: Color, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FloatingActionButton(
            onClick = onClick,
            shape = CircleShape,
            containerColor = color,
            contentColor = Color.White,
            modifier = Modifier.size(72.dp),
        ) { Icon(icon, contentDescription = label, modifier = Modifier.size(32.dp)) }
        Spacer(Modifier.height(8.dp))
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun ToggleAction(checked: Boolean, icon: ImageVector, label: String, onToggle: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledIconToggleButton(
            checked = checked,
            onCheckedChange = { onToggle() },
            modifier = Modifier.size(64.dp),
        ) { Icon(icon, contentDescription = label, modifier = Modifier.size(28.dp)) }
        Spacer(Modifier.height(8.dp))
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun PlainAction(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        FilledIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(64.dp)) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(28.dp))
        }
        Spacer(Modifier.height(8.dp))
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}
