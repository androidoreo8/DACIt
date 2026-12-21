package dev.dapdac

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Controls for Android-to-PC microphone streaming (gain, mute, mono/stereo,
 * AEC/NS/AGC, codec, bitrate, transport, and dedicated port 7348).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MicSettingsCard(
    act: MainActivity,
    showStandaloneUplinkButton: Boolean = false
) {
    val micSnap by TelemetryStore.micTelemetry.collectAsState()
    val txSnap by TelemetryStore.txTelemetry.collectAsState()
    val displayLevel = if (Bus.micUplinkOn) micSnap.level else txSnap.level
    val displayInfo = if (Bus.micUplinkOn) micSnap.info else txSnap.info

    DacCard(modifier = Modifier.testTag("mic_settings_card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Microphone uplink", style = MaterialTheme.typography.titleSmall)
                    Text(
                        displayInfo.ifBlank { Bus.micStatus.ifBlank { "Ready to stream Android mic to PC" } },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                FilledTonalIconButton(
                    onClick = {
                        Bus.micMuted = !Bus.micMuted
                        Prefs.scheduleSave(act)
                    },
                    modifier = Modifier.testTag("mic_mute_button")
                ) {
                    Icon(
                        painterResource(if (Bus.micMuted) R.drawable.ic_vol_off else R.drawable.ic_vol_up),
                        contentDescription = if (Bus.micMuted) "Unmute microphone" else "Mute microphone",
                        tint = if (Bus.micMuted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                }
            }

            AudioLevelMeter(level = if (Bus.micMuted) 0f else displayLevel)

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Gain ${Bus.micGainPct}%",
                    style = MonoMetricStyle,
                    modifier = Modifier.width(86.dp)
                )
                Slider(
                    value = Bus.micGainPct.toFloat(),
                    onValueChange = { Bus.micGainPct = it.roundToInt().coerceIn(0, 200) },
                    valueRange = 0f..200f,
                    modifier = Modifier.weight(1f).testTag("mic_gain_slider")
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = Bus.micMono,
                    onClick = { Bus.micMono = !Bus.micMono; Prefs.scheduleSave(act) },
                    modifier = Modifier.testTag("mic_mono_chip"),
                    label = { Text(if (Bus.micMono) "Mono (1ch)" else "Stereo (2ch)", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.micUseVoiceSource,
                    onClick = { Bus.micUseVoiceSource = !Bus.micUseVoiceSource; Prefs.scheduleSave(act) },
                    modifier = Modifier.testTag("mic_voice_source_chip"),
                    label = { Text("Voice mode", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.micEchoCancel,
                    onClick = { Bus.micEchoCancel = !Bus.micEchoCancel; Prefs.scheduleSave(act) },
                    modifier = Modifier.testTag("mic_aec_chip"),
                    label = { Text("Echo cancel", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.micNoiseSuppress,
                    onClick = { Bus.micNoiseSuppress = !Bus.micNoiseSuppress; Prefs.scheduleSave(act) },
                    modifier = Modifier.testTag("mic_ns_chip"),
                    label = { Text("Noise suppr.", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.micAgc,
                    onClick = { Bus.micAgc = !Bus.micAgc; Prefs.scheduleSave(act) },
                    modifier = Modifier.testTag("mic_agc_chip"),
                    label = { Text("AGC", maxLines = 1, softWrap = false) }
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

            Text("Mic codec & port", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = Bus.micCodec == CodecMode.OPUS,
                    onClick = { Bus.micCodec = CodecMode.OPUS; Prefs.scheduleSave(act) },
                    modifier = Modifier.testTag("mic_codec_opus_chip"),
                    label = { Text("Opus", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.micCodec == CodecMode.AAC,
                    onClick = { Bus.micCodec = CodecMode.AAC; Prefs.scheduleSave(act) },
                    modifier = Modifier.testTag("mic_codec_aac_chip"),
                    label = { Text("AAC-LC", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.micCodec == CodecMode.PCM,
                    onClick = { Bus.micCodec = CodecMode.PCM; Prefs.scheduleSave(act) },
                    modifier = Modifier.testTag("mic_codec_pcm_chip"),
                    label = { Text("PCM 16-bit", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.micUseUdp && !Bus.adbTunnelEnabled,
                    onClick = {
                        if (!Bus.adbTunnelEnabled) {
                            Bus.micUseUdp = !Bus.micUseUdp
                            Prefs.scheduleSave(act)
                        }
                    },
                    enabled = !Bus.adbTunnelEnabled,
                    modifier = Modifier.testTag("mic_udp_chip"),
                    label = { Text(if (Bus.micUseUdp && !Bus.adbTunnelEnabled) "UDP" else "TCP", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.micUsePort7348,
                    onClick = { Bus.micUsePort7348 = !Bus.micUsePort7348; Prefs.scheduleSave(act) },
                    modifier = Modifier.testTag("mic_port_chip"),
                    label = { Text(if (Bus.micUsePort7348) "Port :7348" else "Legacy :7345", maxLines = 1, softWrap = false) }
                )
            }

            if (Bus.micCodec != CodecMode.PCM) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(48_000, 64_000, 96_000, 128_000).forEach { bps ->
                        FilterChip(
                            selected = Bus.micBitrate == bps,
                            onClick = { Bus.micBitrate = bps; Prefs.scheduleSave(act) },
                            label = { Text("${bps / 1000} kbps", maxLines = 1, softWrap = false) }
                        )
                    }
                }
            }

            if (showStandaloneUplinkButton) {
                ToggleButton(
                    on = Bus.micUplinkOn,
                    onLabel = "Stop Mic Uplink",
                    offLabel = "Start Mic Uplink Only",
                    testTag = "standalone_mic_uplink_button"
                ) { act.toggleMicUplink() }
            }
        }
    }
}

/**
 * One-tap USB ADB Tunnel card pointing DACIt traffic at 127.0.0.1 over TCP
 * without needing Wi-Fi or Windows driver changes.
 */
@Composable
fun AdbTunnelCard(act: MainActivity) {
    DacCard(
        modifier = Modifier.testTag("adb_tunnel_card"),
        containerColor = if (Bus.adbTunnelEnabled) {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.25f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        }
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        painterResource(R.drawable.ic_usb),
                        contentDescription = null,
                        tint = if (Bus.adbTunnelEnabled) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Column {
                        Text("USB (ADB Tunnel)", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (Bus.adbTunnelEnabled) "Loopback 127.0.0.1 · TCP (:7345 / :7347 / :7348)"
                            else "Ultra-low-latency wired PC link via adb reverse/forward",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Switch(
                    checked = Bus.adbTunnelEnabled,
                    onCheckedChange = { act.toggleAdbTunnel() },
                    modifier = Modifier.testTag("adb_tunnel_switch")
                )
            }
            if (Bus.adbTunnelEnabled) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Text(
                        "On Windows, click Setup ADB Tunnel in DACIt.Desktop or run:\n" +
                            "adb reverse tcp:7345 tcp:7345\n" +
                            "adb reverse tcp:7347 tcp:7347\n" +
                            "adb forward tcp:7348 tcp:7348",
                        style = MonoMetricStyle,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }
}

/**
 * Full-duplex simultaneous PC Speaker (:7345) + Android Mic (:7348) card.
 */
@Composable
fun DuplexRelayCard(act: MainActivity) {
    val micSnap by TelemetryStore.micTelemetry.collectAsState()
    var hostInput by remember(Bus.adbTunnelEnabled, Bus.micTargetHost) {
        mutableStateOf(
            if (Bus.adbTunnelEnabled) "127.0.0.1"
            else Bus.micTargetHost.ifBlank { Bus.target }
        )
    }

    DacCard(
        modifier = Modifier.testTag("duplex_relay_card"),
        containerColor = if (Bus.duplexActive || (Bus.rxOn && Bus.micUplinkOn)) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.22f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        }
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Two-Way Relay (PC Speaker + Mic)", style = MaterialTheme.typography.titleSmall)
                    Text(
                        when {
                            Bus.rxOn && Bus.micUplinkOn -> "Full-duplex active · Speaker :7345 + Mic :7348"
                            Bus.micUplinkOn -> Bus.micStatus
                            else -> "Listen to PC audio while sending your mic back simultaneously."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (Bus.micUplinkOn) {
                    FilledTonalIconButton(
                        onClick = {
                            Bus.micMuted = !Bus.micMuted
                            Prefs.scheduleSave(act)
                        },
                        modifier = Modifier.testTag("duplex_mic_mute_button")
                    ) {
                        Icon(
                            painterResource(if (Bus.micMuted) R.drawable.ic_vol_off else R.drawable.ic_vol_up),
                            contentDescription = if (Bus.micMuted) "Unmute mic" else "Mute mic",
                            tint = if (Bus.micMuted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            if (Bus.micUplinkOn) {
                AudioLevelMeter(level = if (Bus.micMuted) 0f else micSnap.level)
            }

            if (!Bus.adbTunnelEnabled) {
                OutlinedTextField(
                    value = hostInput,
                    onValueChange = {
                        hostInput = it
                        Bus.micTargetHost = it.trim()
                    },
                    singleLine = true,
                    label = { Text("PC IP address for mic uplink") },
                    placeholder = { Text("e.g. 192.168.1.50") },
                    modifier = Modifier.fillMaxWidth().testTag("duplex_pc_host_input")
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(Modifier.weight(1f)) {
                    ToggleButton(
                        on = Bus.duplexActive || (Bus.rxOn && Bus.micUplinkOn),
                        onLabel = "Stop Two-Way",
                        offLabel = "Start Two-Way",
                        testTag = "duplex_toggle_button"
                    ) {
                        act.toggleDuplexRelay(if (Bus.adbTunnelEnabled) "127.0.0.1" else hostInput)
                    }
                }
            }
            if (!Bus.micUplinkOn && !Bus.rxOn) {
                OutlinedButton(
                    onClick = { act.toggleMicUplink(if (Bus.adbTunnelEnabled) "127.0.0.1" else hostInput) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("duplex_mic_only_button")
                ) {
                    Text("Send Mic Only (Port :${if (Bus.micUsePort7348) MIC_PORT else PORT})")
                }
            }
        }
    }
}
