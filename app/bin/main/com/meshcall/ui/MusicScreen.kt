package com.meshcall.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meshcall.mesh.MeshNode
import com.meshcall.music.Music
import com.meshcall.music.MusicPlayer
import com.meshcall.music.Party
import com.meshcall.music.SyncStatus
import com.meshcall.music.YouTubeLoginActivity
import android.content.Intent
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.background
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import coil.compose.AsyncImage
import com.meshcall.music.Playlist
import com.meshcall.music.Song
import com.meshcall.music.Transfer
import com.meshcall.music.YouTube
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the UI needs to know about one song on this phone. */
private data class SongStatus(
    val downloaded: Boolean,
    val transfer: Transfer?,
    val nearby: Int,
    val playing: Boolean,
)

@Composable
fun MusicScreen(music: Music, peers: List<MeshNode>) {
    val playlists by music.store.playlists.collectAsStateWithLifecycle()
    val downloaded by music.store.downloaded.collectAsStateWithLifecycle()
    val transfers by music.transfers.collectAsStateWithLifecycle()
    val holders by music.sync.holders.collectAsStateWithLifecycle()
    val nowPlaying by music.player.nowPlaying.collectAsStateWithLifecycle()
    val thumbVersion by music.store.thumbVersion.collectAsStateWithLifecycle()
    val sync by music.sync.status.collectAsStateWithLifecycle()
    val names = peers.associate { it.id to it.name }
    val art = remember(thumbVersion, downloaded) { { id: String -> music.artFor(id) } }

    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var addTarget by remember { mutableStateOf<Song?>(null) }
    val open = openId?.let { id -> playlists.firstOrNull { it.id == id } }
    LaunchedEffect(openId, open) { if (openId != null && open == null) openId = null } // deleted from another phone

    LaunchedEffect(Unit) { music.youtube.prepare() } // first run unpacks yt-dlp; do it before the first search

    fun status(song: Song) = SongStatus(
        downloaded = song.id in downloaded,
        transfer = transfers[song.id],
        nearby = holders[song.id]?.size ?: 0,
        playing = nowPlaying?.song?.id == song.id && nowPlaying?.playing == true,
    )

    CompositionLocalProvider(LocalArt provides art) {
    if (open != null) {
        PlaylistScreen(
            playlist = open,
            music = music,
            hasPeers = peers.isNotEmpty(),
            syncText = playlistSyncText(open, sync, names),
            status = ::status,
            onBack = { openId = null },
            onAddTo = { addTarget = it },
        )
    } else {
        LibraryScreen(
            music = music,
            playlists = playlists,
            downloaded = downloaded,
            peers = peers,
            sync = sync,
            status = ::status,
            onOpen = { openId = it.id },
            onAddTo = { addTarget = it },
        )
    }
    }

    addTarget?.let { song ->
        AddToPlaylistDialog(
            song = song,
            playlists = playlists,
            onDismiss = { addTarget = null },
            onToggle = { p, add ->
                if (add) music.store.add(p.id, song) else music.store.remove(p.id, song.id)
                if (add && song.id !in downloaded) music.download(song)
            },
            onCreate = { name, shared ->
                val p = music.store.create(name, shared)
                music.store.add(p.id, song)
                if (song.id !in downloaded) music.download(song)
            },
        )
    }
}

// ====================================================================== library

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryScreen(
    music: Music,
    playlists: List<Playlist>,
    downloaded: Map<String, Song>,
    peers: List<MeshNode>,
    sync: SyncStatus,
    status: (Song) -> SongStatus,
    onOpen: (Playlist) -> Unit,
    onAddTo: (Song) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val ytStatus by music.youtube.status.collectAsStateWithLifecycle()
    val autoDownload by music.autoDownload.collectAsStateWithLifecycle()
    val needsSignIn by music.youtube.needsSignIn.collectAsStateWithLifecycle()
    val signedIn by music.youtube.signedInState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val openSignIn = { context.startActivity(Intent(context, YouTubeLoginActivity::class.java)) }
    val partyMode by music.party.mode.collectAsStateWithLifecycle()
    val parties by music.party.nearby.collectAsStateWithLifecycle()
    val partyNotice by music.party.notice.collectAsStateWithLifecycle()
    val nowPlaying by music.player.nowPlaying.collectAsStateWithLifecycle()
    LaunchedEffect(partyNotice) {
        partyNotice?.let {
            snackbar.showSnackbar(it)
            music.party.dismissNotice()
        }
    }
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<YouTube.Result>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }

    fun search() {
        val q = query.trim()
        if (q.isEmpty() || searching) return
        searching = true
        searchError = null
        scope.launch {
            try {
                results = music.youtube.search(q)
            } catch (e: Exception) {
                searchError = "Search failed. YouTube needs an internet connection (mobile data or a Wi-Fi network)." +
                    (e.message?.lineSequence()?.lastOrNull { it.contains("ERROR") }?.let { "\n$it" } ?: "")
            } finally {
                searching = false
            }
        }
    }

    BackHandler(enabled = results != null) { results = null }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Music") },
                actions = {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = "More") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text("Get shared songs automatically")
                                    Text("Every song in a shared playlist comes to this phone", style = MaterialTheme.typography.bodySmall)
                                }
                            },
                            leadingIcon = { Checkbox(checked = autoDownload, onCheckedChange = null) },
                            onClick = { music.setAutoDownload(!autoDownload) },
                        )
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(if (signedIn) "Sign out of YouTube" else "Sign in to YouTube")
                                    Text(
                                        if (signedIn) "Downloads use your YouTube sign-in" else "Gets past YouTube's \"not a bot\" check",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            },
                            leadingIcon = { Icon(Icons.Rounded.AccountCircle, contentDescription = null) },
                            onClick = {
                                menu = false
                                if (signedIn) music.youtube.signOut() else openSignIn()
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text("Update yt-dlp")
                                    (ytStatus as? YouTube.Status.Ready)?.let {
                                        Text("Now ${it.version}", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            },
                            leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                            onClick = {
                                menu = false
                                scope.launch {
                                    snackbar.showSnackbar("Updating yt-dlp…")
                                    val msg = runCatching { music.youtube.update() }.getOrElse { "Update failed: ${it.message ?: "no internet?"}" }
                                    snackbar.showSnackbar(msg)
                                }
                            },
                        )
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 4.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "mesh-status") { MeshStatusCard(peers, sync, onSyncAll = music.library::syncNow) }
            if (partyMode != Party.Mode.Off || parties.isNotEmpty() || nowPlaying != null || peers.isNotEmpty()) {
                item(key = "party") {
                    ListenTogetherCard(
                        mode = partyMode,
                        sessions = parties,
                        canHost = nowPlaying != null,
                        onHost = music.party::host,
                        onJoin = music.party::join,
                        onLeave = music.party::leave,
                    )
                }
            }
            item(key = "search") {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("Search YouTube for songs") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = {
                        if (searching) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else if (query.isNotEmpty() || results != null) {
                            IconButton(onClick = { query = ""; results = null; searchError = null }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear")
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { search() }),
                    shape = RoundedCornerShape(28.dp),
                )
            }
            when (val st = ytStatus) {
                YouTube.Status.Updating -> item(key = "yt-update") { Hint("Updating the downloader…") }
                YouTube.Status.Preparing -> item(key = "yt-prep") {
                    Hint("Getting the downloader ready. This only takes a while the first time.")
                }
                is YouTube.Status.Failed -> item(key = "yt-fail") { Hint("The downloader couldn't start: ${st.reason}", error = true) }
                else -> Unit
            }
            searchError?.let { item(key = "search-error") { Hint(it, error = true) } }
            if (needsSignIn && !signedIn) item(key = "sign-in") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("YouTube wants a bot check", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "It happens a lot on mobile data. Sign in to YouTube once and downloads work again. Your sign-in stays on this phone.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        FilledTonalButton(onClick = openSignIn) { Text("Sign in") }
                    }
                }
            }

            val res = results
            if (res != null) {
                item(key = "results-header") {
                    SectionHeader(if (res.isEmpty()) "No results" else "Results") {
                        TextButton(onClick = { results = null }) { Text("Back to library") }
                    }
                }
                items(res, key = { "r-" + it.song.id }) { r ->
                    SongRow(
                        song = r.song,
                        status = status(r.song),
                        onPlay = { music.player.play(listOf(r.song)) },
                        onGet = { music.download(r.song) },
                        onCancel = { music.cancel(r.song.id) },
                        onDismissError = { music.dismiss(r.song.id) },
                        menu = listOf(MenuAction("Add to playlist", Icons.AutoMirrored.Rounded.PlaylistAdd) { onAddTo(r.song) }),
                        getIcon = Icons.Rounded.Download,
                        getLabel = "Download",
                        showWhere = false,
                    )
                }
                return@LazyColumn
            }

            item(key = "pl-header") {
                SectionHeader("Playlists") {
                    TextButton(onClick = { creating = true }) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("New")
                    }
                }
            }
            if (playlists.isEmpty()) {
                item(key = "pl-empty") {
                    EmptyState(
                        Icons.AutoMirrored.Rounded.QueueMusic,
                        "No playlists yet",
                        "Search YouTube above and add songs to a playlist. Shared playlists show up on every phone in the mesh, and everyone's edits merge.",
                    )
                }
            } else {
                items(playlists, key = { "p-" + it.id }) { p ->
                    PlaylistCard(
                        p,
                        downloadedCount = p.songs.count { it.id in downloaded },
                        syncText = playlistSyncText(p, sync, peers.associate { it.id to it.name }),
                    ) { onOpen(p) }
                }
            }

            val local = downloaded.values.sortedBy { it.title.lowercase() }
            item(key = "local-header") {
                SectionHeader("On this phone") {
                    if (local.isNotEmpty()) Text("${local.size} songs", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (local.isEmpty()) {
                item(key = "local-empty") { Hint("Downloaded songs appear here and play without internet.") }
            } else {
                items(local, key = { "l-" + it.id }) { song ->
                    SongRow(
                        song = song,
                        status = status(song),
                        onPlay = { music.player.play(local, local.indexOf(song)) },
                        onGet = {},
                        onCancel = {},
                        onDismissError = {},
                        menu = listOf(
                            MenuAction("Add to playlist", Icons.AutoMirrored.Rounded.PlaylistAdd) { onAddTo(song) },
                            MenuAction("Delete from this phone", Icons.Rounded.Delete) { music.deleteFile(song.id) },
                        ),
                    )
                }
            }
        }
    }

    if (creating) {
        NameDialog(
            title = "New playlist",
            initial = "",
            confirm = "Create",
            showShare = true,
            onDismiss = { creating = false },
        ) { name, shared ->
            music.store.create(name, shared)
            creating = false
        }
    }
}

@Composable
private fun PlaylistCard(p: Playlist, downloadedCount: Int, syncText: String?, onClick: () -> Unit) {
    val songs = p.songs.size
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Transparent),
            leadingContent = {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.size(48.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Rounded.QueueMusic, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
            },
            headlineContent = { Text(p.name.value, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (p.shared) Icons.Rounded.Groups else Icons.Rounded.PhoneAndroid,
                        contentDescription = if (p.shared) "Shared" else "Only on this phone",
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        listOfNotNull(
                            when {
                                songs == 0 -> "Empty"
                                downloadedCount == songs -> "$songs songs"
                                else -> "$songs songs · $downloadedCount on this phone"
                            },
                            syncText,
                        ).joinToString(" · "),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            },
        )
    }
}

// ====================================================================== one playlist

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaylistScreen(
    playlist: Playlist,
    music: Music,
    hasPeers: Boolean,
    syncText: String?,
    status: (Song) -> SongStatus,
    onBack: () -> Unit,
    onAddTo: (Song) -> Unit,
) {
    val songs = playlist.songs
    val statuses = songs.map(status)
    val missing = songs.filterIndexed { i, _ -> !statuses[i].downloaded }
    val anyDownloaded = statuses.any { it.downloaded }
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    // While this is open, keep finding out which nearby phones have the songs we lack.
    val missingIds = missing.map { it.id }
    LaunchedEffect(playlist.id, missingIds, hasPeers) {
        if (!hasPeers || missingIds.isEmpty()) return@LaunchedEffect
        while (true) {
            music.sync.findHolders(missingIds)
            delay(20_000)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(playlist.name.value, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
                },
                actions = {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = "More") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                            onClick = { menu = false; renaming = true },
                        )
                        if (!playlist.shared) {
                            DropdownMenuItem(
                                text = { Text("Share with the mesh") },
                                leadingIcon = { Icon(Icons.Rounded.Groups, contentDescription = null) },
                                onClick = { menu = false; music.store.share(playlist.id) },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(if (playlist.shared) "Delete for everyone" else "Delete") },
                            leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
                            onClick = { menu = false; deleting = true },
                        )
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 4.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "info") {
                Column(Modifier.padding(horizontal = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (playlist.shared) Icons.Rounded.Groups else Icons.Rounded.PhoneAndroid,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = if (playlist.shared) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (playlist.shared) "Shared with everyone in the mesh" else "Only on this phone",
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    if (syncText != null) {
                        Text(syncText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        if (playlist.shared) {
                            "Anyone can add or remove songs. Changes made out of range merge when phones meet again. Each phone fetches the songs it wants from phones that have them."
                        } else {
                            "Share it to send the list to every phone in the mesh."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { music.player.play(songs) }, enabled = anyDownloaded) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Play")
                        }
                        if (missing.isNotEmpty()) {
                            FilledTonalButton(onClick = { music.get(missing) }) {
                                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Get ${missing.size} missing")
                            }
                        } else if (!playlist.shared) {
                            FilledTonalButton(onClick = { music.store.share(playlist.id) }) {
                                Icon(Icons.Rounded.Groups, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Share")
                            }
                        }
                    }
                }
            }
            if (songs.isEmpty()) {
                item(key = "empty") {
                    EmptyState(Icons.Rounded.LibraryMusic, "No songs yet", "Search YouTube in the Music tab, then use \"Add to playlist\".")
                }
            }
            items(songs, key = { it.id }) { song ->
                val st = status(song)
                SongRow(
                    song = song,
                    status = st,
                    onPlay = { music.player.play(songs, songs.indexOf(song)) },
                    onGet = { music.get(listOf(song)) },
                    onCancel = { music.cancel(song.id) },
                    onDismissError = { music.dismiss(song.id) },
                    menu = buildList {
                        add(MenuAction("Add to another playlist", Icons.AutoMirrored.Rounded.PlaylistAdd) { onAddTo(song) })
                        add(MenuAction("Remove from playlist", Icons.Rounded.Close) { music.store.remove(playlist.id, song.id) })
                        if (st.downloaded) add(MenuAction("Delete file from this phone", Icons.Rounded.Delete) { music.deleteFile(song.id) })
                    },
                )
            }
        }
    }

    if (renaming) {
        NameDialog("Rename playlist", playlist.name.value, "Save", showShare = false, onDismiss = { renaming = false }) { name, _ ->
            music.store.rename(playlist.id, name)
            renaming = false
        }
    }
    if (deleting) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text(if (playlist.shared) "Delete for everyone?" else "Delete playlist?") },
            text = {
                Text(
                    if (playlist.shared) "\"${playlist.name.value}\" will disappear from every phone in the mesh, including ones that are out of range now, once they're back. Downloaded songs stay."
                    else "Downloaded songs stay on this phone.",
                )
            },
            confirmButton = {
                TextButton(onClick = { music.store.delete(playlist.id); deleting = false; onBack() }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } },
        )
    }
}

// ====================================================================== rows + bits

private class MenuAction(val label: String, val icon: ImageVector, val run: () -> Unit)

@Composable
private fun SongRow(
    song: Song,
    status: SongStatus,
    onPlay: () -> Unit,
    onGet: () -> Unit,
    onCancel: () -> Unit,
    onDismissError: () -> Unit,
    menu: List<MenuAction>,
    getIcon: ImageVector = Icons.Rounded.Download,
    getLabel: String = "Get",
    showWhere: Boolean = true,
) {
    val t = status.transfer
    val busy = t != null && t.active
    var menuOpen by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        ListItem(
            modifier = Modifier.clickable(enabled = status.downloaded, onClick = onPlay),
            colors = ListItemDefaults.colors(containerColor = Transparent),
            leadingContent = { SongArt(LocalArt.current(song.id), playing = status.playing, dim = !status.downloaded && !busy) },
            headlineContent = {
                Text(
                    song.title,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = if (status.downloaded || busy) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            supportingContent = {
                Column {
                    when {
                        t?.error != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.ErrorOutline, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.width(4.dp))
                            Text(t.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        t != null && t.waiting -> Text(
                            "Waiting: ${t.note}. Tries again by itself",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        t != null -> {
                            Text(t.note, style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(4.dp))
                            val p = t.progress
                            if (p == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                        }
                        else -> {
                            val meta = listOfNotNull(
                                song.artist.takeIf { it.isNotBlank() },
                                song.durationSec.takeIf { it > 0 }?.let { formatDuration(it.toLong()) },
                            ).joinToString(" · ")
                            val where = when {
                                status.downloaded -> null
                                status.nearby == 1 -> "On 1 nearby phone"
                                status.nearby > 1 -> "On ${status.nearby} nearby phones"
                                showWhere -> "Not on this phone"
                                else -> null
                            }
                            Text(listOfNotNull(meta.ifEmpty { null }, where).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    when {
                        busy -> IconButton(onClick = onCancel) { Icon(Icons.Rounded.Close, contentDescription = "Cancel") }
                        t?.error != null -> {
                            IconButton(onClick = onGet) { Icon(Icons.Rounded.Refresh, contentDescription = "Retry") }
                            IconButton(onClick = onDismissError) { Icon(Icons.Rounded.Close, contentDescription = "Dismiss") }
                        }
                        !status.downloaded -> IconButton(onClick = onGet) { Icon(getIcon, contentDescription = "$getLabel ${song.title}") }
                    }
                    if (menu.isNotEmpty()) {
                        Box {
                            IconButton(onClick = { menuOpen = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = "More") }
                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                menu.forEach { a ->
                                    DropdownMenuItem(
                                        text = { Text(a.label) },
                                        leadingIcon = { Icon(a.icon, contentDescription = null) },
                                        onClick = { menuOpen = false; a.run() },
                                    )
                                }
                            }
                        }
                    }
                }
            },
        )
    }
}

@Composable
private fun SectionHeader(title: String, trailing: @Composable () -> Unit = {}) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 12.dp, start = 4.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.weight(1f))
        trailing()
    }
}

@Composable
private fun Hint(text: String, error: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

@Composable
private fun EmptyState(icon: ImageVector, title: String, body: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 32.dp, horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
private fun NameDialog(
    title: String,
    initial: String,
    confirm: String,
    showShare: Boolean,
    onDismiss: () -> Unit,
    onSave: (name: String, shared: Boolean) -> Unit,
) {
    var name by remember { mutableStateOf(initial) }
    var shared by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(60) },
                    singleLine = true,
                    label = { Text("Name") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                )
                if (showShare) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable { shared = !shared },
                    ) {
                        Checkbox(checked = shared, onCheckedChange = { shared = it })
                        Column {
                            Text("Share with the mesh")
                            Text("Every phone in the group gets it and can edit it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(name, shared) }, enabled = name.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun AddToPlaylistDialog(
    song: Song,
    playlists: List<Playlist>,
    onDismiss: () -> Unit,
    onToggle: (Playlist, Boolean) -> Unit,
    onCreate: (String, Boolean) -> Unit,
) {
    var creating by remember { mutableStateOf(playlists.isEmpty()) }
    if (creating) {
        NameDialog("New playlist", "", "Create and add", showShare = true, onDismiss = { if (playlists.isEmpty()) onDismiss() else creating = false }) { name, shared ->
            onCreate(name, shared)
            onDismiss()
        }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to playlists") },
        text = {
            Column {
                Text(song.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                LazyColumn(Modifier.height((playlists.size.coerceAtMost(6) * 56).dp)) {
                    items(playlists, key = { it.id }) { p ->
                        val checked = p.contains(song.id)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().height(56.dp).clickable { onToggle(p, !checked) },
                        ) {
                            Checkbox(checked = checked, onCheckedChange = { onToggle(p, it) })
                            Text(p.name.value, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (p.shared) Icon(Icons.Rounded.Groups, contentDescription = "Shared", modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                HorizontalDivider()
                TextButton(onClick = { creating = true }) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("New playlist")
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

// ====================================================================== mini player

/** Shown above the tabs while something is loaded in the player. */
@Composable
fun MiniPlayer(now: MusicPlayer.NowPlaying, player: MusicPlayer, art: Any?, together: String?, onOpen: () -> Unit) {
    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(now.song.id, now.playing) {
        while (true) {
            val d = player.durationMs
            progress = if (d > 0) (player.positionMs.toFloat() / d).coerceIn(0f, 1f) else 0f
            if (!now.playing) break
            delay(500)
        }
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Column {
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(2.dp))
            Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                SongArt(art, size = 40.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(now.song.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (together != null) {
                        Text(together, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else if (now.song.artist.isNotBlank()) {
                        Text(now.song.artist, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(onClick = player::toggle) {
                    Icon(if (now.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, contentDescription = if (now.playing) "Pause" else "Play")
                }
                IconButton(onClick = player::next, enabled = now.index < now.count - 1) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = "Next")
                }
            }
        }
    }
}

// ====================================================================== art + listening together

/** How to load a song's cover: the saved file if there is one, else YouTube's thumbnail URL. */
val LocalArt = staticCompositionLocalOf<(String) -> Any?> { { null } }

@Composable
fun SongArt(model: Any?, size: Dp = 48.dp, playing: Boolean = false, dim: Boolean = false) {
    Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.size(size)) {
        Box(contentAlignment = Alignment.Center) {
            // The note shows until (or unless) the image loads, e.g. offline with no saved cover.
            Icon(Icons.Rounded.MusicNote, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
            if (model != null) {
                AsyncImage(
                    model = model,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().alpha(if (dim) 0.55f else 1f),
                )
            }
            if (playing) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.GraphicEq, contentDescription = "Playing", tint = Color.White)
                }
            }
        }
    }
}

@Composable
private fun ListenTogetherCard(
    mode: Party.Mode,
    sessions: List<Party.Session>,
    canHost: Boolean,
    onHost: () -> Unit,
    onJoin: (Int) -> Unit,
    onLeave: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (mode == Party.Mode.Off) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Headphones, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Listen together", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                when (mode) {
                    is Party.Mode.Hosting, is Party.Mode.Following -> TextButton(onClick = onLeave) { Text(if (mode is Party.Mode.Hosting) "Stop" else "Leave") }
                    Party.Mode.Off -> if (canHost) TextButton(onClick = onHost) { Text("Start") }
                }
            }
            when (mode) {
                is Party.Mode.Hosting -> Text(
                    when (mode.listeners) {
                        0 -> "Nearby phones can join and hear what you play, in sync. Waiting for someone…"
                        1 -> "1 phone is listening along. What you play, pause or skip plays there too."
                        else -> "${mode.listeners} phones are listening along. What you play, pause or skip plays there too."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                is Party.Mode.Following -> Text(
                    mode.status + (mode.driftMs?.let { if (kotlin.math.abs(it) <= 60) " · ±${kotlin.math.abs(it)} ms" else "" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                )
                Party.Mode.Off -> {
                    if (sessions.isEmpty()) {
                        Text("Play a song, then Start: everyone nearby who joins hears it at the same time.", style = MaterialTheme.typography.bodySmall)
                    }
                    sessions.forEach { s ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text("${s.hostName} is ${if (s.playing) "playing" else "listening"}", style = MaterialTheme.typography.bodyMedium)
                                s.song?.let { Text(it.title, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                            FilledTonalButton(onClick = { onJoin(s.hostId) }) { Text("Join") }
                        }
                    }
                }
            }
        }
    }
}

// ====================================================================== sync status

private fun playlistSyncText(p: Playlist, st: SyncStatus, names: Map<Int, String>): String? {
    if (!p.shared) return null
    val peers = st.musicPeers
    if (peers.isEmpty()) return "Not synced with any phone yet"
    val synced = st.synced[p.id].orEmpty().filter { it in peers }
    return when {
        synced.size == peers.size && peers.size == 1 -> "Synced with ${names[peers.first()] ?: "1 phone"}"
        synced.size == peers.size -> "Synced with ${peers.size} phones"
        synced.isEmpty() -> "Syncing…"
        else -> "Synced with ${synced.size} of ${peers.size} phones"
    }
}

/** Who this phone is syncing music with, and why not when it isn't. */
@Composable
private fun MeshStatusCard(peers: List<MeshNode>, sync: SyncStatus, onSyncAll: () -> Unit) {
    val names = peers.associate { it.id to it.name }
    val (title, body, warn) = when {
        peers.isEmpty() -> Triple(
            "No phones linked",
            "Playlists and songs sync with the phones listed in Calls → Nearby. Open MeshCall on the other phone, keep Bluetooth on (and Location on Android 10–11), and bring the phones close.",
            true,
        )
        sync.musicPeers.isEmpty() && sync.silentPeers.isEmpty() -> Triple(
            "Connecting to ${peers.size} phone${if (peers.size > 1) "s" else ""}…",
            "Checking which phones take part in music sync.",
            false,
        )
        else -> {
            val on = sync.musicPeers.mapNotNull { names[it] }
            val off = sync.silentPeers.mapNotNull { names[it] }
            Triple(
                if (on.isEmpty()) "No phone is answering music sync" else "Music syncs with ${on.joinToString()}",
                if (off.isEmpty()) "Shared playlists go to these phones, and the songs follow over Wi-Fi Direct."
                else "${off.joinToString()} ${if (off.size == 1) "is" else "are"} linked but not answering music sync. Install the latest MeshCall on ${if (off.size == 1) "it" else "them"}.",
                off.isNotEmpty() || on.isEmpty(),
            )
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (warn) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Groups, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(body, style = MaterialTheme.typography.bodySmall)
            }
            if (sync.musicPeers.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(onClick = onSyncAll) { Text("Sync all songs") }
            }
        }
    }
}
