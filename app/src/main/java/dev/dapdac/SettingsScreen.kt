package dev.dapdac

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(act: MainActivity) {
    var showCaptureAppsDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        AudioHalHelper.inspectOutputHal(act)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("settings_lazy_column"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        item(key = "settings_startup") {
            DacCard(modifier = Modifier.testTag("settings_startup_card")) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Startup & auto-reconnect", style = MaterialTheme.typography.titleMedium)

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Auto-reconnect on startup", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Restores your last active Receiver/Player/Sender mode (never opens into Settings) and reconnects chosen transport/devices automatically.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = Bus.autoReconnectStartup,
                            onCheckedChange = { Bus.autoReconnectStartup = it },
                            modifier = Modifier.testTag("startup_auto_reconnect_switch")
                        )
                    }

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Auto-start Receiver on boot", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Starts listening automatically when the Receiver powers on (tap notification fallback on Android 15+).",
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
                }
            }
        }

        item(key = "settings_dsp") {
            DspSettingsCard(act = act)
        }

        item(key = "settings_usb_dac") {
            DacCard(modifier = Modifier.testTag("settings_usb_dac_card")) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Receiver USB DAC & output", style = MaterialTheme.typography.titleMedium)
                            Text(
                                Bus.rxActiveOutputLabel.ifBlank { Bus.halSummary.ifBlank { "Checking audio outputs…" } },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(
                            onClick = { AudioHalHelper.inspectOutputHal(act) },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("refresh_outputs_button")
                        ) { Text("Refresh") }
                    }

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Auto-route to USB DAC dongle", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Routes Receiver playback directly to a connected USB-C/OTG DAC dongle and matches its native sample rates.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = Bus.rxUsbDacAutoRoute,
                            onCheckedChange = { Bus.rxUsbDacAutoRoute = it },
                            modifier = Modifier.testTag("rx_usb_dac_auto_switch")
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Preferred output device", style = MaterialTheme.typography.labelMedium)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            FilterChip(
                                selected = Bus.rxOutputDeviceKey == "auto",
                                onClick = { Bus.rxOutputDeviceKey = "auto" },
                                modifier = Modifier.testTag("rx_output_auto_chip"),
                                label = {
                                    Text(
                                        if (Bus.rxUsbDacAutoRoute) "Auto (USB DAC first)" else "System default",
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            )
                            Bus.rxOutputDevices.forEach { dev ->
                                val suffix = when {
                                    dev.isUsbDac && dev.supportsBitPerfect -> " · USB DAC (Bit-Perfect)"
                                    dev.isUsbDac -> " · USB DAC"
                                    else -> " · ${dev.typeLabel}"
                                }
                                FilterChip(
                                    selected = Bus.rxOutputDeviceKey == dev.key,
                                    onClick = { Bus.rxOutputDeviceKey = dev.key },
                                    label = { Text("${dev.label}$suffix", maxLines = 1, softWrap = false) }
                                )
                            }
                        }
                    }

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Pause if USB DAC unplugged", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "When off, falls back seamlessly to headphones or speaker if your USB DAC is disconnected mid-stream.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = Bus.rxUsbDacPauseOnUnplug,
                            onCheckedChange = { Bus.rxUsbDacPauseOnUnplug = it },
                            modifier = Modifier.testTag("rx_usb_unplug_pause_switch")
                        )
                    }
                }
            }
        }

        item(key = "settings_calibration") {
            DacCard(modifier = Modifier.testTag("settings_calibration_card")) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Latency calibration & clock drift", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Runs an RTT ping-pong sweep across active Network/Hotspot Receivers and automatically aligns multi-receiver delays.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = { SenderService.runLatencyCalibration() },
                        enabled = Bus.txOn && !Bus.isCalibrating,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("run_calibration_button")
                    ) {
                        if (Bus.isCalibrating) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("Calibrating…")
                        } else {
                            Text(if (Bus.txOn) "Measure RTT & auto-align delays" else "Start streaming to calibrate")
                        }
                    }

                    if (Bus.calibrationStats.isNotEmpty()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
                        Bus.calibrationStats.forEach { stat ->
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(stat.host, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "RTT ${"%.1f".format(stat.rttMs)} ms · Jitter ${"%.1f".format(stat.jitterMs)} ms · Trim +${stat.recommendedDelayMs} ms",
                                    style = MonoMetricStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        item(key = "settings_seek") {
            DacCard(modifier = Modifier.testTag("settings_seek_card")) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Long-press seek & player compatibility", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Hold Prev/Next on screen or on physical Receiver buttons to seek. Short taps still skip tracks.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Text("Seek curve", style = MaterialTheme.typography.labelMedium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = !Bus.seekExponential,
                            onClick = { Bus.seekExponential = false },
                            modifier = Modifier.testTag("seek_fixed_chip"),
                            label = { Text("Fixed (±${Bus.seekStepSec}s)", maxLines = 1, softWrap = false) }
                        )
                        FilterChip(
                            selected = Bus.seekExponential,
                            onClick = { Bus.seekExponential = true },
                            modifier = Modifier.testTag("seek_exp_chip"),
                            label = { Text("Exponential (1x → 10x)", maxLines = 1, softWrap = false) }
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Base seek step: ±${Bus.seekStepSec}s", style = MonoMetricStyle)
                        Slider(
                            value = Bus.seekStepSec.toFloat(),
                            onValueChange = { Bus.seekStepSec = it.roundToInt().coerceIn(1, 30) },
                            valueRange = 1f..30f,
                            modifier = Modifier.testTag("seek_step_slider")
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            listOf(2, 5, 10, 30).forEach { sec ->
                                FilterChip(
                                    selected = Bus.seekStepSec == sec,
                                    onClick = { Bus.seekStepSec = sec },
                                    label = { Text("${sec}s", maxLines = 1, softWrap = false) }
                                )
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Hold repeat speed: ${Bus.seekRepeatMs} ms", style = MonoMetricStyle)
                        Slider(
                            value = Bus.seekRepeatMs.toFloat(),
                            onValueChange = { Bus.seekRepeatMs = it.roundToInt().coerceIn(50, 1500) },
                            valueRange = 50f..1500f,
                            modifier = Modifier.testTag("seek_repeat_slider")
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            listOf(
                                50 to "Instant (50 ms)",
                                150 to "Smooth (150 ms)",
                                500 to "Default (500 ms)",
                                1000 to "Slow (1000 ms)"
                            ).forEach { (ms, lbl) ->
                                FilterChip(
                                    selected = Bus.seekRepeatMs == ms,
                                    onClick = { Bus.seekRepeatMs = ms },
                                    label = { Text(lbl, maxLines = 1, softWrap = false) }
                                )
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Player seek protocol", style = MaterialTheme.typography.labelMedium)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            FilterChip(
                                selected = Bus.seekProtocol == SeekProtocol.Auto,
                                onClick = { Bus.seekProtocol = SeekProtocol.Auto },
                                modifier = Modifier.testTag("seek_proto_auto_chip"),
                                label = { Text("Auto (Smart)", maxLines = 1, softWrap = false) }
                            )
                            FilterChip(
                                selected = Bus.seekProtocol == SeekProtocol.SeekTo,
                                onClick = { Bus.seekProtocol = SeekProtocol.SeekTo },
                                modifier = Modifier.testTag("seek_proto_seekto_chip"),
                                label = { Text("Position (seekTo)", maxLines = 1, softWrap = false) }
                            )
                            FilterChip(
                                selected = Bus.seekProtocol == SeekProtocol.TransportFF,
                                onClick = { Bus.seekProtocol = SeekProtocol.TransportFF },
                                modifier = Modifier.testTag("seek_proto_ff_chip"),
                                label = { Text("Transport FF/RW", maxLines = 1, softWrap = false) }
                            )
                            FilterChip(
                                selected = Bus.seekProtocol == SeekProtocol.MediaKey,
                                onClick = { Bus.seekProtocol = SeekProtocol.MediaKey },
                                modifier = Modifier.testTag("seek_proto_key_chip"),
                                label = { Text("Media key", maxLines = 1, softWrap = false) }
                            )
                        }
                    }
                }
            }
        }

        item(key = "settings_codec") {
            SenderQualityCodecCard()
        }

        item(key = "settings_capture_filter") {
            SenderCaptureFilterCard(
                onOpenAppPicker = { showCaptureAppsDialog = true },
                onClearPackages = {
                    Bus.capturePackages.clear()
                    Prefs.save(act)
                }
            )
        }

        item(key = "settings_mute_mode") {
            MuteModeControlCard()
        }

        item(key = "settings_wireless_buffer") {
            DacCard {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Wireless protocol & jitter buffer", style = MaterialTheme.typography.titleMedium)
                    WirelessProtocolSelector()
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Receiver jitter buffer mode", style = MaterialTheme.typography.titleSmall)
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
                                    style = MonoMetricStyle,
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
                }
            }
        }

        item(key = "settings_hal_channel") {
            DacCard {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Receiver HAL & channels", style = MaterialTheme.typography.titleMedium)
                        TextButton(
                            onClick = { act.openDiagnostics() },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text("HAL details") }
                    }

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Direct / Bit-Perfect output (USB/HAL)", style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (Bus.halSupportsBitPerfect) "USB DAC BIT_PERFECT HAL detected. Bypasses mixer when EQ & crossfeed are off."
                                else "Bypasses float mixer & resampling when EQ & crossfeed are off.",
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
                                "When off, keeps your Receiver's current volume untouched when a stream starts.",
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

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Mono downmix", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Sums stereo L/R into both channels (uses float output).",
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
                            if (abs(Bus.rxBalance) > 0.02f) {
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
        }

        item(key = "settings_hardware_remap") {
            DacCard {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Hardware button remapping", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Remap Receiver buttons to control the source phone instead of locally. Media + volume also intercepts background volume keys while streaming.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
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

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Remap phone volume/media buttons (Sender)", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "While streaming, this phone's volume and media keys control the Receiver.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = Bus.remapButtons,
                            onCheckedChange = { Bus.remapButtons = it },
                            modifier = Modifier.testTag("tx_remap_switch")
                        )
                    }
                }
            }
        }
    }

    if (showCaptureAppsDialog) {
        CaptureAppsDialog(act = act, onDismiss = { showCaptureAppsDialog = false })
    }
}
