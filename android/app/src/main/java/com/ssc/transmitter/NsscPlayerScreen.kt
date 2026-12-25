package com.ssc.transmitter

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

private val NsscBackground = Color(0xFF0D0F12)
private val NsscSurface = Color(0xFF171A20)
private val NsscSurfaceHigh = Color(0xFF222630)
private val NsscAccent = Color(0xFFB8F36B)
private val NsscText = Color(0xFFF2F3F5)
private val NsscMuted = Color(0xFF9AA1AD)

enum class PlayerTab { NOW_PLAYING, LIBRARY, BLUETOOTH }

data class PlayerUiState(
    val tab: PlayerTab = PlayerTab.NOW_PLAYING,
    val tracks: List<Track> = emptyList(),
    val currentTrack: Track? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volumePercent: Int = 100,
    val replayGainEnabled: Boolean = true,
    val sourceSpecs: String = "",
    val libraryName: String = "No music folder selected",
    val scanning: Boolean = false,
    val scanMessage: String = "",
    val currentFolder: String = "",
    val adapterName: String = "No USB adapter",
    val adapterReady: Boolean = false,
    val btstackStatus: String = "Not initialised",
    val connectionStatus: String = "Not connected",
    val btstackReady: Boolean = false,
    val absoluteVolumeActive: Boolean = false,
    val shuffleScope: ShuffleScope = ShuffleScope.OFF,
    val queueSize: Int = 0,
    val queuedTracks: List<Track> = emptyList(),
    val discoveredDevices: List<BtstackBackend.DiscoveredDevice> = emptyList(),
    val bluetoothFlowStatus: String = "Waiting for Bluetooth",
    val scanningBluetooth: Boolean = false,
    val sscReady: Boolean = false,
    val sscModeName: String = "96 kHz UHQ / 24-bit"
)

@Composable
fun NsscPlayerTheme(content: @Composable () -> Unit) {
    val colors = darkColorScheme(
        primary = NsscAccent,
        onPrimary = Color(0xFF17200D),
        secondary = Color(0xFF9BC7FF),
        background = NsscBackground,
        surface = NsscSurface,
        surfaceVariant = NsscSurfaceHigh,
        onBackground = NsscText,
        onSurface = NsscText,
        onSurfaceVariant = NsscMuted
    )
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
fun NsscPlayerScreen(
    state: PlayerUiState,
    onTabChange: (PlayerTab) -> Unit,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onVolume: (Int) -> Unit,
    onPickFolder: () -> Unit,
    onRescan: () -> Unit,
    onImportPlaylist: () -> Unit,
    onExportPlaylist: () -> Unit,
    onSleepTimer: (Int) -> Unit,
    onFolderClick: (String) -> Unit,
    onFolderPlay: (String, Boolean) -> Unit,
    onTrackClick: (Track) -> Unit,
    onShuffleAll: () -> Unit,
    onQueueTrack: (Track) -> Unit,
    onRemoveQueuedTrack: (Int) -> Unit,
    onMoveQueuedTrack: (Int, Int) -> Unit,
    onScanBluetooth: () -> Unit,
    onConnectBluetooth: (String) -> Unit,
    onDisconnectBluetooth: () -> Unit,
    onSelectSscMode: (String) -> Unit,
    onEqualizer: () -> Unit,
    onSettings: () -> Unit
) {
    BackHandler(enabled = state.tab != PlayerTab.NOW_PLAYING) {
        if (state.tab != PlayerTab.NOW_PLAYING) onTabChange(PlayerTab.NOW_PLAYING)
        else onTabChange(PlayerTab.LIBRARY)
    }
    Scaffold(
        containerColor = NsscBackground,
        bottomBar = {
            NavigationBar(containerColor = NsscSurface, contentColor = NsscText,
                tonalElevation = 0.dp, windowInsets = WindowInsets(0, 0, 0, 0)) {
                NavigationBarItem(
                    selected = state.tab == PlayerTab.NOW_PLAYING,
                    onClick = { onTabChange(PlayerTab.NOW_PLAYING) },
                    icon = { Icon(Icons.Rounded.GraphicEq, null, modifier = Modifier.size(21.dp)) },
                    label = { Text("Player", fontSize = 10.sp, maxLines = 1) }
                )
                NavigationBarItem(
                    selected = state.tab == PlayerTab.LIBRARY,
                    onClick = { onTabChange(PlayerTab.LIBRARY) },
                    icon = { Icon(Icons.Rounded.LibraryMusic, null, modifier = Modifier.size(21.dp)) },
                    label = { Text("Library", fontSize = 10.sp, maxLines = 1) }
                )
                NavigationBarItem(
                    selected = state.tab == PlayerTab.BLUETOOTH,
                    onClick = { onTabChange(PlayerTab.BLUETOOTH) },
                    icon = { Icon(Icons.Rounded.Bluetooth, null, modifier = Modifier.size(21.dp)) },
                    label = { Text("Bluetooth", fontSize = 10.sp, maxLines = 1) }
                )
            }
        }
    ) { insets ->
        Column(
            modifier = Modifier.fillMaxSize().padding(insets)
                .background(NsscBackground)
        ) {
            TopBar(state, onEqualizer, onSettings, onSleepTimer)
            when (state.tab) {
                PlayerTab.NOW_PLAYING -> NowPlayingScreen(
                    state, onPlayPause, onPrevious, onNext, onSeek, onVolume,
                    onRemoveQueuedTrack, onMoveQueuedTrack
                )
                PlayerTab.LIBRARY -> LibraryScreen(
                    state, onPickFolder, onRescan, onImportPlaylist, onExportPlaylist,
                    onFolderClick, onFolderPlay, onTrackClick, onShuffleAll, onQueueTrack
                )
                PlayerTab.BLUETOOTH -> BluetoothScreen(
                    state, onScanBluetooth, onConnectBluetooth, onDisconnectBluetooth, onSelectSscMode
                )
            }
        }
    }
}

@Composable
private fun TopBar(state: PlayerUiState, onEqualizer: () -> Unit, onSettings: () -> Unit,
                   onSleepTimer: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text("NSSC", fontSize = 22.sp, fontWeight = FontWeight.Black,
                letterSpacing = 1.35.sp, maxLines = 1, softWrap = false)
            Text("SSC but without the Samsung", fontSize = 9.sp,
                color = NsscMuted, letterSpacing = 0.05.sp, maxLines = 1, softWrap = false,
                overflow = TextOverflow.Clip)
        }
        IconButton(onClick = onEqualizer) {
            Icon(Icons.Rounded.Equalizer, contentDescription = "Equalizer", tint = NsscAccent)
        }
        var timerDialog by remember { mutableStateOf(false) }
        var timerMinutes by remember { mutableFloatStateOf(30f) }
        IconButton(onClick = { timerDialog = true }) {
            Icon(Icons.Rounded.Bedtime, contentDescription = "Sleep timer", tint = NsscMuted)
        }
        if (timerDialog) {
            AlertDialog(
                onDismissRequest = { timerDialog = false },
                title = { Text("Sleep timer") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${timerMinutes.toInt()} minutes", color = NsscAccent, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                        Slider(value = timerMinutes, onValueChange = { timerMinutes = it }, valueRange = 1f..240f, steps = 238)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("1 min", color = NsscMuted, fontSize = 11.sp)
                            Text("4 hours", color = NsscMuted, fontSize = 11.sp)
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { timerDialog = false; onSleepTimer(timerMinutes.toInt().coerceIn(1, 240)) }) { Text("Start timer") }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = { timerDialog = false; onSleepTimer(0) }) { Text("Cancel timer") }
                        TextButton(onClick = { timerDialog = false }) { Text("Close") }
                    }
                }
            )
        }
        IconButton(onClick = onSettings) {
            Icon(Icons.Rounded.Settings, contentDescription = "Settings", tint = NsscMuted)
        }
    }
}

@Composable
private fun NowPlayingScreen(
    state: PlayerUiState,
    onPlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Long) -> Unit,
    onVolume: (Int) -> Unit,
    onRemoveQueuedTrack: (Int) -> Unit,
    onMoveQueuedTrack: (Int, Int) -> Unit
) {
    var queueDialogOpen by remember { mutableStateOf(false) }
    val track = state.currentTrack
    Column(
        Modifier.fillMaxSize().padding(horizontal = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(4.dp))
        Surface(
            modifier = Modifier.fillMaxWidth(0.90f).aspectRatio(1f).heightIn(max = 350.dp),
            shape = RoundedCornerShape(24.dp),
            color = NsscSurfaceHigh
        ) {
            if (track?.largeArt != null) {
                Image(track.largeArt!!.asImageBitmap(), contentDescription = "Album artwork",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                    filterQuality = androidx.compose.ui.graphics.FilterQuality.High)
            } else {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Album, null, tint = Color(0xFF59616E),
                        modifier = Modifier.size(112.dp))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    track?.title ?: "Nothing playing",
                    modifier = Modifier.fillMaxWidth().basicMarquee(
                        iterations = Int.MAX_VALUE,
                        initialDelayMillis = 1_400,
                        repeatDelayMillis = 1_800,
                        velocity = 32.dp
                    ),
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
                Text(
                    listOfNotNull(track?.artist, track?.album?.takeIf { it.isNotBlank() })
                        .joinToString("  •  ").ifBlank { "Choose music from your library" },
                    color = NsscMuted, fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            if (state.shuffleScope != ShuffleScope.OFF) {
                Icon(Icons.Rounded.Shuffle, "Shuffle active", tint = NsscAccent)
            }
        }
        if (state.sourceSpecs.isNotBlank()) {
            Text(state.sourceSpecs, color = NsscMuted, fontSize = 10.sp,
                modifier = Modifier.fillMaxWidth().padding(top = 3.dp),
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 1.dp, bottom = 0.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = NsscSurface,
                shape = RoundedCornerShape(50),
                modifier = Modifier.clickable { queueDialogOpen = true }
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(Icons.Rounded.QueueMusic, contentDescription = "Open queue",
                        tint = NsscAccent, modifier = Modifier.size(16.dp))
                    Text(state.queuedTracks.size.toString(), color = NsscText,
                        fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        val duration = state.durationMs.coerceAtLeast(0L)
        var seeking by remember { mutableStateOf(false) }
        val seekValue = remember {
            mutableFloatStateOf(if (duration > 0) (state.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f)
        }
        LaunchedEffect(state.positionMs, duration, seeking) {
            if (!seeking) seekValue.floatValue =
                if (duration > 0) (state.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
        }
        Slider(
            value = seekValue.floatValue,
            onValueChange = { seeking = true; seekValue.floatValue = it },
            onValueChangeFinished = {
                if (duration > 0) onSeek((duration * seekValue.floatValue).toLong())
                seeking = false
            },
            enabled = duration > 0,
            colors = SliderDefaults.colors(thumbColor = NsscAccent, activeTrackColor = NsscAccent)
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatPlayerTime(state.positionMs), color = NsscMuted, fontSize = 11.sp)
            Text("-${formatPlayerTime((duration - state.positionMs).coerceAtLeast(0L))}",
                color = NsscMuted, fontSize = 11.sp)
        }
        Spacer(Modifier.height(5.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onPrevious, modifier = Modifier.size(54.dp)) {
                Icon(Icons.Rounded.SkipPrevious, "Previous", tint = NsscText,
                    modifier = Modifier.size(34.dp))
            }
            FilledIconButton(
                onClick = onPlayPause,
                modifier = Modifier.size(64.dp),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = NsscAccent, contentColor = Color(0xFF17200D)
                )
            ) {
                Icon(if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    if (state.isPlaying) "Pause" else "Play", modifier = Modifier.size(38.dp))
            }
            IconButton(onClick = onNext, modifier = Modifier.size(54.dp)) {
                Icon(Icons.Rounded.SkipNext, "Next", tint = NsscText,
                    modifier = Modifier.size(34.dp))
            }
        }
        Spacer(Modifier.height(6.dp))
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Bottom
        ) {
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("PLAYER VOLUME", color = NsscMuted, fontSize = 10.sp,
                fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp,
                modifier = Modifier.weight(1f))
            Text("${state.volumePercent.coerceIn(0, 100)}%",
                color = NsscText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            value = state.volumePercent.coerceIn(0, 100) / 100f,
            onValueChange = { onVolume((it * 100f).roundToInt()) },
            valueRange = 0f..1f,
            colors = SliderDefaults.colors(
                thumbColor = NsscAccent,
                activeTrackColor = NsscAccent,
                inactiveTrackColor = NsscSurfaceHigh
            )
        )

        if (queueDialogOpen) {
            AlertDialog(
                onDismissRequest = { queueDialogOpen = false },
                title = { Text("Up next · ${state.queuedTracks.size}") },
                text = {
                    if (state.queuedTracks.isEmpty()) {
                        Text("Your queue is empty.", color = NsscMuted)
                    } else {
                        LazyColumn(Modifier.heightIn(max = 420.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            items(state.queuedTracks.size) { index ->
                                val queued = state.queuedTracks[index]
                                Surface(color = NsscSurface, shape = RoundedCornerShape(12.dp)) {
                                    Row(Modifier.fillMaxWidth().padding(8.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(queued.title, maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                fontWeight = FontWeight.Medium)
                                            Text(queued.artist, color = NsscMuted, fontSize = 11.sp,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        IconButton(onClick = { onMoveQueuedTrack(index, index - 1) },
                                            enabled = index > 0) {
                                            Icon(Icons.Rounded.KeyboardArrowUp, "Move up")
                                        }
                                        IconButton(onClick = { onMoveQueuedTrack(index, index + 1) },
                                            enabled = index < state.queuedTracks.lastIndex) {
                                            Icon(Icons.Rounded.KeyboardArrowDown, "Move down")
                                        }
                                        IconButton(onClick = { onRemoveQueuedTrack(index) }) {
                                            Icon(Icons.Rounded.Close, "Remove from queue", tint = NsscMuted)
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { queueDialogOpen = false }) { Text("Done") }
                },
                containerColor = NsscSurface
            )
        }
        Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun LibraryScreen(
    state: PlayerUiState,
    onPickFolder: () -> Unit,
    onRescan: () -> Unit,
    onImportPlaylist: () -> Unit,
    onExportPlaylist: () -> Unit,
    onFolderClick: (String) -> Unit,
    onFolderPlay: (String, Boolean) -> Unit,
    onTrackClick: (Track) -> Unit,
    onShuffleAll: () -> Unit,
    onQueueTrack: (Track) -> Unit
) {
    val directTracks = FolderBrowser.tracksInFolder(state.tracks, state.currentFolder) { it.folderPath }
    val folderTreeTracks = if (state.currentFolder.isBlank()) state.tracks else state.tracks.filter {
        it.folderPath == state.currentFolder || it.folderPath.startsWith("${state.currentFolder}/")
    }
    val folders = FolderBrowser.childFolders(state.tracks.map { it.folderPath }, state.currentFolder)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Your library", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text(state.libraryName, color = NsscMuted, fontSize = 11.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = onPickFolder) {
                Icon(Icons.Rounded.CreateNewFolder, "Choose music folder")
            }
            IconButton(onClick = onRescan,
                enabled = state.libraryName != "No music folder selected" && !state.scanning) {
                Icon(Icons.Rounded.Refresh, "Rescan folder")
            }
        }
        if (state.tracks.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onShuffleAll, modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = NsscAccent,
                        contentColor = Color(0xFF17200D)),
                    shape = RoundedCornerShape(14.dp)) {
                    Icon(Icons.Rounded.Shuffle, null)
                    Spacer(Modifier.width(7.dp))
                    Text("Shuffle all")
                }
                OutlinedButton(onClick = { onFolderPlay(state.currentFolder, false) },
                    modifier = Modifier.weight(1f), shape = RoundedCornerShape(14.dp),
                    enabled = folderTreeTracks.isNotEmpty()) {
                    Icon(Icons.Rounded.PlayArrow, null)
                    Spacer(Modifier.width(7.dp))
                    Text("Play folder")
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onImportPlaylist, modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)) {
                    Icon(Icons.Rounded.PlaylistAdd, null)
                    Spacer(Modifier.width(6.dp))
                    Text("Import M3U")
                }
                OutlinedButton(onClick = onExportPlaylist, modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp), enabled = state.queueSize > 0 || state.currentTrack != null) {
                    Icon(Icons.Rounded.FileUpload, null)
                    Spacer(Modifier.width(6.dp))
                    Text("Export queue")
                }
            }
        }
        if (state.scanning) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp),
                color = NsscAccent)
            Text(state.scanMessage, color = NsscMuted, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
        }
        if (state.currentFolder.isNotBlank()) {
            TextButton(onClick = {
                onFolderClick(state.currentFolder.substringBeforeLast('/', ""))
            }, modifier = Modifier.padding(start = 12.dp)) {
                Icon(Icons.Rounded.ArrowBack, null)
                Spacer(Modifier.width(5.dp))
                Text(state.currentFolder.substringAfterLast('/'))
            }
        }
        if (state.tracks.isEmpty()) {
            EmptyLibrary(
                scanning = state.scanning,
                libraryName = state.libraryName,
                scanMessage = state.scanMessage,
                onPickFolder = onPickFolder,
                onRescan = onRescan
            )
        } else {
            LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(folders, key = { "folder:${it.path}" }) { folder ->
                    val cover = state.tracks.firstOrNull {
                        (it.folderPath == folder.path || it.folderPath.startsWith("${folder.path}/")) &&
                            it.thumbnailArt != null
                    }?.thumbnailArt
                    FolderRow(folder, cover, onOpen = { onFolderClick(folder.path) },
                        onPlay = { onFolderPlay(folder.path, false) },
                        onShuffle = { onFolderPlay(folder.path, true) })
                }
                items(directTracks, key = { "track:${it.uri}" }) { track ->
                    TrackRow(track, isCurrent = state.currentTrack?.uri == track.uri,
                        onClick = { onTrackClick(track) }, onQueue = { onQueueTrack(track) })
                }
            }
        }
    }
}

@Composable
private fun FolderRow(folder: FolderEntry, cover: android.graphics.Bitmap?,
                      onOpen: () -> Unit, onPlay: () -> Unit, onShuffle: () -> Unit) {
    Surface(color = NsscSurface, shape = RoundedCornerShape(16.dp)) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Surface(color = NsscSurfaceHigh, shape = RoundedCornerShape(12.dp),
                modifier = Modifier.size(44.dp)) {
                if (cover != null) Image(cover.asImageBitmap(), null,
                    modifier = Modifier.fillMaxSize())
                else Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Folder, null, tint = NsscAccent)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(folder.name, fontWeight = FontWeight.SemiBold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                Text(buildString {
                    append("${folder.trackCount} tracks")
                    if (folder.childFolderCount > 0) append("  •  ${folder.childFolderCount} folders")
                }, color = NsscMuted, fontSize = 11.sp)
            }
            IconButton(onClick = onShuffle) {
                Icon(Icons.Rounded.Shuffle, "Shuffle this folder", tint = NsscMuted)
            }
            IconButton(onClick = onPlay) {
                Icon(Icons.Rounded.PlayArrow, "Play this folder", tint = NsscAccent)
            }
        }
    }
}

@Composable
private fun TrackRow(track: Track, isCurrent: Boolean, onClick: () -> Unit, onQueue: () -> Unit) {
    var menuExpanded by remember { mutableStateOf(false) }
    Surface(color = if (isCurrent) Color(0xFF26321E) else NsscSurface,
        shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(11.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(color = NsscSurfaceHigh, shape = RoundedCornerShape(10.dp),
                modifier = Modifier.size(42.dp)) {
                if (track.thumbnailArt != null) Image(track.thumbnailArt!!.asImageBitmap(), null)
                else Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.MusicNote, null, tint = NsscMuted)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(track.title, fontWeight = FontWeight.Medium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                Text(track.artist, color = NsscMuted, fontSize = 11.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (isCurrent) Icon(Icons.Rounded.Equalizer, null, tint = NsscAccent)
            else Text(formatPlayerTime(track.durationMs), color = NsscMuted, fontSize = 11.sp)
            Box {
                IconButton(onClick = { menuExpanded = true }) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "More options", tint = NsscMuted)
                }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    DropdownMenuItem(
                        text = { Text("Add to queue") },
                        leadingIcon = { Icon(Icons.Rounded.QueueMusic, null) },
                        onClick = { menuExpanded = false; onQueue() }
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyLibrary(
    scanning: Boolean,
    libraryName: String,
    scanMessage: String,
    onPickFolder: () -> Unit,
    onRescan: () -> Unit
) {
    val folderSelected = libraryName != "No music folder selected"
    val failed = !scanning && scanMessage.startsWith("Scan failed")
    val title = when {
        scanning -> "Building your library"
        !folderSelected -> "Your music starts here"
        failed -> "Couldn't read this folder"
        else -> "No supported audio files found"
    }
    val description = when {
        scanning -> scanMessage.ifBlank { "NSSC is reading your music folder and checking album artwork." }
        !folderSelected -> "Choose a folder on your device. NSSC will organise its subfolders as playlists."
        failed -> "$scanMessage. Check that NSSC still has permission to access this folder, then try again."
        else -> "This folder was scanned, but no supported audio tracks were found. Try another folder or scan again."
    }
    Column(Modifier.fillMaxWidth().heightIn(min = 300.dp).padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Icon(
            when {
                scanning -> Icons.Rounded.LibraryMusic
                failed -> Icons.Rounded.FolderOff
                else -> Icons.Rounded.FolderOpen
            },
            null, tint = NsscMuted, modifier = Modifier.size(64.dp)
        )
        Spacer(Modifier.height(16.dp))
        Text(title, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(description, color = NsscMuted, fontSize = 13.sp)
        if (scanning) {
            Spacer(Modifier.height(16.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = NsscAccent)
        }
        Spacer(Modifier.height(18.dp))
        if (folderSelected) {
            Button(
                onClick = onRescan,
                enabled = !scanning,
                colors = ButtonDefaults.buttonColors(containerColor = NsscAccent,
                    contentColor = Color(0xFF17200D))
            ) { Text("Scan again") }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onPickFolder, enabled = !scanning) {
                Text("Choose another folder")
            }
        } else {
            Button(onClick = onPickFolder,
                colors = ButtonDefaults.buttonColors(containerColor = NsscAccent,
                    contentColor = Color(0xFF17200D))) { Text("Choose music folder") }
        }
    }
}

@Composable
private fun BluetoothScreen(
    state: PlayerUiState,
    onScan: () -> Unit,
    onConnect: (String) -> Unit,
    onDisconnect: () -> Unit,
    onSelectSscMode: (String) -> Unit
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(horizontal = 20.dp, vertical = 8.dp)) {
        Text("Bluetooth transmitter", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text("USB HCI → BTstack → Samsung Seamless Codec", color = NsscMuted, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
        StatusCard("USB adapter", state.adapterName,
            if (state.adapterReady) "USB interface open" else "Plug in the USB Bluetooth adapter",
            state.adapterReady)
        StatusCard("BTstack host", state.btstackStatus,
            if (state.btstackReady) "Host initialisation completed" else state.bluetoothFlowStatus,
            state.btstackReady)
        StatusCard("Earbuds / AVRCP", state.connectionStatus,
            if (state.absoluteVolumeActive) "Absolute volume connected · earbud and phone volume stay synchronised"
            else "Volume is controlled by your earbuds or phone",
            state.connectionStatus.contains("connected", true) || state.sscReady)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = onScan, modifier = Modifier.weight(1f),
                enabled = state.adapterReady && state.btstackReady,
                colors = ButtonDefaults.buttonColors(containerColor = NsscAccent,
                    contentColor = Color(0xFF17200D)), shape = RoundedCornerShape(14.dp)) {
                Icon(Icons.Rounded.BluetoothSearching, null)
                Spacer(Modifier.width(6.dp))
                Text(if (state.scanningBluetooth) "Stop scan" else "Scan")
            }
            OutlinedButton(onClick = onDisconnect, modifier = Modifier.weight(1f),
                enabled = state.sscReady ||
                    state.connectionStatus.contains("connected", true)) {
                Icon(Icons.Rounded.LinkOff, null)
                Spacer(Modifier.width(6.dp))
                Text("Disconnect")
            }
        }
        Text(state.bluetoothFlowStatus, color = NsscMuted, fontSize = 12.sp,
            modifier = Modifier.padding(vertical = 8.dp))
        if (state.discoveredDevices.isEmpty()) {
            Text(if (state.scanningBluetooth) "Searching nearby… Put your earbuds in pairing mode."
                else "No headphones discovered yet. Plug in the adapter; NSSC will initialise BTstack and scan automatically.",
                color = NsscMuted, fontSize = 12.sp)
        } else {
            Text("NEARBY DEVICES", color = NsscMuted, fontSize = 10.sp,
                fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
            state.discoveredDevices.forEach { device ->
                Surface(color = NsscSurface, shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Headphones, null, tint = NsscAccent,
                            modifier = Modifier.size(26.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(device.name.ifBlank { "Unknown Bluetooth device" },
                                fontWeight = FontWeight.SemiBold, maxLines = 1,
                                overflow = TextOverflow.Ellipsis)
                            Text("${device.address} · RSSI ${device.rssi} dBm",
                                color = NsscMuted, fontSize = 10.sp)
                        }
                        Button(onClick = { onConnect(device.address) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                            Text("Pair & connect")
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        HorizontalDivider(color = NsscSurfaceHigh)
        Spacer(Modifier.height(16.dp))
        Text("PAIRING GUIDE", color = NsscAccent, fontSize = 11.sp,
            fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
        Spacer(Modifier.height(10.dp))
        PairingStep("1", "Put your supported Galaxy Buds into pairing mode.")
        PairingStep("2", "Press Scan and wait for your Buds' name to appear under Nearby devices.")
        PairingStep("3", "Tap Pair & connect next to your Buds. Once connected, the Buds4 Pro should show two blue flashes.")
        PairingStep("4", "Enjoy Samsung Seamless Codec (SSC) audio!")
        Spacer(Modifier.height(12.dp))
        Spacer(Modifier.height(20.dp))
        HorizontalDivider(color = NsscSurfaceHigh)
        Spacer(Modifier.height(16.dp))
        Text("OUTPUT CONFIGURATION", color = NsscAccent, fontSize = 11.sp,
            fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
        Text("Choose the SSC format NSSC advertises to your headphones.",
            color = NsscMuted, fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
        var codecMenu by remember { mutableStateOf(false) }
        Text("SSC codec mode", color = NsscAccent, fontSize = 11.sp,
            fontWeight = FontWeight.Bold, letterSpacing = 1.sp,
            modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
        Box {
            OutlinedButton(onClick = { codecMenu = true }, modifier = Modifier.fillMaxWidth()) {
                Text(state.sscModeName)
            }
            DropdownMenu(expanded = codecMenu, onDismissRequest = { codecMenu = false }) {
                listOf("44.1 kHz SSC / 16-bit", "48 kHz SSC / 16-bit",
                    "48 kHz HiFi / 24-bit", "96 kHz UHQ / 24-bit").forEach { mode ->
                    DropdownMenuItem(text = { Text(mode) }, onClick = {
                        codecMenu = false
                        onSelectSscMode(mode)
                    })
                }
            }
        }
        Text("Selection applies to the next connection or stream restart.", color = NsscMuted,
            fontSize = 11.sp, modifier = Modifier.padding(bottom = 10.dp))
        StatusCard("SSC audio transport", if (state.sscReady) "SSC stream ready" else "Not streaming",
            if (state.sscReady) "A2DP media transport negotiated" else "Connect headphones to negotiate SSC",
            state.sscReady)
        Text("Keep your Buds nearby and in pairing mode while scanning. The USB adapter and BTstack host must both be ready before pairing.",
            color = NsscMuted, fontSize = 12.sp)
    }
}

@Composable
private fun PairingStep(number: String, instruction: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top
    ) {
        Surface(color = NsscSurfaceHigh, shape = CircleShape, modifier = Modifier.size(28.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Text(number, color = NsscAccent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.width(11.dp))
        Text(instruction, color = NsscText, fontSize = 13.sp, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun StatusCard(title: String, value: String, detail: String, ready: Boolean) {
    Surface(color = NsscSurface, shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (ready) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                null, tint = if (ready) NsscAccent else NsscMuted, modifier = Modifier.size(26.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(value, color = NsscText, fontSize = 13.sp)
                Text(detail, color = NsscMuted, fontSize = 11.sp)
            }
        }
    }
}

private fun formatPlayerTime(ms: Long): String {
    val total = (ms / 1000L).coerceAtLeast(0L)
    return "%d:%02d".format(total / 60L, total % 60L)
}
