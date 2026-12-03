package com.meshcall

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import com.meshcall.core.Radios
import com.meshcall.mesh.MeshNode
import com.meshcall.music.LibrarySync
import com.meshcall.music.Party
import com.meshcall.music.Transfer
import com.meshcall.ui.SyncBanner
import com.meshcall.ui.SyncPromptDialog
import com.meshcall.ui.SyncSheet
import androidx.compose.runtime.saveable.rememberSaveable
import com.meshcall.ui.MiniPlayer
import com.meshcall.ui.MusicScreen
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meshcall.call.CallState
import com.meshcall.core.Permissions
import com.meshcall.service.MeshCallService
import com.meshcall.ui.CallScreen
import com.meshcall.ui.HomeScreen
import com.meshcall.ui.PermissionScreen
import com.meshcall.ui.theme.MeshCallTheme

class MainActivity : ComponentActivity() {

    private val graph by lazy { meshGraph }
    private var permissionsGranted by mutableStateOf(false)
    private var askedBefore by mutableStateOf(false)
    private var tab by mutableStateOf(Tab.CALLS)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            askedBefore = true
            refreshPermissions()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        refreshPermissions()
        handleIntent(intent)
        setContent { MeshCallTheme { Root() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        graph.radios.refresh()
        refreshPermissions()
    }

    private fun refreshPermissions() {
        permissionsGranted = Permissions.hasRequired(this)
        if (permissionsGranted) MeshCallService.start(this)
    }

    private fun handleIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_ANSWER -> graph.calls.accept()
            ACTION_OPEN_MUSIC -> tab = Tab.MUSIC
        }
    }

    @SuppressLint("MissingPermission") // ACTION_REQUEST_ENABLE is wrapped in runCatching; permissions are granted before Root shows
    @Composable
    private fun Root() {
        if (!permissionsGranted) {
            PermissionScreen(
                askedBefore = askedBefore,
                onGrant = { permissionLauncher.launch(Permissions.all.toTypedArray()) },
                onOpenSettings = {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                },
            )
            return
        }

        val state by graph.calls.state.collectAsStateWithLifecycle()
        val stats by graph.calls.stats.collectAsStateWithLifecycle()
        val peers by graph.router.nodes.collectAsStateWithLifecycle()
        val discovering by graph.discovery.running.collectAsStateWithLifecycle()
        val radios by graph.radios.state.collectAsStateWithLifecycle()
        val myName by graph.identity.name.collectAsStateWithLifecycle()
        val audioRoutes by graph.audio.routes.collectAsStateWithLifecycle()
        val audioRoute by graph.audio.current.collectAsStateWithLifecycle()

        // Keep showing the last call screen while it animates out.
        var lastCall by remember { mutableStateOf<CallState>(CallState.Idle) }
        if (state !is CallState.Idle) lastCall = state

        AnimatedContent(
            targetState = state !is CallState.Idle,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "screen",
        ) { inCall ->
            if (inCall) {
                CallScreen(
                    state = lastCall,
                    stats = stats,
                    nearby = peers,
                    onAccept = graph.calls::accept,
                    onReject = graph.calls::reject,
                    onHangUp = graph.calls::hangUp,
                    onToggleMute = graph.calls::toggleMute,
                    audioRoutes = audioRoutes,
                    audioRoute = audioRoute,
                    onSelectAudioRoute = graph.calls::selectAudioRoute,
                    onOpenBluetoothSettings = { runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } },
                    onAddPeople = { nodes -> graph.calls.addPeople(nodes.map { it.idHex }) },
                )
            } else {
                HomeTabs(peers, discovering, radios, myName)
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Composable
    private fun HomeTabs(peers: List<MeshNode>, discovering: Boolean, radios: Radios, myName: String) {
        val nowPlaying by graph.music.player.nowPlaying.collectAsStateWithLifecycle()
        val partyMode by graph.music.party.mode.collectAsStateWithLifecycle()
        val syncPrompt by graph.music.library.prompt.collectAsStateWithLifecycle()
        val syncSession by graph.music.library.session.collectAsStateWithLifecycle()
        val transfers by graph.music.transfers.collectAsStateWithLifecycle()
        var hiddenSync by rememberSaveable { mutableStateOf<Int?>(null) }
        graph.music.store.thumbVersion.collectAsStateWithLifecycle().value // reload the cover when it arrives
        val connecting by graph.discovery.peers.collectAsStateWithLifecycle()
        val history by graph.history.devices.collectAsStateWithLifecycle()
        Scaffold(
            bottomBar = {
                Column {
                    syncSession?.let { s ->
                        if (s.id == hiddenSync && s.phase != LibrarySync.Session.Phase.DONE) SyncBanner(s) { hiddenSync = null }
                    }
                    nowPlaying?.let { np ->
                        val together = when (val m = partyMode) {
                            is Party.Mode.Hosting -> if (m.listeners > 0) "Listening together · ${m.listeners} joined" else "Listen together is on"
                            is Party.Mode.Following -> "With ${m.hostName}"
                            Party.Mode.Off -> null
                        }
                        MiniPlayer(np, graph.music.player, graph.music.artFor(np.song.id), together) { tab = Tab.MUSIC }
                    }
                    NavigationBar {
                        NavigationBarItem(
                            selected = tab == Tab.CALLS,
                            onClick = { tab = Tab.CALLS },
                            icon = { Icon(Icons.Rounded.Call, contentDescription = null) },
                            label = { Text("Calls") },
                        )
                        NavigationBarItem(
                            selected = tab == Tab.MUSIC,
                            onClick = { tab = Tab.MUSIC },
                            icon = { Icon(Icons.Rounded.LibraryMusic, contentDescription = null) },
                            label = { Text("Music") },
                        )
                    }
                }
            },
        ) { padding ->
            val bottom = PaddingValues(bottom = padding.calculateBottomPadding())
            Box(Modifier.padding(bottom).consumeWindowInsets(bottom)) {
                when (tab) {
                    Tab.CALLS -> HomeScreen(
                        myName = myName,
                        myId = graph.identity.id,
                        peers = peers,
                        connecting = connecting,
                        history = history,
                        radios = radios,
                        discovering = discovering,
                        onCall = { graph.calls.call(it.idHex) },
                        onCallGroup = { nodes -> graph.calls.callGroup(nodes.map { it.idHex }) },
                        onRename = graph.identity::setName,
                        onEnableBluetooth = {
                            runCatching { startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                        },
                        onEnableWifi = { startActivity(Intent(Settings.Panel.ACTION_WIFI)) },
                        onEnableLocation = { runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) } },
                        onRescan = graph.discovery::rescan,
                        onForget = graph.history::forget,
                        onClearHistory = graph.history::clear,
                    )
                    Tab.MUSIC -> MusicScreen(graph.music, peers)
                }
            }
        }
        SyncOverlays(syncPrompt, syncSession, transfers, hiddenSync) { hiddenSync = it }
    }

    @Composable
    private fun SyncOverlays(
        prompt: LibrarySync.Prompt?,
        session: LibrarySync.Session?,
        transfers: Map<String, Transfer>,
        hidden: Int?,
        onHide: (Int?) -> Unit,
    ) {
        val lib = graph.music.library
        if (session != null && session.id != hidden) {
            SyncSheet(
                session = session,
                transfers = transfers,
                art = graph.music::artFor,
                onHide = { onHide(session.id) },
                onStop = lib::stop,
                onClose = {
                    lib.closeSession()
                    onHide(null)
                },
            )
        } else if (prompt != null && session == null) {
            SyncPromptDialog(prompt, onSyncNow = lib::syncNow, onLater = lib::dismissPrompt)
        }
    }

    private enum class Tab { CALLS, MUSIC }

    companion object {
        const val ACTION_ANSWER = "com.meshcall.ANSWER"
        const val ACTION_OPEN_MUSIC = "com.meshcall.OPEN_MUSIC"
    }
}
