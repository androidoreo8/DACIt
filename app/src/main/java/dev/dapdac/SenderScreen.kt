package dev.dapdac

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SenderScreen(act: MainActivity) {
    var editingSaved by remember { mutableStateOf<SavedReceiver?>(null) }
    var showSavePresetDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        act.scan(force = false)
        act.refreshUsb(force = false)
        BluetoothSppHelper.syncAdapterState(act)
        if (Bus.transport == Transport.BLUETOOTH && hasBluetoothPermission(act) && Bus.btAdapterEnabled) {
            BluetoothSppHelper.refreshPairedDevices(act)
        }
    }

    val netTargets = act.resolvedNetworkTargets()
    val txTransportRows = listOf(
        TransportConnRow(
            name = "USB",
            stateLabel = when {
                Bus.txOn && Bus.txConnectedTransport == Transport.USB -> Bus.txConnectedDetail.ifBlank { "Connected" }
                Bus.txOn && Bus.transport == Transport.USB -> "Connecting"
                Bus.usbSel.isNotBlank() -> "Ready"
                else -> "Disconnected"
            },
            tone = when {
                Bus.txOn && Bus.txConnectedTransport == Transport.USB -> ConnTone.CONNECTED
                Bus.txOn && Bus.transport == Transport.USB -> ConnTone.WAITING
                Bus.usbSel.isNotBlank() -> ConnTone.LISTENING
                else -> ConnTone.OFF
            }
        ),
        TransportConnRow(
            name = "Network",
            stateLabel = when {
                Bus.txOn && Bus.txConnectedTransport == Transport.NETWORK ->
                    Bus.txConnectedDetail.ifBlank { "Connected" }
                Bus.txOn && Bus.transport == Transport.NETWORK -> "Connecting"
                netTargets.isNotEmpty() -> "Ready (${netTargets.size})"
                else -> "Disconnected"
            },
            tone = when {
                Bus.txOn && Bus.txConnectedTransport == Transport.NETWORK -> ConnTone.CONNECTED
                Bus.txOn && Bus.transport == Transport.NETWORK -> ConnTone.WAITING
                netTargets.isNotEmpty() -> ConnTone.LISTENING
                else -> ConnTone.OFF
            }
        ),
        TransportConnRow(
            name = "Direct",
            stateLabel = when {
                Bus.txOn && Bus.txConnectedTransport == Transport.DIRECT ->
                    Bus.txConnectedDetail.ifBlank { "Connected" }
                Bus.p2pGroupIp.isNotBlank() -> "Peer (${Bus.p2pGroupIp})"
                Bus.transport == Transport.DIRECT -> Bus.p2pStatus
                else -> "Off"
            },
            tone = when {
                Bus.txOn && Bus.txConnectedTransport == Transport.DIRECT -> ConnTone.CONNECTED
                Bus.p2pGroupIp.isNotBlank() -> ConnTone.LISTENING
                Bus.txOn && Bus.transport == Transport.DIRECT -> ConnTone.WAITING
                else -> ConnTone.OFF
            }
        ),
        TransportConnRow(
            name = "Hotspot",
            stateLabel = when {
                Bus.txOn && Bus.txConnectedTransport == Transport.HOTSPOT -> Bus.txConnectedDetail.ifBlank { "Connected" }
                Bus.txOn && Bus.transport == Transport.HOTSPOT -> "Connecting"
                Bus.hotspotHost.isNotBlank() -> "Ready"
                else -> "Disconnected"
            },
            tone = when {
                Bus.txOn && Bus.txConnectedTransport == Transport.HOTSPOT -> ConnTone.CONNECTED
                Bus.txOn && Bus.transport == Transport.HOTSPOT -> ConnTone.WAITING
                Bus.hotspotHost.isNotBlank() -> ConnTone.LISTENING
                else -> ConnTone.OFF
            }
        ),
        TransportConnRow(
            name = "Bluetooth",
            stateLabel = when {
                Bus.txOn && Bus.txConnectedTransport == Transport.BLUETOOTH -> Bus.txConnectedDetail.ifBlank { "Connected" }
                Bus.txOn && Bus.transport == Transport.BLUETOOTH -> "Connecting"
                !Bus.btAdapterEnabled -> "BT Off"
                Bus.btTargetAddress.isNotBlank() -> "Ready"
                else -> "Disconnected"
            },
            tone = when {
                Bus.txOn && Bus.txConnectedTransport == Transport.BLUETOOTH -> ConnTone.CONNECTED
                Bus.txOn && Bus.transport == Transport.BLUETOOTH -> ConnTone.WAITING
                Bus.btAdapterEnabled && Bus.btTargetAddress.isNotBlank() -> ConnTone.LISTENING
                else -> ConnTone.OFF
            }
        )
    )

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("sender_lazy_column"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 16.dp)
    ) {
        item(key = "tx_status") {
            StatusCard("Sender status", Bus.txStatus, connections = txTransportRows)
        }

        item(key = "tx_telemetry") {
            TxAudioTelemetryCard(title = "Capture telemetry")
        }

        item(key = "tx_source_mode") {
            DacCard(modifier = Modifier.testTag("tx_source_mode_card")) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Audio source", style = MaterialTheme.typography.titleSmall)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = Bus.streamSourceMode == StreamSourceMode.SystemAudio,
                            onClick = { Bus.streamSourceMode = StreamSourceMode.SystemAudio },
                            modifier = Modifier.testTag("source_system_chip"),
                            label = { Text("System Audio (All Apps)", maxLines = 1, softWrap = false) }
                        )
                        FilterChip(
                            selected = Bus.streamSourceMode == StreamSourceMode.LocalPlayer,
                            onClick = { Bus.streamSourceMode = StreamSourceMode.LocalPlayer },
                            modifier = Modifier.testTag("source_local_player_chip"),
                            label = { Text("Bit-Perfect Player (${LocalPlayerEngine.queue.size})", maxLines = 1, softWrap = false) }
                        )
                        FilterChip(
                            selected = Bus.streamSourceMode == StreamSourceMode.UsbPcBridge,
                            onClick = { Bus.streamSourceMode = StreamSourceMode.UsbPcBridge },
                            modifier = Modifier.testTag("source_usb_pc_bridge_chip"),
                            label = { Text("PC USB Bridge -> RX", maxLines = 1, softWrap = false) }
                        )
                        FilterChip(
                            selected = Bus.streamSourceMode == StreamSourceMode.Microphone,
                            onClick = { Bus.streamSourceMode = StreamSourceMode.Microphone },
                            modifier = Modifier.testTag("source_microphone_chip"),
                            label = { Text("Microphone", maxLines = 1, softWrap = false) }
                        )
                    }
                    if (Bus.streamSourceMode == StreamSourceMode.LocalPlayer) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                if (LocalPlayerEngine.queue.isEmpty()) "Queue is empty — add lossless tracks in Player tab."
                                else "Plays natively without MediaProjection.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f).padding(end = 8.dp)
                            )
                            TextButton(
                                onClick = { act.onTabSelected(2) },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("tx_open_player_button")
                            ) { Text("Open Player") }
                        }
                    } else if (Bus.streamSourceMode == StreamSourceMode.UsbPcBridge) {
                        Text(
                            Bus.usbPcBridgeStatus.ifBlank {
                                "Plug Windows PC into this phone's USB port (AOA) to bridge PC audio wirelessly or over Bluetooth to any Receiver."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else if (Bus.streamSourceMode == StreamSourceMode.Microphone) {
                        Text(
                            "Streams your phone microphone directly to a PC or another DACIt Receiver without MediaProjection.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        if (Bus.streamSourceMode == StreamSourceMode.Microphone) {
            item(key = "tx_mic_settings") {
                MicSettingsCard(act = act, showStandaloneUplinkButton = false)
            }
        }

        item(key = "tx_adb_tunnel") {
            AdbTunnelCard(act = act)
        }

        item(key = "tx_presets") {
            DacCard(modifier = Modifier.testTag("tx_presets_card")) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("One-tap presets & Quick Tile", style = MaterialTheme.typography.titleSmall)
                        TextButton(
                            onClick = { showSavePresetDialog = true },
                            modifier = Modifier.heightIn(min = 48.dp).testTag("save_preset_button")
                        ) { Text("+ Save setup") }
                    }
                    if (Bus.presets.isEmpty()) {
                        Text(
                            "Save a transport + target + codec setup for instant one-tap recall and Quick Settings tile launching.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Bus.presets.forEach { preset ->
                                val isActive = Bus.activePresetId == preset.id
                                val isPinned = Bus.pinnedTilePresetId == preset.id
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isActive) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surfaceContainer
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(start = 6.dp)
                                    ) {
                                        TextButton(
                                            onClick = {
                                                Prefs.applyPreset(act, preset)
                                                Toast.makeText(act, "Applied ${preset.name}", Toast.LENGTH_SHORT).show()
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp)
                                        ) {
                                            Text(
                                                "${preset.name} · ${preset.transport.name}",
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                Bus.pinnedTilePresetId = if (isPinned) "" else preset.id
                                                Prefs.scheduleSave(act)
                                                Toast.makeText(
                                                    act,
                                                    if (isPinned) "Unpinned from Quick Tile" else "Pinned ${preset.name} to Quick Tile",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) {
                                            Icon(
                                                painterResource(if (isPinned) R.drawable.ic_star else R.drawable.ic_star_outline),
                                                contentDescription = if (isPinned) "Unpin from Quick Settings tile" else "Pin to Quick Settings tile",
                                                tint = if (isPinned) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                Bus.presets.removeAll { it.id == preset.id }
                                                if (Bus.activePresetId == preset.id) Bus.activePresetId = ""
                                                if (Bus.pinnedTilePresetId == preset.id) Bus.pinnedTilePresetId = ""
                                                Prefs.scheduleSave(act)
                                            },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) {
                                            Icon(
                                                painterResource(R.drawable.ic_delete),
                                                contentDescription = "Delete preset ${preset.name}"
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (!act.isNotificationGranted() && Bus.streamSourceMode == StreamSourceMode.SystemAudio) {
            item(key = "tx_notif_banner") {
                DacCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Notification access needed", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Media controls and reliable per-app muting need Notification Access. Grant it once in Android Settings.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton({ act.openAppInfo() }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("Open app info (allow restricted settings)")
                        }
                        OutlinedButton({ act.openNotificationSettings() }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("Open notification access settings")
                        }
                    }
                }
            }
        }

        item(key = "tx_transports") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TransportChip("USB", Bus.transport == Transport.USB, R.drawable.ic_usb, "transport_usb_chip") {
                    Bus.transport = Transport.USB
                }
                TransportChip("Network", Bus.transport == Transport.NETWORK, R.drawable.ic_wifi, "transport_network_chip") {
                    Bus.transport = Transport.NETWORK
                }
                TransportChip("Direct", Bus.transport == Transport.DIRECT, R.drawable.ic_wifi, "transport_direct_chip") {
                    Bus.transport = Transport.DIRECT
                }
                TransportChip("Hotspot", Bus.transport == Transport.HOTSPOT, R.drawable.ic_hotspot, "transport_hotspot_chip") {
                    Bus.transport = Transport.HOTSPOT
                }
                TransportChip("Bluetooth", Bus.transport == Transport.BLUETOOTH, R.drawable.ic_bluetooth, "transport_bt_chip") {
                    Bus.transport = Transport.BLUETOOTH
                    if (Bus.codec == CodecMode.PCM || Bus.codec == CodecMode.FLAC) {
                        Bus.codec = CodecMode.OPUS
                        if (Bus.sampleRate !in listOf(48000, 24000, 16000)) Bus.sampleRate = 48000
                    }
                    act.ensureBluetoothEnabledAndRun()
                }
            }
        }

        item(key = "tx_target_card") {
            DacCard {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Target Receiver", style = MaterialTheme.typography.titleMedium)
                    when (Bus.transport) {
                        Transport.USB -> {
                            if (Bus.usbDevs.isEmpty()) {
                                Text(
                                    "No USB device detected. Plug the Receiver in to auto-detect, or tap Refresh.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Bus.usbDevs.forEach { (id, label) ->
                                FilterChip(Bus.usbSel == id, { Bus.usbSel = id }, label = { Text(label) })
                            }
                            OutlinedButton({ act.refreshUsb(force = true) }, Modifier.heightIn(min = 48.dp)) {
                                Text("Refresh devices")
                            }
                        }

                        Transport.NETWORK, Transport.DIRECT -> {
                            if (Bus.transport == Transport.DIRECT) {
                                Text(
                                    "Wi-Fi Direct (P2P): ${Bus.p2pStatus}" +
                                        (Bus.p2pGroupIp.takeIf { it.isNotBlank() }?.let { " · Peer $it" } ?: ""),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                OutlinedButton(
                                    onClick = {
                                        WifiDirectHelper.connect(act) { ip ->
                                            Bus.directHost = ip
                                            Bus.target = ip
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("connect_direct_peer_button")
                                ) { Text("Discover & Connect Wi-Fi Direct Peer") }
                            }
                            if (Bus.found.isEmpty()) {
                                Text(
                                    "No Receivers discovered yet. Start the receiver on your target device(s), then scan.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                Text("Discovered on network (tap to add/select for fanout)", style = MaterialTheme.typography.labelMedium)
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Bus.found.forEach { (n, ip) ->
                                        val selected = Bus.selectedTargets.contains(ip) || Bus.target == ip
                                        val isSaved = Bus.savedReceivers.any { it.host == ip }
                                        val cap = Bus.foundPeerInfo[ip]
                                        val osBadge = cap?.os?.let { if (it.contains("Win", true)) " [Win]" else "" }.orEmpty()
                                        val rateBadge = cap?.maxSampleRateHz?.let { " · ${formatRateKHz(it)}" }.orEmpty()
                                        val mdnsBadge = if (cap?.viaMdns == true) " · mDNS" else ""
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            FilterChip(
                                                selected = selected,
                                                onClick = { act.toggleTargetHost(ip, n) },
                                                label = { Text("$n$osBadge · $ip$rateBadge$mdnsBadge", maxLines = 1, softWrap = false) }
                                            )
                                            IconButton(
                                                onClick = {
                                                    if (isSaved) Prefs.removeSavedReceiver(act, ip)
                                                    else Prefs.saveReceiver(act, n, ip)
                                                },
                                                modifier = Modifier.minimumInteractiveComponentSize()
                                            ) {
                                                Icon(
                                                    painterResource(if (isSaved) R.drawable.ic_star else R.drawable.ic_star_outline),
                                                    contentDescription = if (isSaved) "Remove saved receiver" else "Save receiver"
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (Bus.savedReceivers.isNotEmpty()) {
                                Text("Saved Receivers", style = MaterialTheme.typography.labelMedium)
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Bus.savedReceivers.forEach { saved ->
                                        val selected = Bus.selectedTargets.contains(saved.host) || Bus.target == saved.host
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            FilterChip(
                                                selected = selected,
                                                onClick = { act.toggleTargetHost(saved.host, saved.name) },
                                                label = {
                                                    val lbl = if (saved.name == saved.host) saved.host else "${saved.name} · ${saved.host}"
                                                    Text(lbl, maxLines = 1, softWrap = false)
                                                }
                                            )
                                            IconButton(
                                                onClick = { editingSaved = saved },
                                                modifier = Modifier.minimumInteractiveComponentSize()
                                            ) {
                                                Icon(
                                                    painterResource(R.drawable.ic_edit),
                                                    contentDescription = "Rename ${saved.host}"
                                                )
                                            }
                                            IconButton(
                                                onClick = { Prefs.removeSavedReceiver(act, saved.host) },
                                                modifier = Modifier.minimumInteractiveComponentSize()
                                            ) {
                                                Icon(
                                                    painterResource(R.drawable.ic_delete),
                                                    contentDescription = "Delete ${saved.host}"
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = Bus.target,
                                    onValueChange = { Bus.target = it },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    label = { Text("Receiver address") }
                                )
                                OutlinedButton(
                                    onClick = {
                                        val ip = Bus.target.trim()
                                        if (ip.isNotBlank()) {
                                            Prefs.saveReceiver(act, ip, ip)
                                            if (!Bus.selectedTargets.contains(ip)) Bus.selectedTargets.add(ip)
                                            Prefs.save(act)
                                        }
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text("Add") }
                            }

                            OutlinedButton({ act.scan(force = true) }, Modifier.heightIn(min = 48.dp)) {
                                Text("Scan for Receivers")
                            }

                            if (netTargets.isNotEmpty()) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        if (netTargets.size > 1) "Multi-receiver fanout (${netTargets.size} Receivers)"
                                        else "Selected target & sync trim",
                                        style = MaterialTheme.typography.titleSmall
                                    )
                                    TextButton(
                                        onClick = { act.onTabSelected(3) },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) { Text("Calibrate") }
                                }
                                netTargets.forEach { host ->
                                    val delay = Bus.targetDelays[host] ?: 0
                                    val status = Bus.targetStatuses[host]
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(host, style = MaterialTheme.typography.bodyMedium)
                                            Text(
                                                status ?: "Delay $delay ms",
                                                style = MonoMetricStyle,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Slider(
                                            value = delay.toFloat(),
                                            onValueChange = {
                                                Bus.targetDelays[host] = it.roundToInt().coerceIn(0, 200)
                                            },
                                            onValueChangeFinished = { Prefs.save(act) },
                                            valueRange = 0f..200f
                                        )
                                    }
                                }
                            }
                        }

                        Transport.HOTSPOT -> {
                            Text(
                                "On the Receiver, tap Start hotspot. Scan the QR with the system camera to join, then enter the IP below.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedTextField(
                                value = Bus.hotspotHost,
                                onValueChange = { Bus.hotspotHost = it },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("Receiver hotspot IP") }
                            )
                        }

                        Transport.BLUETOOTH -> {
                            Text(
                                "Pair both devices in Android Bluetooth settings, start Listen (Bluetooth SPP) on the Receiver, then pick the Receiver below.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (!Bus.hasBluetoothPerm) {
                                Button(
                                    onClick = { act.ensureBluetoothEnabledAndRun() },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("grant_bt_button")
                                ) { Text("Grant Bluetooth permission") }
                            } else if (!Bus.btAdapterEnabled) {
                                Text(
                                    "Bluetooth is currently turned off on this device.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    Button(
                                        onClick = { act.ensureBluetoothEnabledAndRun() },
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("enable_bt_button")
                                    ) { Text("Turn on Bluetooth") }
                                    OutlinedButton(
                                        onClick = { act.openBluetoothSettings() },
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                    ) { Text("BT settings") }
                                }
                            } else {
                                if (Bus.btPeers.isEmpty()) {
                                    Text("No paired Bluetooth devices found.", style = MaterialTheme.typography.bodySmall)
                                } else {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Bus.btPeers.forEach { (name, addr) ->
                                            FilterChip(
                                                selected = Bus.btTargetAddress == addr,
                                                onClick = {
                                                    Bus.btTargetName = name
                                                    Bus.btTargetAddress = addr
                                                },
                                                label = { Text(name, maxLines = 1, softWrap = false) }
                                            )
                                        }
                                    }
                                }
                                OutlinedButton(
                                    onClick = { act.ensureBluetoothPermissionAndRefresh() },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) { Text("Refresh paired devices") }
                            }
                        }
                    }
                }
            }
        }

        item(key = "tx_codec_summary") {
            DacCard {
                Row(
                    Modifier.padding(16.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Codec, quality & capture filter", style = MaterialTheme.typography.titleSmall)
                        val codecDesc = when {
                            Bus.transport == Transport.BLUETOOTH || Bus.codec == CodecMode.OPUS || Bus.codec == CodecMode.AAC ->
                                "${Bus.codec.name} ${Bus.codecBitrate / 1000} kbps · ${formatRateKHz(Bus.sampleRate)}"
                            Bus.codec == CodecMode.FLAC -> "FLAC 16-bit · ${formatRateKHz(Bus.sampleRate)}"
                            else -> "PCM ${Bus.bitDepth}-bit · ${formatRateKHz(Bus.sampleRate)}"
                        }
                        val protoDesc = if (Bus.transport == Transport.NETWORK || Bus.transport == Transport.HOTSPOT || Bus.transport == Transport.DIRECT) {
                            if (Bus.useUdpWireless) " · UDP" else " · TCP"
                        } else ""
                        val filterDesc = when (Bus.streamSourceMode) {
                            StreamSourceMode.LocalPlayer -> "Bit-Perfect Local Queue"
                            StreamSourceMode.UsbPcBridge -> "Windows PC USB AOA Bridge"
                            StreamSourceMode.Microphone -> "Microphone (${if (Bus.micMono) "Mono" else "Stereo"} · ${Bus.micCodec.name})"
                            StreamSourceMode.SystemAudio -> buildString {
                                append(if (Bus.captureMediaOnly) "Music only" else "Media + Games")
                                if (Bus.capturePackages.isNotEmpty()) append(" (${Bus.capturePackages.size} apps)")
                            }
                        }
                        Text(
                            "$codecDesc$protoDesc\nSource: $filterDesc",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    OutlinedButton(
                        onClick = { act.onTabSelected(3) },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("tx_open_settings_button")
                    ) { Text("Settings") }
                }
            }
        }

        if (Bus.streamSourceMode == StreamSourceMode.SystemAudio) {
            item(key = "tx_mute_card") {
                DacCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                Text("Mute phone speaker", style = MaterialTheme.typography.titleMedium)
                                val modeTitle = when (Bus.muteMode) {
                                    MuteMode.SessionAndMinVol -> "Mode: Session + Vol 1"
                                    MuteMode.SessionOnly -> "Mode: Session only"
                                    MuteMode.StrictZeroSessionOnly -> "Mode: Strict zero (Session)"
                                    MuteMode.StrictZero -> "Mode: Strict zero (System)"
                                }
                                val restoreHint = if (Bus.txRestoreVolumeOnStop) {
                                    "Applies live & restores volume on deliberate stop"
                                } else {
                                    "Applies live; keeps muted floor on stop (opt-in restore)"
                                }
                                Text(
                                    "$modeTitle · $restoreHint",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(Bus.mute, { Bus.mute = it }, modifier = Modifier.testTag("tx_mute_switch"))
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                when (Bus.muteMode) {
                                    MuteMode.StrictZero -> "Note: Mutes media only; notifications/alarms still play unless linked by OEM."
                                    MuteMode.StrictZeroSessionOnly -> "Silences active music sessions only; notifications & system volumes untouched."
                                    else -> "Notifications, ringtones, and alarms stay unaffected."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f).padding(end = 8.dp)
                            )
                            TextButton(
                                onClick = { act.onTabSelected(3) },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) { Text("Modes") }
                        }
                    }
                }
            }
        }

        item(key = "tx_start_button") {
            val destReady = when (Bus.transport) {
                Transport.USB -> Bus.usbSel.isNotBlank()
                Transport.NETWORK -> netTargets.isNotEmpty()
                Transport.DIRECT -> true
                Transport.HOTSPOT -> Bus.hotspotHost.isNotBlank()
                Transport.BLUETOOTH -> Bus.hasBluetoothPerm && Bus.btTargetAddress.isNotBlank()
            }
            val sourceReady = Bus.streamSourceMode != StreamSourceMode.LocalPlayer ||
                LocalPlayerEngine.queue.isNotEmpty() || DacItEngine.externalPcmSource != null
            ToggleButton(
                on = Bus.txOn,
                onLabel = "Streaming — tap to stop",
                offLabel = when {
                    Bus.streamSourceMode == StreamSourceMode.LocalPlayer && !sourceReady ->
                        "Queue tracks in Player tab to stream"
                    Bus.transport == Transport.DIRECT && netTargets.isEmpty() ->
                        "Connect Wi-Fi Direct & start streaming"
                    else -> "Start streaming"
                },
                enabled = Bus.txOn || (destReady && sourceReady),
                testTag = "start_stream_button"
            ) { act.toggleSender() }
        }

        if (Bus.txOn) {
            item(key = "tx_active_controls") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(
                        onClick = {
                            Bus.txPaused = !Bus.txPaused
                            val op = if (Bus.txPaused) CMD_PAUSE_STREAM else CMD_RESUME_STREAM
                            Bus.senderCommandSink?.invoke(op)
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp).testTag("pause_stream_button")
                    ) {
                        Icon(
                            painterResource(if (Bus.txPaused) R.drawable.ic_play else R.drawable.ic_pause),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(if (Bus.txPaused) "Resume stream" else "Pause stream")
                    }

                    DacCard {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Receiver media & volume controls", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Tap Prev/Next to skip or hold to seek (±${Bus.seekStepSec}s). Also adjusts Receiver playback & volume.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                MediaStepHoldButton(
                                    iconRes = R.drawable.ic_prev,
                                    contentDescriptionText = "Receiver previous track or hold to rewind",
                                    testTag = "tx_receiver_prev_button",
                                    modifier = Modifier.weight(1f),
                                    onTap = { act.sendMediaCommand(CMD_PREV) },
                                    onSeekStep = { sec -> act.sendMediaCommand(encodeSeekStepCmd(false, sec)) },
                                    onSeekEnd = { act.sendMediaCommand(CMD_SEEK_END) }
                                )
                                OutlinedButton(
                                    onClick = { act.sendMediaCommand(CMD_PLAY) },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tx_receiver_play_button")
                                ) { Icon(painterResource(R.drawable.ic_play), contentDescription = "Receiver play") }
                                OutlinedButton(
                                    onClick = { act.sendMediaCommand(CMD_PAUSE) },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tx_receiver_pause_button")
                                ) { Icon(painterResource(R.drawable.ic_pause), contentDescription = "Receiver pause") }
                                MediaStepHoldButton(
                                    iconRes = R.drawable.ic_next,
                                    contentDescriptionText = "Receiver next track or hold to fast forward",
                                    testTag = "tx_receiver_next_button",
                                    modifier = Modifier.weight(1f),
                                    onTap = { act.sendMediaCommand(CMD_NEXT) },
                                    onSeekStep = { sec -> act.sendMediaCommand(encodeSeekStepCmd(true, sec)) },
                                    onSeekEnd = { act.sendMediaCommand(CMD_SEEK_END) }
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(
                                    onClick = { act.sendMediaCommand(CMD_VOL_DOWN) },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tx_receiver_vol_down_button")
                                ) { Icon(painterResource(R.drawable.ic_vol_down), contentDescription = "Receiver volume down") }
                                OutlinedButton(
                                    onClick = { act.sendMediaCommand(CMD_VOL_UP) },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tx_receiver_vol_up_button")
                                ) { Icon(painterResource(R.drawable.ic_vol_up), contentDescription = "Receiver volume up") }
                            }
                        }
                    }
                }
            }
        }
    }

    editingSaved?.let { target ->
        RenameSavedReceiverDialog(
            initialName = target.name,
            host = target.host,
            onDismiss = { editingSaved = null },
            onSave = { newName ->
                Prefs.saveReceiver(act, newName, target.host)
                editingSaved = null
            }
        )
    }

    if (showSavePresetDialog) {
        SavePresetDialog(
            onDismiss = { showSavePresetDialog = false },
            onSave = { name ->
                val pr = PresetProfile(
                    id = UUID.randomUUID().toString(),
                    name = name,
                    transport = Bus.transport,
                    codec = Bus.codec,
                    sampleRate = Bus.sampleRate,
                    bitDepth = Bus.bitDepth,
                    codecBitrate = Bus.codecBitrate,
                    useUdpWireless = Bus.useUdpWireless,
                    target = Bus.target,
                    selectedTargets = Bus.selectedTargets.toList(),
                    hotspotHost = Bus.hotspotHost,
                    btAddress = Bus.btTargetAddress,
                    btName = Bus.btTargetName,
                    mute = Bus.mute,
                    muteMode = Bus.muteMode,
                    sourceMode = Bus.streamSourceMode
                )
                Bus.presets.add(pr)
                Bus.activePresetId = pr.id
                Prefs.scheduleSave(act)
                Toast.makeText(act, "Saved preset: $name", Toast.LENGTH_SHORT).show()
                showSavePresetDialog = false
            }
        )
    }
}

@Composable
private fun SavePresetDialog(
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var name by remember { mutableStateOf("${Bus.transport.name} Preset") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save setup preset") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text("Preset name") },
                modifier = Modifier.fillMaxWidth().testTag("preset_name_textfield")
            )
        },
        confirmButton = {
            Button(
                onClick = { onSave(name.trim().ifBlank { "Preset" }) },
                modifier = Modifier.testTag("confirm_save_preset_button")
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
