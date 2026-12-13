package dev.dapdac

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WirelessProtocolSelector() {
    HorizontalDivider(color = MaterialTheme.colorScheme.surface)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Wireless transport protocol", style = MaterialTheme.typography.labelMedium)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            FilterChip(
                selected = !Bus.useUdpWireless,
                onClick = { Bus.useUdpWireless = false },
                modifier = Modifier.testTag("wireless_tcp_chip"),
                label = { Text("TCP (Reliable)", maxLines = 1, softWrap = false) }
            )
            FilterChip(
                selected = Bus.useUdpWireless,
                onClick = { Bus.useUdpWireless = true },
                modifier = Modifier.testTag("wireless_udp_chip"),
                label = { Text("UDP (Low latency)", maxLines = 1, softWrap = false) }
            )
        }
        Text(
            if (Bus.useUdpWireless) {
                "UDP streams sequenced datagrams with jitter reorder + packet-loss concealment (media commands stay on TCP)."
            } else {
                "TCP guarantees zero packet drops and exact frame order on healthy Wi-Fi."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SenderCaptureFilterCard(
    onOpenAppPicker: () -> Unit,
    onClearPackages: () -> Unit
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Audio capture filter", style = MaterialTheme.typography.titleMedium)
            Text(
                "Control which sound categories and apps are captured. Phone calls, ringtones, and alarms stay on the source phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = Bus.captureMediaOnly,
                    onClick = { Bus.captureMediaOnly = true },
                    modifier = Modifier.testTag("capture_usage_media_chip"),
                    label = { Text("Music only", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = !Bus.captureMediaOnly,
                    onClick = { Bus.captureMediaOnly = false },
                    modifier = Modifier.testTag("capture_usage_all_chip"),
                    label = { Text("Media + Games", maxLines = 1, softWrap = false) }
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onOpenAppPicker,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("select_capture_apps_button")
                ) {
                    val label = if (Bus.capturePackages.isEmpty()) {
                        "Select apps (All)"
                    } else {
                        "Selected apps (${Bus.capturePackages.size})"
                    }
                    Text(label, maxLines = 1, softWrap = false)
                }
                if (Bus.capturePackages.isNotEmpty()) {
                    OutlinedButton(
                        onClick = onClearPackages,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("clear_capture_apps_button")
                    ) {
                        Text("All")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SenderQualityCodecCard() {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Audio quality & codec", style = MaterialTheme.typography.titleMedium)
            Text(
                if (Bus.transport == Transport.BLUETOOTH) {
                    "Bluetooth SPP uses compressed Opus or AAC for reliable bandwidth."
                } else {
                    "PCM is uncompressed lossless (default). Switch to FLAC manually for lossless compression, or Opus/AAC on congested links."
                },
                style = MaterialTheme.typography.bodySmall
            )

            Text("Quick presets", style = MaterialTheme.typography.labelMedium)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                AssistChip(
                    onClick = {
                        if (Bus.transport != Transport.BLUETOOTH) {
                            val targetMax = maxOf(Bus.receiverMaxSampleRateHz, 192000).coerceAtMost(768000)
                            Bus.codec = CodecMode.PCM; Bus.bitDepth = 24
                            Bus.sampleRate = if (targetMax >= 192000) 192000 else 96000
                        }
                    },
                    enabled = Bus.transport != Transport.BLUETOOTH,
                    label = { Text("Hi-Res 24/192", maxLines = 1, softWrap = false) }
                )
                AssistChip(
                    onClick = {
                        if (Bus.transport != Transport.BLUETOOTH) {
                            Bus.codec = CodecMode.PCM; Bus.bitDepth = 16; Bus.sampleRate = 44100
                        }
                    },
                    enabled = Bus.transport != Transport.BLUETOOTH,
                    label = { Text("CD 16/44.1", maxLines = 1, softWrap = false) }
                )
                AssistChip(
                    onClick = {
                        if (Bus.transport != Transport.BLUETOOTH) Bus.codec = CodecMode.PCM
                        Bus.bitDepth = 16; Bus.sampleRate = 48000; Bus.bufferMode = BufferMode.UltraLow
                    },
                    label = { Text("Low latency", maxLines = 1, softWrap = false) }
                )
                AssistChip(
                    onClick = {
                        if (Bus.transport != Transport.BLUETOOTH) Bus.codec = CodecMode.PCM
                        Bus.bitDepth = 24; Bus.sampleRate = 48000
                        Bus.bufferMode = BufferMode.UltraLow
                        Bus.useUdpWireless = true
                    },
                    label = { Text("OBS / PC USB Mixer", maxLines = 1, softWrap = false) }
                )
                AssistChip(
                    onClick = {
                        Bus.codec = CodecMode.OPUS; Bus.codecBitrate = 160_000; Bus.sampleRate = 48000
                    },
                    label = { Text("BT / Saver", maxLines = 1, softWrap = false) }
                )
            }

            if (Bus.transport != Transport.BLUETOOTH) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("Match Receiver DAC sample rate", style = MaterialTheme.typography.titleSmall)
                        val capRate = Bus.foundPeerInfo.values
                            .firstOrNull { it.host in Bus.selectedTargets || it.host == Bus.target }
                            ?.maxSampleRateHz ?: Bus.receiverMaxSampleRateHz
                        Text(
                            "Auto-picks highest lossless rate supported by peer DAC (currently up to ${formatRateKHz(capRate)}).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = Bus.senderAutoMatchRate,
                        onCheckedChange = { Bus.senderAutoMatchRate = it },
                        modifier = Modifier.testTag("sender_auto_match_rate_switch")
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = Bus.codec == CodecMode.PCM && Bus.transport != Transport.BLUETOOTH,
                    onClick = { Bus.codec = CodecMode.PCM },
                    enabled = Bus.transport != Transport.BLUETOOTH,
                    modifier = Modifier.testTag("codec_pcm_chip"),
                    label = { Text("PCM (Lossless)", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.codec == CodecMode.FLAC && Bus.transport != Transport.BLUETOOTH,
                    onClick = { Bus.codec = CodecMode.FLAC },
                    enabled = Bus.transport != Transport.BLUETOOTH,
                    modifier = Modifier.testTag("codec_flac_chip"),
                    label = { Text("FLAC (Lossless)", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.codec == CodecMode.OPUS,
                    onClick = {
                        Bus.codec = CodecMode.OPUS
                        if (Bus.sampleRate !in listOf(48000, 24000, 16000)) Bus.sampleRate = 48000
                    },
                    modifier = Modifier.testTag("codec_opus_chip"),
                    label = { Text("Opus", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.codec == CodecMode.AAC,
                    onClick = {
                        Bus.codec = CodecMode.AAC
                        if (Bus.sampleRate > 48000) Bus.sampleRate = 48000
                    },
                    modifier = Modifier.testTag("codec_aac_chip"),
                    label = { Text("AAC", maxLines = 1, softWrap = false) }
                )
            }

            if (Bus.codec == CodecMode.PCM && Bus.transport != Transport.BLUETOOTH) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    FilterChip(
                        selected = Bus.bitDepth == 16,
                        onClick = { Bus.bitDepth = 16 },
                        modifier = Modifier.testTag("bitdepth_16_chip"),
                        label = { Text("16-bit", maxLines = 1, softWrap = false) }
                    )
                    FilterChip(
                        selected = Bus.bitDepth == 24,
                        onClick = { Bus.bitDepth = 24 },
                        modifier = Modifier.testTag("bitdepth_24_chip"),
                        label = { Text("24-bit PCM", maxLines = 1, softWrap = false) }
                    )
                    FilterChip(
                        selected = Bus.bitDepth == 32,
                        onClick = { Bus.bitDepth = 32 },
                        modifier = Modifier.testTag("bitdepth_32f_chip"),
                        label = { Text("32-bit float", maxLines = 1, softWrap = false) }
                    )
                }
            } else if (Bus.codec == CodecMode.FLAC && Bus.transport != Transport.BLUETOOTH) {
                Text(
                    "Manual lossless FLAC compression (16-bit PCM). Never applied automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    FilterChip(Bus.codecBitrate == 96_000, { Bus.codecBitrate = 96_000 }, label = { Text("96 kbps", maxLines = 1, softWrap = false) })
                    FilterChip(Bus.codecBitrate == 160_000, { Bus.codecBitrate = 160_000 }, label = { Text("160 kbps", maxLines = 1, softWrap = false) })
                    FilterChip(Bus.codecBitrate == 256_000, { Bus.codecBitrate = 256_000 }, label = { Text("256 kbps", maxLines = 1, softWrap = false) })
                }
            }

            val selectedPeerMax = Bus.foundPeerInfo.values
                .firstOrNull { it.host in Bus.selectedTargets || it.host == Bus.target }
                ?.maxSampleRateHz ?: 0
            val rateCeiling = maxOf(Bus.receiverMaxSampleRateHz, selectedPeerMax, Bus.sampleRate, 192000).coerceAtMost(768000)

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if ((Bus.codec == CodecMode.PCM || Bus.codec == CodecMode.FLAC) && Bus.transport != Transport.BLUETOOTH) {
                    AudioHalHelper.ratesUpTo(rateCeiling).reversed().forEach { rateHz ->
                        FilterChip(
                            selected = Bus.sampleRate == rateHz,
                            onClick = { Bus.sampleRate = rateHz },
                            modifier = Modifier.testTag("sample_rate_${rateHz}_chip"),
                            label = { Text(formatRateKHz(rateHz), maxLines = 1, softWrap = false) }
                        )
                    }
                    FilterChip(Bus.sampleRate == 32000, { Bus.sampleRate = 32000 }, label = { Text("32 kHz", maxLines = 1, softWrap = false) })
                } else {
                    FilterChip(Bus.sampleRate == 48000, { Bus.sampleRate = 48000 }, label = { Text("High · 48k", maxLines = 1, softWrap = false) })
                    if (Bus.codec != CodecMode.OPUS) {
                        FilterChip(Bus.sampleRate == 44100, { Bus.sampleRate = 44100 }, label = { Text("CD · 44.1k", maxLines = 1, softWrap = false) })
                        FilterChip(Bus.sampleRate == 32000, { Bus.sampleRate = 32000 }, label = { Text("Med · 32k", maxLines = 1, softWrap = false) })
                    }
                }
                FilterChip(Bus.sampleRate == 24000, { Bus.sampleRate = 24000 }, label = { Text("24 kHz", maxLines = 1, softWrap = false) })
                FilterChip(Bus.sampleRate == 16000, { Bus.sampleRate = 16000 }, label = { Text("16 kHz", maxLines = 1, softWrap = false) })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MuteModeControlCard() {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Mute phone speaker", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (Bus.txRestoreVolumeOnStop) {
                            "Applies live mid-stream and restores original speaker volume on deliberate stop"
                        } else {
                            "Applies live mid-stream; keeps muted floor on stop (safety lock)"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(Bus.mute, { Bus.mute = it }, modifier = Modifier.testTag("settings_mute_switch"))
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = Bus.muteMode == MuteMode.SessionAndMinVol,
                    onClick = { Bus.muteMode = MuteMode.SessionAndMinVol },
                    modifier = Modifier.testTag("mute_mode_session_min_chip"),
                    label = { Text("Session + Vol 1", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.muteMode == MuteMode.SessionOnly,
                    onClick = { Bus.muteMode = MuteMode.SessionOnly },
                    modifier = Modifier.testTag("mute_mode_session_only_chip"),
                    label = { Text("Session only", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.muteMode == MuteMode.StrictZeroSessionOnly,
                    onClick = { Bus.muteMode = MuteMode.StrictZeroSessionOnly },
                    modifier = Modifier.testTag("mute_mode_strict_session_chip"),
                    label = { Text("Strict zero (Session)", maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = Bus.muteMode == MuteMode.StrictZero,
                    onClick = { Bus.muteMode = MuteMode.StrictZero },
                    modifier = Modifier.testTag("mute_mode_strict_system_chip"),
                    label = { Text("Strict zero (System)", maxLines = 1, softWrap = false) }
                )
            }

            Text(
                when (Bus.muteMode) {
                    MuteMode.SessionAndMinVol ->
                        "Mutes active music session(s) and keeps system media volume at 1 so playback capture never goes silent."
                    MuteMode.SessionOnly ->
                        "Attenuates active music session(s) without touching phone media, notification, ringtone, or alarm volumes."
                    MuteMode.StrictZeroSessionOnly ->
                        "Forces maximum session-level silence (-200 dB + limiter) strictly on active music session(s) only. Notifications, ringtones, alarms, and other apps' volumes stay completely untouched."
                    MuteMode.StrictZero ->
                        "Hard-locks phone media volume (STREAM_MUSIC) to 0. Mutes all media, games, and videos on the phone speaker—notifications, ringtones, and alarms still play normally unless your device links those volumes (some devices silence captured audio at 0)."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

