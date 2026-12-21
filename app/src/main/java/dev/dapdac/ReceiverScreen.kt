package dev.dapdac

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReceiverScreen(act: MainActivity) {
    var sleepNowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Bus.rxSleepDeadlineMs) {
        while (Bus.rxSleepDeadlineMs > 0L) {
            sleepNowMs = System.currentTimeMillis()
            delay(1000L)
        }
    }
    val rxNowPlaying by TelemetryStore.rxNowPlaying.collectAsState()
    val acc = act.packageManager.hasSystemFeature("android.hardware.usb.accessory")
    val rxTransportRows = listOf(
        TransportConnRow(
            name = "USB",
            stateLabel = when {
                Bus.rxUsbConnected -> "Connected"
                Bus.rxOn && acc -> "Ready"
                Bus.rxOn -> "Listening"
                else -> "Disconnected"
            },
            tone = when {
                Bus.rxUsbConnected -> ConnTone.CONNECTED
                Bus.rxOn -> ConnTone.LISTENING
                else -> ConnTone.OFF
            }
        ),
        TransportConnRow(
            name = "Network",
            stateLabel = when {
                Bus.rxNetClients > 0 -> "Connected (${Bus.rxNetClients})"
                Bus.rxOn -> "Listening"
                else -> "Disconnected"
            },
            tone = when {
                Bus.rxNetClients > 0 -> ConnTone.CONNECTED
                Bus.rxOn -> ConnTone.LISTENING
                else -> ConnTone.OFF
            }
        ),
        TransportConnRow(
            name = "Hotspot",
            stateLabel = when {
                Bus.rxHotspotConnected -> "Connected"
                Bus.hotspotIp.isNotBlank() -> "Waiting (${Bus.hotspotIp})"
                else -> "Off"
            },
            tone = when {
                Bus.rxHotspotConnected -> ConnTone.CONNECTED
                Bus.hotspotIp.isNotBlank() -> ConnTone.LISTENING
                else -> ConnTone.OFF
            }
        ),
        TransportConnRow(
            name = "Bluetooth",
            stateLabel = when {
                Bus.rxBtConnected -> "Connected"
                Bus.btOn -> "Listening"
                !Bus.btAdapterEnabled -> "BT Off"
                else -> "Disconnected"
            },
            tone = when {
                Bus.rxBtConnected -> ConnTone.CONNECTED
                Bus.btOn -> ConnTone.LISTENING
                else -> ConnTone.OFF
            }
        ),
        TransportConnRow(
            name = "Direct",
            stateLabel = when {
                Bus.p2pGroupIp.isNotBlank() -> "GO (${Bus.p2pGroupIp})"
                Bus.directOn -> Bus.p2pStatus
                else -> "Off"
            },
            tone = when {
                Bus.p2pGroupIp.isNotBlank() -> ConnTone.CONNECTED
                Bus.directOn -> ConnTone.LISTENING
                else -> ConnTone.OFF
            }
        )
    )

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("receiver_lazy_column"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        item(key = "rx_status") {
            StatusCard("Receiver status", Bus.rxStatus, connections = rxTransportRows)
        }

        if (rxNowPlaying.isActive || Bus.rxOn) {
            item(key = "rx_now_playing") {
                NowPlayingHeroCard(
                    snapshot = rxNowPlaying,
                    headerLabel = "Now playing on Sender",
                    isPaused = Bus.rxMediaPaused || (rxNowPlaying.isActive && !rxNowPlaying.isPlaying),
                    showControls = true,
                    onSeekToMs = { posMs ->
                        ReceiverService.sendExtStatic(ControlEnvelope.encodeSeekPos(posMs))
                    },
                    onPrevTap = { ReceiverService.sendCommandStatic(CMD_PREV) },
                    onPlayPauseTap = {
                        ReceiverService.sendCommandStatic(if (Bus.rxMediaPaused) CMD_PLAY else CMD_PAUSE)
                    },
                    onNextTap = { ReceiverService.sendCommandStatic(CMD_NEXT) },
                    onSeekStep = { fwd, sec ->
                        ReceiverService.sendCommandStatic(encodeSeekStepCmd(fwd, sec))
                    },
                    onSeekEnd = { ReceiverService.sendCommandStatic(CMD_SEEK_END) },
                    onVolDown = { ReceiverService.sendCommandStatic(CMD_VOL_DOWN) },
                    onVolUp = { ReceiverService.sendCommandStatic(CMD_VOL_UP) },
                    showVolumeButtons = true
                )
            }
        }

        item(key = "rx_telemetry") {
            RxAudioTelemetryCard(title = "Playback telemetry")
        }

        item(key = "rx_duplex_relay") {
            DuplexRelayCard(act = act)
        }

        item(key = "rx_adb_tunnel") {
            AdbTunnelCard(act = act)
        }

        if (Bus.rxSources.isNotEmpty()) {
            item(key = "rx_source_mixer") {
                DacCard(modifier = Modifier.testTag("rx_mixer_card")) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Source mixer (${Bus.rxSources.size})", style = MaterialTheme.typography.titleMedium)
                        Bus.rxSources.forEachIndexed { idx, src ->
                            key(src.id) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(src.label, style = MaterialTheme.typography.titleSmall)
                                            Text(
                                                src.formatLabel,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                val nextMute = !src.muted
                                                Bus.rxSourceMutes[src.id] = nextMute
                                                val curIdx = Bus.rxSources.indexOfFirst { it.id == src.id }
                                                if (curIdx >= 0) {
                                                    Bus.rxSources[curIdx] = Bus.rxSources[curIdx].copy(muted = nextMute)
                                                }
                                            },
                                            modifier = Modifier.minimumInteractiveComponentSize().testTag("rx_source_mute_${src.id}")
                                        ) {
                                            Icon(
                                                painterResource(if (src.muted) R.drawable.ic_vol_off else R.drawable.ic_vol_up),
                                                contentDescription = if (src.muted) "Unmute ${src.label}" else "Mute ${src.label}",
                                                tint = if (src.muted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }
                                    AudioLevelMeter(level = if (src.muted) 0f else src.level)
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "Gain ${(src.gain * 100).roundToInt()}%",
                                            style = MonoMetricStyle,
                                            modifier = Modifier.width(84.dp)
                                        )
                                        Slider(
                                            value = src.gain,
                                            onValueChange = { g ->
                                                Bus.rxSourceGains[src.id] = g
                                                val curIdx = Bus.rxSources.indexOfFirst { it.id == src.id }
                                                if (curIdx >= 0) {
                                                    Bus.rxSources[curIdx] = Bus.rxSources[curIdx].copy(gain = g)
                                                }
                                            },
                                            valueRange = 0f..1.5f,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                    if (idx < Bus.rxSources.lastIndex) {
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        item(key = "rx_actions") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "USB cable: plug into the source phone and start streaming there.\n" +
                        "Network / Hotspot / Bluetooth: start a listener below.\n" +
                        if (acc) "USB cable accessory mode: supported." else "USB cable accessory mode: not reported.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                ToggleButton(
                    on = Bus.rxOn,
                    onLabel = "Receiver ON — tap to stop",
                    offLabel = "Start receiver",
                    testTag = "start_receiver_button"
                ) { act.toggleReceiver() }

                ToggleButton(
                    on = Bus.hotspotIp.isNotBlank(),
                    onLabel = "Hotspot ON — tap to stop (stops receiver too)",
                    offLabel = "Start hotspot (starts receiver + hotspot)",
                    testTag = "start_hotspot_button"
                ) { act.toggleHotspot() }

                ToggleButton(
                    on = Bus.btOn,
                    onLabel = "Bluetooth SPP ON — tap to stop",
                    offLabel = "Listen (Bluetooth SPP · Opus/AAC)",
                    testTag = "start_bluetooth_button"
                ) { act.toggleBluetoothListen() }

                ToggleButton(
                    on = Bus.directOn,
                    onLabel = "Wi-Fi Direct ON (${Bus.p2pGroupIp.ifBlank { Bus.p2pStatus }})",
                    offLabel = "Listen (Wi-Fi Direct P2P)",
                    testTag = "start_direct_button"
                ) {
                    if (Bus.directOn) WifiDirectHelper.stopListen()
                    else WifiDirectHelper.listen(act)
                }

                if (!Bus.btAdapterEnabled && !Bus.btOn) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Bluetooth is off. Tapping Listen prompts to turn it on.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { act.openBluetoothSettings() },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text("BT settings") }
                    }
                }
            }
        }

        if (Bus.hotspotIp.isNotBlank()) {
            item(key = "rx_hotspot_info") {
                DacCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Hotspot info", style = MaterialTheme.typography.titleSmall)
                        Text("IP: ${Bus.hotspotIp}", style = MonoMetricStyle)
                        Text("SSID: ${Bus.hotspotSsid}", style = MaterialTheme.typography.bodyMedium)
                        Text("Password: ${Bus.hotspotPass}", style = MonoMetricStyle)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton({ act.openQr() }, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Show QR") }
                            OutlinedButton({ act.copyHotspotInfo() }, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Copy info") }
                        }
                    }
                }
            }
        }

        item(key = "rx_dsp_quick") {
            DacCard {
                Row(
                    Modifier.padding(16.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val modeLabel = if (Bus.rxEqMode == EqMode.GEQ_32) "32-Band GEQ" else "PEQ: ${Bus.rxPeqProfileName}"
                        Text("Receiver EQ & Crossfeed", style = MaterialTheme.typography.titleSmall)
                        Text(
                            when {
                                Bus.rxDspBypassTemp -> "A/B Bypass active · flat response"
                                Bus.rxDspEnabled -> "$modeLabel · Crossfeed ${Bus.rxCrossfeedPct.roundToInt()}%"
                                else -> "EQ bypassed · bit-perfect when Direct HAL is on"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(
                            checked = Bus.rxDspEnabled,
                            onCheckedChange = {
                                Bus.rxDspEnabled = it
                                Bus.rxDspBypassTemp = false
                                Bus.rxDspVersion++
                            },
                            modifier = Modifier.testTag("rx_quick_dsp_switch")
                        )
                        OutlinedButton(
                            onClick = { act.onTabSelected(3) },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("rx_tune_eq_button")
                        ) { Text("Tune EQ") }
                    }
                }
            }
        }

        item(key = "rx_sleep_timer") {
            DacCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Sleep timer", style = MaterialTheme.typography.titleSmall)
                        val remSec = ((Bus.rxSleepDeadlineMs - sleepNowMs) / 1000L).coerceAtLeast(0L)
                        if (Bus.rxSleepDeadlineMs > 0L) {
                            Text(
                                "${remSec / 60}:${"%02d".format(remSec % 60)}",
                                style = MonoMetricStyle,
                                color = MaterialTheme.colorScheme.primary
                            )
                        } else if (Bus.rxIdleStopMinutes > 0) {
                            Text(
                                "Idle stop: ${Bus.rxIdleStopMinutes}m",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf(0 to "Off", 15 to "15m", 30 to "30m", 60 to "60m").forEach { (mins, lbl) ->
                            FilterChip(
                                selected = Bus.rxSleepTimerMinutes == mins,
                                onClick = { ReceiverService.setSleepTimer(mins) },
                                modifier = Modifier.testTag("rx_sleep_${mins}_chip"),
                                label = { Text(lbl, maxLines = 1, softWrap = false) }
                            )
                        }
                    }
                }
            }
        }

        item(key = "rx_volume_guard") {
            DacCard(modifier = Modifier.testTag("rx_volume_guard_card")) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Output volume & protection", style = MaterialTheme.typography.titleSmall)
                            Text(
                                buildString {
                                    append(if (Bus.rxVolumeLockEnabled) "Lock ON · max ${Bus.rxVolumeCapPct}%" else "Lock OFF")
                                    if (Bus.rxHardwareVolumeFixed) append(" · Fixed HW (SW trim)")
                                    if (Bus.rxPlugDefaultVolEnabled) append(" · Plug-in ${Bus.rxPlugDefaultVolPct}%")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (Bus.rxVolumeGuardNote.isNotBlank()) {
                                Text(
                                    Bus.rxVolumeGuardNote,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        Switch(
                            checked = Bus.rxVolumeLockEnabled,
                            onCheckedChange = { enabled ->
                                Bus.rxVolumeLockEnabled = enabled
                                if (enabled) {
                                    VolumeSafetyManager.captureCurrentAsAuthorized(act)
                                }
                            },
                            modifier = Modifier.testTag("rx_volume_lock_switch")
                        )
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (Bus.rxSoftwareVolumePct >= 100) "Software trim: 100% (Unity · bit-perfect)"
                            else "Software trim: ${Bus.rxSoftwareVolumePct}%",
                            style = MonoMetricStyle
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (Bus.rxSoftwareVolumePct < 100) {
                                TextButton(
                                    onClick = { Bus.rxSoftwareVolumePct = 100 },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("rx_sw_unity_button")
                                ) { Text("Unity", maxLines = 1, softWrap = false) }
                            }
                            if (Bus.rxVolumeLockEnabled && !Bus.rxHardwareVolumeFixed) {
                                OutlinedButton(
                                    onClick = {
                                        VolumeSafetyManager.captureCurrentAsAuthorized(act)
                                        Bus.rxVolumeGuardNote = "Locked at current hardware volume"
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("rx_lock_capture_button")
                                ) { Text("Lock current", maxLines = 1, softWrap = false) }
                            }
                        }
                    }
                    Slider(
                        value = Bus.rxSoftwareVolumePct.toFloat(),
                        onValueChange = { Bus.rxSoftwareVolumePct = it.roundToInt().coerceIn(0, 100) },
                        valueRange = 0f..100f,
                        modifier = Modifier.testTag("rx_sw_volume_slider")
                    )
                }
            }
        }

        item(key = "rx_output_summary") {
            DacCard {
                Row(
                    Modifier.padding(16.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Audio output & tuning", style = MaterialTheme.typography.titleSmall)
                        Text(
                            Bus.rxActiveOutputLabel.ifBlank { Bus.halSummary.ifBlank { "Checking audio outputs…" } },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val bufDesc = when (Bus.bufferMode) {
                            BufferMode.Auto -> "Auto buffer"
                            BufferMode.UltraLow -> "Ultra-low buffer"
                            BufferMode.Custom -> "${Bus.customBufferMs} ms buffer"
                        }
                        val remapDesc = when (Bus.rxRemap) {
                            RemapMode.Off -> "Buttons local"
                            RemapMode.MediaOnly -> "Media buttons remapped"
                            RemapMode.All -> "Media + Vol remapped"
                        }
                        val dacDesc = if (Bus.rxUsbDacAutoRoute) "USB DAC auto" else "System routing"
                        val maxRateDesc = "Max ${formatRateKHz(Bus.receiverMaxSampleRateHz)}"
                        Text(
                            "$dacDesc · $maxRateDesc · $bufDesc · $remapDesc",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (Bus.rxUacDeviceSummary.isNotBlank()) {
                            Text(
                                Bus.rxUacDeviceSummary,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { act.onTabSelected(3) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("rx_open_settings_button")
                    ) { Text("Settings") }
                }
            }
        }

        if (!rxNowPlaying.isActive && !Bus.rxOn) {
            item(key = "rx_idle_media_controls") {
                DacCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Media controls", style = MaterialTheme.typography.titleSmall)
                            TextButton(
                                onClick = { act.onTabSelected(3) },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("Seek settings") }
                        }
                        Text(
                            "Tap Prev/Next to skip · Hold to seek (±${Bus.seekStepSec}s" +
                                (if (Bus.seekExponential) " exponential" else "") +
                                " · ${Bus.seekRepeatMs} ms).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            MediaStepHoldButton(
                                iconRes = R.drawable.ic_prev,
                                contentDescriptionText = "Previous track or hold to rewind",
                                testTag = "rx_prev_button",
                                modifier = Modifier.weight(1f),
                                onTap = { ReceiverService.sendCommandStatic(CMD_PREV) },
                                onSeekStep = { sec -> ReceiverService.sendCommandStatic(encodeSeekStepCmd(false, sec)) },
                                onSeekEnd = { ReceiverService.sendCommandStatic(CMD_SEEK_END) }
                            )
                            OutlinedButton(
                                onClick = { ReceiverService.sendCommandStatic(if (Bus.rxMediaPaused) CMD_PLAY else CMD_PAUSE) },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("rx_play_pause_button")
                            ) {
                                Icon(
                                    painterResource(if (Bus.rxMediaPaused) R.drawable.ic_play else R.drawable.ic_pause),
                                    contentDescription = if (Bus.rxMediaPaused) "Play" else "Pause"
                                )
                            }
                            MediaStepHoldButton(
                                iconRes = R.drawable.ic_next,
                                contentDescriptionText = "Next track or hold to fast forward",
                                testTag = "rx_next_button",
                                modifier = Modifier.weight(1f),
                                onTap = { ReceiverService.sendCommandStatic(CMD_NEXT) },
                                onSeekStep = { sec -> ReceiverService.sendCommandStatic(encodeSeekStepCmd(true, sec)) },
                                onSeekEnd = { ReceiverService.sendCommandStatic(CMD_SEEK_END) }
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = { ReceiverService.sendCommandStatic(CMD_VOL_DOWN) },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("rx_vol_down_button")
                            ) { Icon(painterResource(R.drawable.ic_vol_down), contentDescription = "Source volume down") }
                            OutlinedButton(
                                onClick = { ReceiverService.sendCommandStatic(CMD_VOL_UP) },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("rx_vol_up_button")
                            ) { Icon(painterResource(R.drawable.ic_vol_up), contentDescription = "Source volume up") }
                        }
                    }
                }
            }
        }
    }
}
