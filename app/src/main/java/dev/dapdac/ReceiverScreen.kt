package dev.dapdac

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReceiverScreen(act: MainActivity) {
    val acc = act.packageManager.hasSystemFeature("android.hardware.usb.accessory")
    StatusCard("Receiver status", Bus.rxStatus)
    AudioInfoCard(
        title = "Playback telemetry",
        info = Bus.audioInfo,
        level = Bus.rxLevel,
        waveform = Bus.rxWaveform,
        kbps = Bus.rxKbps,
        packetLossPct = if (Bus.rxPacketLossPct > 0f) Bus.rxPacketLossPct else null
    )

    AnimatedVisibility(visible = Bus.rxSources.isNotEmpty()) {
        Card(Modifier.fillMaxWidth().testTag("rx_mixer_card")) {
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
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.width(76.dp)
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
                                HorizontalDivider(color = MaterialTheme.colorScheme.surface)
                            }
                        }
                    }
                }
            }
        }
    }

    Text(
        "USB cable: plug into the source phone and start streaming there.\n" +
            "Network: USB tethering or same Wi-Fi, then Start receiver.\n" +
            "Hotspot / Bluetooth: start hotspot or Bluetooth SPP listener below.\n\n" +
            if (acc) "USB cable mode: supported." else "USB cable mode: not reported by this device.",
        style = MaterialTheme.typography.bodyMedium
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

    AnimatedVisibility(visible = Bus.hotspotIp.isNotBlank()) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Hotspot info", style = MaterialTheme.typography.titleSmall)
                Text("IP: ${Bus.hotspotIp}", style = MaterialTheme.typography.bodyMedium)
                Text("SSID: ${Bus.hotspotSsid}", style = MaterialTheme.typography.bodyMedium)
                Text("Password: ${Bus.hotspotPass}", style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton({ act.openQr() }, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Show QR") }
                    OutlinedButton({ act.copyHotspotInfo() }, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Copy info") }
                }
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Audio output, HAL & buffer", style = MaterialTheme.typography.titleMedium)
                    Text(
                        Bus.halSummary.ifBlank { "Checking HAL capabilities…" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(
                    onClick = { act.openDiagnostics() },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("HAL details") }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Direct / Bit-Perfect output (USB/HAL)", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (Bus.halSupportsBitPerfect) "USB DAC BIT_PERFECT HAL detected. Bypasses mixer for single PCM streams."
                        else "Bypasses float mixer & FastMixer resampling for single PCM streams.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = Bus.rxDirectHal,
                    onCheckedChange = { Bus.rxDirectHal = it },
                    modifier = Modifier.testTag("rx_direct_hal_switch")
                )
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Auto-set volume to 10% on connect", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "When off, keeps your DAP's current volume untouched when a stream starts",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = Bus.rxAutoResetVolume,
                    onCheckedChange = { Bus.rxAutoResetVolume = it },
                    modifier = Modifier.testTag("rx_auto_volume_switch")
                )
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Auto-start receiver on boot", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Starts listening automatically when the DAP powers on (tap notification fallback on Android 15+)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = Bus.rxBootStart,
                    onCheckedChange = { Bus.rxBootStart = it },
                    modifier = Modifier.testTag("rx_boot_start_switch")
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Jitter buffer mode", style = MaterialTheme.typography.titleSmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    FilterChip(
                        selected = Bus.bufferMode == BufferMode.Auto,
                        onClick = { Bus.bufferMode = BufferMode.Auto },
                        label = { Text("Auto adaptive", maxLines = 1, softWrap = false) }
                    )
                    FilterChip(
                        selected = Bus.bufferMode == BufferMode.UltraLow,
                        onClick = { Bus.bufferMode = BufferMode.UltraLow },
                        label = { Text("Ultra-low", maxLines = 1, softWrap = false) }
                    )
                    FilterChip(
                        selected = Bus.bufferMode == BufferMode.Custom,
                        onClick = { Bus.bufferMode = BufferMode.Custom },
                        label = { Text("Custom (${Bus.customBufferMs} ms)", maxLines = 1, softWrap = false) }
                    )
                }
                AnimatedVisibility(visible = Bus.bufferMode == BufferMode.Custom) {
                    Column {
                        Text(
                            "Target buffer: ${Bus.customBufferMs} ms (applies live)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Slider(
                            value = Bus.customBufferMs.toFloat(),
                            onValueChange = { Bus.customBufferMs = it.roundToInt().coerceIn(10, 200) },
                            valueRange = 10f..200f,
                            modifier = Modifier.testTag("rx_custom_buffer_slider")
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.surface)

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Mono downmix", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Sums stereo L/R into both channels (uses float output)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = Bus.rxMono,
                    onCheckedChange = { Bus.rxMono = it },
                    modifier = Modifier.testTag("rx_mono_switch")
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val balPct = (Bus.rxBalance * 100).roundToInt()
                val balText = when {
                    balPct < -2 -> "L ${-balPct}%"
                    balPct > 2 -> "R $balPct%"
                    else -> "Center"
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Stereo L/R balance: $balText", style = MaterialTheme.typography.titleSmall)
                    if (kotlin.math.abs(Bus.rxBalance) > 0.02f) {
                        TextButton(
                            onClick = { Bus.rxBalance = 0f },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text("Center") }
                    }
                }
                Slider(
                    value = Bus.rxBalance,
                    onValueChange = { Bus.rxBalance = it.coerceIn(-1f, 1f) },
                    valueRange = -1f..1f,
                    modifier = Modifier.testTag("rx_balance_slider")
                )
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Remap DAP buttons", style = MaterialTheme.typography.titleSmall)
            Text(
                "When on, this DAP's physical buttons act on the source phone instead of locally. " +
                    "Media + volume also intercepts hardware volume keys in the background while streaming.",
                style = MaterialTheme.typography.bodySmall
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = Bus.rxRemap == RemapMode.Off,
                    onClick = { Bus.rxRemap = RemapMode.Off; ReceiverService.syncVolumeRemapStatic() },
                    modifier = Modifier.testTag("rx_remap_off_chip"),
                    label = { Text("Off", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.rxRemap == RemapMode.MediaOnly,
                    onClick = { Bus.rxRemap = RemapMode.MediaOnly; ReceiverService.syncVolumeRemapStatic() },
                    modifier = Modifier.testTag("rx_remap_media_chip"),
                    label = { Text("Media only", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.rxRemap == RemapMode.All,
                    onClick = { Bus.rxRemap = RemapMode.All; ReceiverService.syncVolumeRemapStatic() },
                    modifier = Modifier.testTag("rx_remap_all_chip"),
                    label = { Text("Media + volume", maxLines = 1, softWrap = false) }
                )
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Media controls", style = MaterialTheme.typography.titleSmall)
            Text("Works over every transport. Transport commands need Notification Access on the Sender phone.",
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { ReceiverService.sendCommandStatic(CMD_PREV) },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("rx_prev_button")
                ) { Icon(painterResource(R.drawable.ic_prev), contentDescription = "Previous track") }
                OutlinedButton(
                    onClick = { ReceiverService.sendCommandStatic(if (Bus.rxMediaPaused) CMD_PLAY else CMD_PAUSE) },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("rx_play_pause_button")
                ) {
                    Icon(
                        painterResource(if (Bus.rxMediaPaused) R.drawable.ic_play else R.drawable.ic_pause),
                        contentDescription = if (Bus.rxMediaPaused) "Play" else "Pause"
                    )
                }
                OutlinedButton(
                    onClick = { ReceiverService.sendCommandStatic(CMD_NEXT) },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("rx_next_button")
                ) { Icon(painterResource(R.drawable.ic_next), contentDescription = "Next track") }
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
