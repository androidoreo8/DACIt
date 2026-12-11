package dev.dapdac

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SenderScreen(act: MainActivity) {
    var editingSaved by remember { mutableStateOf<SavedReceiver?>(null) }
    var showCaptureAppsDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        act.scan(force = false)
        act.refreshUsb(force = false)
        if (Bus.transport == Transport.BLUETOOTH) {
            BluetoothSppHelper.refreshPairedDevices(act)
        }
    }

    StatusCard("Sender status", Bus.txStatus)
    AudioInfoCard(
        title = "Capture telemetry",
        info = Bus.senderInfo,
        level = Bus.txLevel,
        waveform = Bus.txWaveform,
        kbps = Bus.txKbps
    )

    if (!act.isNotificationGranted()) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Notification access needed", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Media controls and reliable per-app muting need Notification Access. Grant it once in Settings.",
                    style = MaterialTheme.typography.bodySmall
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
        TransportChip("Hotspot", Bus.transport == Transport.HOTSPOT, R.drawable.ic_hotspot, "transport_hotspot_chip") {
            Bus.transport = Transport.HOTSPOT
        }
        TransportChip("Bluetooth", Bus.transport == Transport.BLUETOOTH, R.drawable.ic_bluetooth, "transport_bt_chip") {
            Bus.transport = Transport.BLUETOOTH
            if (Bus.codec == CodecMode.PCM || Bus.codec == CodecMode.FLAC) {
                Bus.codec = CodecMode.OPUS
                if (Bus.sampleRate !in listOf(48000, 24000, 16000)) Bus.sampleRate = 48000
            }
            act.ensureBluetoothPermissionAndRefresh()
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Receiver (DAC)", style = MaterialTheme.typography.titleMedium)
            when (Bus.transport) {
                Transport.USB -> {
                    if (Bus.usbDevs.isEmpty()) {
                        Text(
                            "No USB device detected. Plug the DAP in to auto-detect, or tap Refresh.",
                            style = MaterialTheme.typography.bodySmall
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
                    if (Bus.found.isEmpty()) {
                        Text(
                            "No receivers discovered yet. Start the receiver on your DAP(s), then scan.",
                            style = MaterialTheme.typography.bodySmall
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
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    FilterChip(
                                        selected = selected,
                                        onClick = { act.toggleTargetHost(ip, n) },
                                        label = { Text("$n · $ip", maxLines = 1, softWrap = false) }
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
                        Text("Saved receivers", style = MaterialTheme.typography.labelMedium)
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
                        Text("Scan for receivers")
                    }

                    val activeFanout = act.resolvedNetworkTargets()
                    if (activeFanout.isNotEmpty()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.surface)
                        Text(
                            if (activeFanout.size > 1) "Multi-receiver fanout (${activeFanout.size} DAPs)"
                            else "Selected target & sync trim",
                            style = MaterialTheme.typography.titleSmall
                        )
                        activeFanout.forEach { host ->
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
                                        status ?: "Delay ${delay} ms",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Slider(
                                    value = delay.toFloat(),
                                    onValueChange = {
                                        Bus.targetDelays[host] = it.roundToInt().coerceIn(0, 200)
                                    },
                                    valueRange = 0f..200f
                                )
                            }
                        }
                    }

                    WirelessProtocolSelector()
                }

                Transport.HOTSPOT -> {
                    Text(
                        "On the DAP, tap Start hotspot. Scan the QR with the system camera to join, then type the IP below.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = Bus.hotspotHost,
                        onValueChange = { Bus.hotspotHost = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("DAP hotspot IP") }
                    )
                    WirelessProtocolSelector()
                }

                Transport.BLUETOOTH -> {
                    Text(
                        "Pair both devices in Android Bluetooth settings first, start Listen (Bluetooth SPP) on the DAP, then pick the DAP below.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (!Bus.hasBluetoothPerm) {
                        Button(
                            onClick = { act.ensureBluetoothPermissionAndRefresh() },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("grant_bt_button")
                        ) { Text("Grant Bluetooth permission") }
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

    SenderCaptureFilterCard(
        onOpenAppPicker = { showCaptureAppsDialog = true },
        onClearPackages = {
            Bus.capturePackages.clear()
            Prefs.save(act)
        }
    )

    SenderQualityCodecCard()

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Mute phone speaker", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Applies live mid-stream and restores original volume when turned off",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(Bus.mute, { Bus.mute = it }, modifier = Modifier.testTag("tx_mute_switch"))
            }

            AnimatedVisibility(visible = Bus.mute) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = Bus.muteMode == MuteMode.SessionAndMinVol,
                            onClick = { Bus.muteMode = MuteMode.SessionAndMinVol },
                            label = { Text("Session + Vol 1", maxLines = 1, softWrap = false) }
                        )
                        FilterChip(
                            selected = Bus.muteMode == MuteMode.SessionOnly,
                            onClick = { Bus.muteMode = MuteMode.SessionOnly },
                            label = { Text("Session only", maxLines = 1, softWrap = false) }
                        )
                        FilterChip(
                            selected = Bus.muteMode == MuteMode.StrictZero,
                            onClick = { Bus.muteMode = MuteMode.StrictZero },
                            label = { Text("Strict zero", maxLines = 1, softWrap = false) }
                        )
                    }
                    Text(
                        when (Bus.muteMode) {
                            MuteMode.SessionAndMinVol -> "Mutes source app directly and keeps system volume at 1 so playback capture never goes silent."
                            MuteMode.SessionOnly -> "Mutes active media sessions only without changing your phone's system volume."
                            MuteMode.StrictZero -> "Hard-locks phone media volume to zero (some devices silence captured audio at 0)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Remap volume/media buttons", style = MaterialTheme.typography.titleMedium)
            Text(
                "While streaming, your phone's volume and media keys act on the DAP",
                style = MaterialTheme.typography.bodySmall
            )
        }
        Switch(Bus.remapButtons, { Bus.remapButtons = it })
    }

    val canStart = when (Bus.transport) {
        Transport.USB -> Bus.usbSel.isNotBlank()
        Transport.NETWORK, Transport.DIRECT -> act.resolvedNetworkTargets().isNotEmpty()
        Transport.HOTSPOT -> Bus.hotspotHost.isNotBlank()
        Transport.BLUETOOTH -> Bus.hasBluetoothPerm && Bus.btTargetAddress.isNotBlank()
    }
    ToggleButton(
        on = Bus.txOn,
        onLabel = "Streaming — tap to stop",
        offLabel = "Start streaming",
        enabled = canStart,
        testTag = "start_stream_button"
    ) { act.toggleSender() }

    AnimatedVisibility(visible = Bus.txOn) {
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

            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("DAP media & volume controls", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Send playback and volume commands from this phone to the DAP.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { act.sendMediaCommand(CMD_PREV) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tx_dap_prev_button")
                        ) { Icon(painterResource(R.drawable.ic_prev), contentDescription = "DAP previous track") }
                        OutlinedButton(
                            onClick = { act.sendMediaCommand(CMD_PLAY) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tx_dap_play_button")
                        ) { Icon(painterResource(R.drawable.ic_play), contentDescription = "DAP play") }
                        OutlinedButton(
                            onClick = { act.sendMediaCommand(CMD_PAUSE) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tx_dap_pause_button")
                        ) { Icon(painterResource(R.drawable.ic_pause), contentDescription = "DAP pause") }
                        OutlinedButton(
                            onClick = { act.sendMediaCommand(CMD_NEXT) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tx_dap_next_button")
                        ) { Icon(painterResource(R.drawable.ic_next), contentDescription = "DAP next track") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { act.sendMediaCommand(CMD_VOL_DOWN) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tx_dap_vol_down_button")
                        ) { Icon(painterResource(R.drawable.ic_vol_down), contentDescription = "DAP volume down") }
                        OutlinedButton(
                            onClick = { act.sendMediaCommand(CMD_VOL_UP) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tx_dap_vol_up_button")
                        ) { Icon(painterResource(R.drawable.ic_vol_up), contentDescription = "DAP volume up") }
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

    if (showCaptureAppsDialog) {
        CaptureAppsDialog(act = act, onDismiss = { showCaptureAppsDialog = false })
    }
}
