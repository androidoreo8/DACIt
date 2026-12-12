package dev.dapdac

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(act: MainActivity) {
    val txNowPlaying by TelemetryStore.txNowPlaying.collectAsState()
    val queue = LocalPlayerEngine.queue
    val curTrack = LocalPlayerEngine.currentTrack()

    val destSummary = when (Bus.transport) {
        Transport.USB -> "USB · ${Bus.usbDevs.firstOrNull { it.first == Bus.usbSel }?.second ?: "Not selected"}"
        Transport.HOTSPOT -> "Hotspot · ${Bus.hotspotHost.ifBlank { "No IP" }}"
        Transport.BLUETOOTH -> "Bluetooth · ${Bus.btTargetName.ifBlank { "Not selected" }}"
        Transport.NETWORK, Transport.DIRECT -> {
            val targets = act.resolvedNetworkTargets()
            if (targets.isEmpty()) "Network · No target selected" else "Network · ${targets.joinToString(", ")}"
        }
    }

    val netTargets = act.resolvedNetworkTargets()
    val hasDest = when (Bus.transport) {
        Transport.USB -> Bus.usbSel.isNotBlank()
        Transport.NETWORK, Transport.DIRECT -> netTargets.isNotEmpty()
        Transport.HOTSPOT -> Bus.hotspotHost.isNotBlank()
        Transport.BLUETOOTH -> Bus.hasBluetoothPerm && Bus.btTargetAddress.isNotBlank()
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
                            Text("Bit-Perfect Local Player", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Direct MediaCodec PCM pipeline without Android system mixer or MediaProjection.",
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

                    ToggleButton(
                        on = Bus.txOn && Bus.streamSourceMode == StreamSourceMode.LocalPlayer,
                        onLabel = "Streaming queue — tap to stop",
                        offLabel = if (queue.isEmpty()) "Add audio files below to stream" else "Stream Player queue",
                        enabled = Bus.txOn || (queue.isNotEmpty() && hasDest),
                        testTag = "player_stream_toggle_button"
                    ) {
                        if (Bus.txOn) act.toggleSender()
                        else act.startStream(StreamSourceMode.LocalPlayer)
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
                            selected = Bus.localPlayerReplayGain,
                            onClick = { Bus.localPlayerReplayGain = !Bus.localPlayerReplayGain },
                            modifier = Modifier.testTag("player_replaygain_chip"),
                            label = {
                                val rgTag = Bus.localPlayerTrackGainDb?.let { " (%+.1f dB)".format(it) } ?: ""
                                Text("ReplayGain$rgTag", maxLines = 1, softWrap = false)
                            }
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
                    headerLabel = if (Bus.txOn && Bus.streamSourceMode == StreamSourceMode.LocalPlayer) "Now streaming · Gapless" else "Up next",
                    isPaused = !LocalPlayerEngine.playing || !Bus.txOn,
                    showControls = Bus.txOn || (queue.isNotEmpty() && hasDest),
                    onSeekToMs = { pos -> LocalPlayerEngine.seekToMs(pos) },
                    onPrevTap = {
                        if (LocalPlayerEngine.skipPrev() && !Bus.txOn && hasDest) {
                            act.startStream(StreamSourceMode.LocalPlayer)
                        }
                    },
                    onPlayPauseTap = {
                        if (!Bus.txOn) {
                            if (queue.isNotEmpty() && hasDest) {
                                LocalPlayerEngine.playing = true
                                act.startStream(StreamSourceMode.LocalPlayer)
                            }
                        } else {
                            LocalPlayerEngine.togglePlayPause()
                        }
                    },
                    onNextTap = {
                        if (LocalPlayerEngine.skipNext() && !Bus.txOn && hasDest) {
                            act.startStream(StreamSourceMode.LocalPlayer)
                        }
                    },
                    onSeekStep = { fwd, sec -> LocalPlayerEngine.seekRelativeSec(if (fwd) sec else -sec) },
                    onSeekEnd = {},
                    showVolumeButtons = false
                )
            }
        }

        if (Bus.txOn && Bus.streamSourceMode == StreamSourceMode.LocalPlayer) {
            item(key = "player_telemetry") {
                TxAudioTelemetryCard(title = "Bit-perfect stream telemetry")
            }
        }

        item(key = "player_queue_toolbar") {
            DacCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Queue (${queue.size} tracks)", style = MaterialTheme.typography.titleMedium)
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

                    if (LocalPlayerEngine.repeatMode == RepeatMode.One) {
                        Text("Repeat: Current track", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    } else if (LocalPlayerEngine.repeatMode == RepeatMode.All) {
                        Text("Repeat: All tracks", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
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
                            onClick = { act.pickAudioFolder() },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("player_add_folder_button")
                        ) {
                            Icon(painterResource(R.drawable.ic_folder), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Add Folder", maxLines = 1, softWrap = false)
                        }
                    }

                    if (LocalPlayerEngine.loadingFiles) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Scanning audio headers…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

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
                            "Pick FLAC, WAV, ALAC, Opus, or MP3 files or a music folder via Android's document picker — zero storage permissions needed.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            itemsIndexed(
                items = queue,
                key = { idx, item -> "${idx}_${item.uriString}" }
            ) { idx, track ->
                val isCurrent = idx == LocalPlayerEngine.currentIndex
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (isCurrent) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                    else MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            LocalPlayerEngine.selectTrack(idx)
                            if (!Bus.txOn && hasDest) {
                                act.startStream(StreamSourceMode.LocalPlayer)
                            }
                        }
                        .testTag("player_queue_item_$idx")
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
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
                                if (track.artist.isNotBlank()) {
                                    append(track.artist)
                                    append(" · ")
                                }
                                append(track.formatTag)
                                if (track.durationMs > 0L) {
                                    append(" · ")
                                    append(formatDurationMs(track.durationMs))
                                }
                                track.trackGainDb?.let { g ->
                                    append(" · RG %+.1f dB".format(g))
                                }
                            }
                            Text(
                                sub,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = { LocalPlayerEngine.removeAt(act, idx) },
                            modifier = Modifier.minimumInteractiveComponentSize().testTag("player_remove_track_$idx")
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_delete),
                                contentDescription = "Remove ${track.title}"
                            )
                        }
                    }
                }
            }
        }
    }
}
