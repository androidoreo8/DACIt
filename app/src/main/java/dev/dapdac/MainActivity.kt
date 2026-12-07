@Composable fun SenderScreen(act: MainActivity) {
    LaunchedEffect(Unit) { act.scan(); act.refreshUsb() }
    StatusCard("Sender status", Bus.txStatus)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TransportChip("USB", Bus.transport == Transport.USB) { Bus.transport = Transport.USB }
        TransportChip("Network", Bus.transport == Transport.NETWORK) { Bus.transport = Transport.NETWORK }
        TransportChip("Direct", Bus.transport == Transport.DIRECT) { Bus.transport = Transport.DIRECT }
        TransportChip("Hotspot", Bus.transport == Transport.HOTSPOT) { Bus.transport = Transport.HOTSPOT }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Receiver (DAC)", style = MaterialTheme.typography.titleMedium)
            when (Bus.transport) {
                Transport.USB -> {
                    if (Bus.usbDevs.isEmpty()) Text("No USB device detected. Plug the DAP in, then refresh.",
                        style = MaterialTheme.typography.bodySmall)
                    Bus.usbDevs.forEach { (id, label) ->
                        FilterChip(Bus.usbSel == id, { Bus.usbSel = id }, label = { Text(label) })
                    }
                    OutlinedButton({ act.refreshUsb() }) { Text("Refresh devices") }
                }
                Transport.NETWORK -> {
                    if (Bus.found.isEmpty()) Text("No receivers found yet. Start the receiver on the DAP, then scan.",
                        style = MaterialTheme.typography.bodySmall)
                    Bus.found.forEach { (n, ip) ->
                        FilterChip(Bus.target == ip, { Bus.target = ip }, label = { Text("$n · $ip") })
                    }
                    OutlinedTextField(Bus.target, { Bus.target = it }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), label = { Text("Receiver address") })
                    OutlinedButton({ act.scan() }) { Text("Scan for receivers") }
                }
                Transport.DIRECT -> {
                    Text("Tap Start streaming. The sender will discover and join the DAP's Wi-Fi Direct group.",
                        style = MaterialTheme.typography.bodySmall)
                    if (Bus.directHost.isNotBlank())
                        Text("Connected: ${Bus.directHost}", style = MaterialTheme.typography.bodyMedium)
                }
                Transport.HOTSPOT -> {
                    Text("On the DAP, tap Start hotspot. Point this phone's camera at the QR on the DAP to join, then type the IP below.",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(Bus.hotspotHost, { Bus.hotspotHost = it }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), label = { Text("DAP hotspot IP") })
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Mute phone speaker", style = MaterialTheme.typography.titleMedium)
            Text("DAC also mutes — Android limitation", style = MaterialTheme.typography.bodySmall)
        }
        Switch(Bus.mute, { Bus.mute = it })
    }
    val canStart = when (Bus.transport) {
        Transport.USB -> Bus.usbSel.isNotBlank()
        Transport.NETWORK -> Bus.target.isNotBlank()
        Transport.DIRECT -> true
        Transport.HOTSPOT -> Bus.hotspotHost.isNotBlank()
    }
    ToggleButton(Bus.txOn, "Streaming — tap to stop", "Start streaming", canStart) { act.toggleSender() }
    // Pass 1: show the last command received from the DAP
    if (MediaCommandBus.receivedCount > 0) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Last remote command", style = MaterialTheme.typography.titleSmall)
                Text("${MediaCommandBus.lastCommandName} (#${MediaCommandBus.receivedCount})",
                    style = MaterialTheme.typography.bodyMedium)
                Text("Pass 1: received, not yet dispatched to a media app.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    OutlinedButton({ act.openBatterySettings() }, Modifier.fillMaxWidth()) {
        Text("Battery settings (whitelist DACIt)")
    }
}
