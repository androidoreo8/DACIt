package dev.dapdac

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private enum class LibraryTab { Queue, Albums, Artists, Tracks, Folders, Playlists }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(act: MainActivity) {
    val txNowPlaying by TelemetryStore.txNowPlaying.collectAsState()
    val libTracks by LibraryRepository.tracks.collectAsState()
    val libAlbums by LibraryRepository.albums.collectAsState()
    val libArtists by LibraryRepository.artists.collectAsState()
    val libFolders by LibraryRepository.folders.collectAsState()
    val libPlaylists by LibraryRepository.playlists.collectAsState()
    val scanningLib by LibraryRepository.scanning.collectAsState()

    var activeSection by remember { mutableStateOf(LibraryTab.Queue) }
    var searchQuery by remember { mutableStateOf("") }
    var showCreatePlaylist by remember { mutableStateOf(false) }

    val queue = LocalPlayerEngine.queue
    val curTrack = LocalPlayerEngine.currentTrack()

    val destSummary = when (Bus.transport) {
        Transport.USB -> "USB · ${Bus.usbDevs.firstOrNull { it.first == Bus.usbSel }?.second ?: "Not selected"}"
        Transport.HOTSPOT -> "Hotspot · ${Bus.hotspotHost.ifBlank { "No IP" }}"
        Transport.BLUETOOTH -> "Bluetooth · ${Bus.btTargetName.ifBlank { "Not selected" }}"
        Transport.NETWORK -> {
            val targets = act.resolvedNetworkTargets()
            if (targets.isEmpty()) "Network · No target selected" else "Network · ${targets.joinToString(", ")}"
        }
        Transport.DIRECT -> "Wi-Fi Direct · ${Bus.p2pGroupIp.ifBlank { "Tap Start to connect" }}"
    }

    val netTargets = act.resolvedNetworkTargets()
    val hasDest = when (Bus.transport) {
        Transport.USB -> Bus.usbSel.isNotBlank()
        Transport.NETWORK -> netTargets.isNotEmpty()
        Transport.DIRECT -> true
        Transport.HOTSPOT -> Bus.hotspotHost.isNotBlank()
        Transport.BLUETOOTH -> Bus.hasBluetoothPerm && Bus.btTargetAddress.isNotBlank()
    }

    val isStandalone = Bus.localOutputTarget == LocalOutputTarget.ThisDevice
    val activePlayingNow = if (isStandalone) LocalPlayerEngine.standaloneActive
    else (Bus.txOn && Bus.streamSourceMode == StreamSourceMode.LocalPlayer)

    fun startOrPlaySelected() {
        if (Bus.localOutputTarget == LocalOutputTarget.ThisDevice) {
            LocalPlayerEngine.startStandalonePlayback(act)
        } else if (!Bus.txOn && hasDest) {
            act.startStream(StreamSourceMode.LocalPlayer)
        }
    }

    val qTrim = searchQuery.trim()
    val filteredTracks = remember(libTracks, qTrim) {
        if (qTrim.isEmpty()) libTracks else libTracks.filter {
            it.title.contains(qTrim, true) || it.artist.contains(qTrim, true) || it.album.contains(qTrim, true)
        }
    }
    val filteredAlbums = remember(libAlbums, qTrim) {
        if (qTrim.isEmpty()) libAlbums else libAlbums.filter {
            it.album.contains(qTrim, true) || it.artist.contains(qTrim, true)
        }
    }
    val filteredArtists = remember(libArtists, qTrim) {
        if (qTrim.isEmpty()) libArtists else libArtists.filter { it.artist.contains(qTrim, true) }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("player_lazy_column"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        item(key = "player_header") {
            DacCard {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text("Bit-Perfect Player & Library", style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (isStandalone) "Standalone playback direct to this device's wired/USB DAC (DoP64 Unity + UAC supported)."
                                else "Direct decoded PCM/DoP64 pipeline without MediaProjection or system mixer.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Text(
                                curTrack?.formatTag ?: "Ready",
                                style = MonoMetricStyle,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = !isStandalone,
                            onClick = {
                                LocalPlayerEngine.stopStandalonePlayback()
                                Bus.localOutputTarget = LocalOutputTarget.Receiver
                            },
                            modifier = Modifier.testTag("player_target_receiver_chip"),
                            label = { Text("Stream to Receiver", maxLines = 1, softWrap = false) }
                        )
                        FilterChip(
                            selected = isStandalone,
                            onClick = {
                                if (Bus.txOn && Bus.streamSourceMode == StreamSourceMode.LocalPlayer) {
                                    act.toggleSender()
                                }
                                Bus.localOutputTarget = LocalOutputTarget.ThisDevice
                            },
                            modifier = Modifier.testTag("player_target_this_device_chip"),
                            label = { Text("This Device (Direct DAC)", maxLines = 1, softWrap = false) }
                        )
                    }

                    if (!isStandalone) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Target: $destSummary",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(end = 8.dp)
                            )
                            TextButton(
                                onClick = { act.onTabSelected(1) },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("player_pick_target_button")
                            ) { Text("Change target") }
                        }
                    }

                    ToggleButton(
                        on = activePlayingNow,
                        onLabel = if (isStandalone) "Playing on This Device — tap to stop" else "Streaming queue — tap to stop",
                        offLabel = when {
                            queue.isEmpty() -> "Add audio files or scan library below"
                            isStandalone -> "Play queue on This Device"
                            else -> "Stream Player queue"
                        },
                        enabled = activePlayingNow || (queue.isNotEmpty() && (isStandalone || hasDest)),
                        testTag = "player_stream_toggle_button"
                    ) {
                        if (isStandalone) {
                            if (LocalPlayerEngine.standaloneActive) LocalPlayerEngine.stopStandalonePlayback()
                            else LocalPlayerEngine.startStandalonePlayback(act)
                        } else {
                            if (Bus.txOn) act.toggleSender()
                            else act.startStream(StreamSourceMode.LocalPlayer)
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = Bus.localPlayerAutoRate,
                            onClick = { Bus.localPlayerAutoRate = !Bus.localPlayerAutoRate },
                            modifier = Modifier.testTag("player_auto_rate_chip"),
                            label = {
                                Text(
                                    if (Bus.localPlayerAutoRate) "Rate: Auto per-track" else "Rate: Fixed ${formatRateKHz(Bus.sampleRate)}",
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        )
                        FilterChip(
                            selected = Bus.localPlayerReplayGainMode != ReplayGainMode.Off,
                            onClick = {
                                val order = ReplayGainMode.entries
                                Bus.localPlayerReplayGainMode = order[(Bus.localPlayerReplayGainMode.ordinal + 1) % order.size]
                            },
                            modifier = Modifier.testTag("player_replaygain_chip"),
                            label = {
                                val rgTag = Bus.localPlayerTrackGainDb?.let { " (%+.1f dB)".format(it) } ?: ""
                                Text("RG: ${Bus.localPlayerReplayGainMode.name}$rgTag", maxLines = 1, softWrap = false)
                            }
                        )
                    }
                    if (Bus.localPlayerSourceIsDsd && Bus.localPlayerDsdMode.isNotBlank()) {
                        Text(
                            "DSD Pipeline: ${Bus.localPlayerDsdMode}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (LocalPlayerEngine.fixedFallbackActive) {
                        Text(
                            "Fixed fallback rate active (${formatRateKHz(Bus.sampleRate)}) — stream is resampled, not bit-perfect.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        if (txNowPlaying.isActive || curTrack != null) {
            val heroSnapshot = if (txNowPlaying.isActive) {
                txNowPlaying
            } else {
                NowPlayingSnapshot(
                    title = curTrack?.title.orEmpty(),
                    artist = curTrack?.artist.orEmpty(),
                    album = curTrack?.album.orEmpty(),
                    sourceLabel = curTrack?.formatTag.orEmpty(),
                    durationMs = curTrack?.durationMs ?: 0L,
                    positionMs = 0L,
                    isPlaying = false
                )
            }
            item(key = "player_hero") {
                NowPlayingHeroCard(
                    snapshot = heroSnapshot,
                    headerLabel = if (activePlayingNow) {
                        if (isStandalone) "Playing · Direct DAC" else "Now streaming · Gapless"
                    } else "Up next",
                    isPaused = !LocalPlayerEngine.playing || !activePlayingNow,
                    showControls = activePlayingNow || (queue.isNotEmpty() && (isStandalone || hasDest)),
                    onSeekToMs = { pos -> LocalPlayerEngine.seekToMs(pos) },
                    onPrevTap = {
                        if (LocalPlayerEngine.skipPrev() && !activePlayingNow) startOrPlaySelected()
                    },
                    onPlayPauseTap = {
                        if (!activePlayingNow) {
                            if (queue.isNotEmpty() && (isStandalone || hasDest)) startOrPlaySelected()
                        } else {
                            LocalPlayerEngine.togglePlayPause()
                        }
                    },
                    onNextTap = {
                        if (LocalPlayerEngine.skipNext() && !activePlayingNow) startOrPlaySelected()
                    },
                    onSeekStep = { fwd, sec -> LocalPlayerEngine.seekRelativeSec(if (fwd) sec else -sec) },
                    onSeekEnd = {},
                    showVolumeButtons = false
                )
            }
        }

        if (activePlayingNow) {
            item(key = "player_telemetry") {
                TxAudioTelemetryCard(title = if (isStandalone) "Local DAC telemetry" else "Bit-perfect stream telemetry")
            }
        }

        item(key = "player_library_tabs") {
            DacCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Queue (${queue.size}) · Library (${libTracks.size})",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { LocalPlayerEngine.toggleShuffle(act) },
                                modifier = Modifier.minimumInteractiveComponentSize().testTag("player_shuffle_button")
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_shuffle),
                                    contentDescription = if (LocalPlayerEngine.shuffle) "Shuffle on" else "Shuffle off",
                                    tint = if (LocalPlayerEngine.shuffle) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(
                                onClick = { LocalPlayerEngine.cycleRepeat(act) },
                                modifier = Modifier.minimumInteractiveComponentSize().testTag("player_repeat_button")
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_repeat),
                                    contentDescription = "Repeat mode ${LocalPlayerEngine.repeatMode.name}",
                                    tint = if (LocalPlayerEngine.repeatMode != RepeatMode.Off) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (queue.isNotEmpty()) {
                                TextButton(
                                    onClick = { LocalPlayerEngine.clearQueue(act) },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("player_clear_queue_button")
                                ) { Text("Clear") }
                            }
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        LibraryTab.entries.forEach { tab ->
                            FilterChip(
                                selected = activeSection == tab,
                                onClick = { activeSection = tab },
                                modifier = Modifier.testTag("lib_tab_${tab.name.lowercase()}"),
                                label = { Text(tab.name, maxLines = 1, softWrap = false) }
                            )
                        }
                    }

                    if (activeSection != LibraryTab.Queue) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            label = { Text("Search tracks, albums, artists") },
                            modifier = Modifier.fillMaxWidth().testTag("library_search_field")
                        )
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { act.pickAudioFiles() },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("player_add_files_button")
                        ) {
                            Icon(painterResource(R.drawable.ic_music_note), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Add Files", maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(
                            onClick = {
                                if (activeSection == LibraryTab.Queue) act.pickAudioFolder()
                                else act.pickLibraryFolder()
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("player_add_folder_button")
                        ) {
                            Icon(painterResource(R.drawable.ic_folder), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (activeSection == LibraryTab.Queue) "Add Folder" else "Index Folder", maxLines = 1, softWrap = false)
                        }
                    }

                    if (activeSection == LibraryTab.Playlists || activeSection == LibraryTab.Folders) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { act.pickPlaylistFile() },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("player_import_playlist_button")
                            ) { Text("Import M3U/CUE", maxLines = 1, softWrap = false) }
                            OutlinedButton(
                                onClick = { showCreatePlaylist = true },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("player_new_playlist_button")
                            ) { Text("+ New Playlist", maxLines = 1, softWrap = false) }
                        }
                    } else if (Bus.libraryFolderUris.isNotEmpty()) {
                        TextButton(
                            onClick = { LibraryRepository.rescanAllFolders(act) },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("player_rescan_library_button")
                        ) { Text("Rescan ${Bus.libraryFolderUris.size} indexed library folder(s)") }
                    }

                    if (LocalPlayerEngine.loadingFiles || scanningLib) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Scanning audio headers & tags…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        when (activeSection) {
            LibraryTab.Queue -> {
                if (queue.isEmpty() && !LocalPlayerEngine.loadingFiles) {
                    item(key = "player_empty") {
                        DacCard {
                            Column(
                                Modifier.padding(24.dp).fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_music_note),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(36.dp)
                                )
                                Text("No tracks queued yet", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "Add FLAC, DSD (.dsf/.dff), WAV, ALAC, Opus, or MP3 files, or index a SAF folder in Albums/Tracks.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                } else {
                    itemsIndexed(items = queue, key = { idx, item -> "q_${idx}_${item.uriString}" }) { idx, track ->
                        val isCurrent = idx == LocalPlayerEngine.currentIndex
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (isCurrent) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            else MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    LocalPlayerEngine.selectTrack(idx)
                                    if (!activePlayingNow) startOrPlaySelected()
                                }
                                .testTag("player_queue_item_$idx")
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "${idx + 1}",
                                    style = MonoMetricStyle,
                                    color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(24.dp)
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        track.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val sub = buildString {
                                        if (track.artist.isNotBlank()) append("${track.artist} · ")
                                        append(track.formatTag)
                                        if (track.durationMs > 0L) append(" · ${formatDurationMs(track.durationMs)}")
                                        val rgDisplay = track.albumGainDb?.takeIf { Bus.localPlayerReplayGainMode == ReplayGainMode.Album }
                                            ?: track.trackGainDb
                                        rgDisplay?.let { g -> append(" · RG %+.1f dB".format(g)) }
                                    }
                                    Text(
                                        sub,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (idx > 0) {
                                    TextButton(
                                        onClick = { LocalPlayerEngine.moveQueueItem(act, idx, idx - 1) },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) { Text("Up") }
                                }
                                if (idx < queue.lastIndex) {
                                    TextButton(
                                        onClick = { LocalPlayerEngine.moveQueueItem(act, idx, idx + 1) },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) { Text("Dn") }
                                }
                                IconButton(
                                    onClick = { LocalPlayerEngine.removeAt(act, idx) },
                                    modifier = Modifier.minimumInteractiveComponentSize().testTag("player_remove_track_$idx")
                                ) {
                                    Icon(painterResource(R.drawable.ic_delete), contentDescription = "Remove ${track.title}")
                                }
                            }
                        }
                    }
                }
            }

            LibraryTab.Albums -> {
                items(filteredAlbums, key = { "alb_${it.album}_${it.artist}" }) { alb ->
                    DacCard {
                        Row(
                            Modifier.padding(14.dp).fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(alb.album, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${alb.artist.ifBlank { "Various Artists" }} · ${alb.tracks.size} tracks",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(
                                    onClick = { LocalPlayerEngine.enqueueTracks(act, alb.tracks, playNow = false, replaceQueue = false) },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text("+Queue") }
                                Button(
                                    onClick = {
                                        LocalPlayerEngine.enqueueTracks(act, alb.tracks, playNow = true, replaceQueue = true)
                                        startOrPlaySelected()
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text("Play") }
                            }
                        }
                    }
                }
            }

            LibraryTab.Artists -> {
                items(filteredArtists, key = { "art_${it.artist}" }) { art ->
                    DacCard {
                        Row(
                            Modifier.padding(14.dp).fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(art.artist, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${art.albumCount} album(s) · ${art.tracks.size} tracks",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Button(
                                onClick = {
                                    LocalPlayerEngine.enqueueTracks(act, art.tracks, playNow = true, replaceQueue = true)
                                    startOrPlaySelected()
                                },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("Play All") }
                        }
                    }
                }
            }

            LibraryTab.Tracks -> {
                items(filteredTracks, key = { "libtrk_${it.uriString}" }) { track ->
                    DacCard {
                        Row(
                            Modifier.padding(12.dp).fillMaxWidth().clickable {
                                LocalPlayerEngine.enqueueTracks(act, listOf(track), playNow = true, replaceQueue = false)
                                startOrPlaySelected()
                            },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(track.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${track.artist.ifBlank { track.album }} · ${track.formatTag}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            OutlinedButton(
                                onClick = { LocalPlayerEngine.enqueueTracks(act, listOf(track), playNow = false) },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("+Queue") }
                        }
                    }
                }
            }

            LibraryTab.Folders -> {
                items(libFolders, key = { "fld_${it.folderUri}" }) { folder ->
                    DacCard {
                        Row(
                            Modifier.padding(14.dp).fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(folder.folderName, style = MaterialTheme.typography.titleSmall)
                                Text("${folder.tracks.size} indexed tracks", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Button(
                                    onClick = {
                                        LocalPlayerEngine.enqueueTracks(act, folder.tracks, playNow = true, replaceQueue = true)
                                        startOrPlaySelected()
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text("Play") }
                                IconButton(
                                    onClick = { LibraryRepository.removeLibraryFolder(act, folder.folderUri) },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) { Icon(painterResource(R.drawable.ic_delete), contentDescription = "Remove folder") }
                            }
                        }
                    }
                }
            }

            LibraryTab.Playlists -> {
                items(libPlaylists, key = { "pl_${it.id}" }) { pl ->
                    DacCard {
                        Row(
                            Modifier.padding(14.dp).fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(pl.name, style = MaterialTheme.typography.titleSmall)
                                Text("${pl.tracks.size} tracks", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Button(
                                    onClick = {
                                        if (pl.tracks.isNotEmpty()) {
                                            LocalPlayerEngine.enqueueTracks(act, pl.tracks, playNow = true, replaceQueue = true)
                                            startOrPlaySelected()
                                        }
                                    },
                                    enabled = pl.tracks.isNotEmpty(),
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text("Play") }
                                IconButton(
                                    onClick = { LibraryRepository.deletePlaylist(act, pl.id) },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) { Icon(painterResource(R.drawable.ic_delete), contentDescription = "Delete playlist") }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreatePlaylist) {
        var plName by remember { mutableStateOf("My Playlist") }
        AlertDialog(
            onDismissRequest = { showCreatePlaylist = false },
            title = { Text("Create playlist from queue (${queue.size} tracks)") },
            text = {
                OutlinedTextField(
                    value = plName,
                    onValueChange = { plName = it },
                    singleLine = true,
                    label = { Text("Playlist name") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    LibraryRepository.createPlaylist(act, plName.trim().ifBlank { "Playlist" }, queue.toList())
                    showCreatePlaylist = false
                }) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showCreatePlaylist = false }) { Text("Cancel") }
            }
        )
    }
}
