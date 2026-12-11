package dev.dapdac

import android.Manifest
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjectionManager
import android.media.session.MediaSession
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

@Composable fun App(act: MainActivity) {
    var role by remember { mutableIntStateOf(Prefs.savedTab(act)) }
    LaunchedEffect(role) { Prefs.saveTab(act, role) }
    LaunchedEffect(Bus.sampleRate) { Prefs.save(act) }
    LaunchedEffect(Bus.lowLatency) { Prefs.save(act) }
    LaunchedEffect(Bus.mute) { Prefs.save(act) }
    LaunchedEffect(Bus.remapButtons) { Prefs.save(act) }
    LaunchedEffect(Bus.rxRemap) { Prefs.save(act) }
    LaunchedEffect(Bus.transport) { Prefs.save(act) }
    LaunchedEffect(Bus.hotspotHost) { Prefs.save(act) }
    LaunchedEffect(Bus.target) { Prefs.save(act) }
    LaunchedEffect(Bus.usbSel) { Prefs.save(act) }

    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF8AA4FF), background = Color(0xFF0E1116),
        surface = Color(0xFF0E1116), surfaceVariant = Color(0xFF1A1F29))) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("DACIt", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                TabRow(selectedTabIndex = role, containerColor = Color.Transparent) {
                    Tab(role == 0, { role = 0 }, text = { Text("Receiver (DAP)") })
                    Tab(role == 1, { role = 1 }, text = { Text("Sender") })
                }
                if (role == 0) ReceiverScreen(act) else SenderScreen(act)
            }
        }
        if (act.showQr) QrDialog(Bus.hotspotSsid, Bus.hotspotPass, onClose = { act.closeQr() })
        if (act.showNotificationPrompt) NotificationAccessDialog(
            onDismiss = { act.showNotificationPrompt = false },
            onOpenAppInfo = { act.showNotificationPrompt = false; act.openAppInfo() },
            onOpenSettings = { act.showNotificationPrompt = false; act.openNotificationSettings() },
            onNeverAskAgain = { act.setNeverAskAgain(); act.showNotificationPrompt = false }
        )
    }
}

@Composable fun StatusCard(title: String, status: String) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(20.dp)) {
        Text(title, style = MaterialTheme.typography.labelMedium)
        Text(humanize(status), style = MaterialTheme.typography.titleLarge)
    }
}

@Composable fun AudioInfoCard(title: String = "Audio info", info: String) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(info.ifBlank { "Not playing" }, style = MaterialTheme.typography.bodyMedium,
            color = if (info.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
    }
}

@Composable fun ToggleButton(on: Boolean, onLabel: String, offLabel: String, enabled: Boolean = true, onClick: () -> Unit) {
    if (on) Button(onClick, Modifier.fillMaxWidth().height(56.dp)) { Text("● $onLabel") }
    else OutlinedButton(onClick, Modifier.fillMaxWidth().height(56.dp), enabled = enabled) { Text(offLabel) }
}

@Composable fun TransportChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected, onClick, label = { Text(label) })
}

@Composable fun ReceiverScreen(act: MainActivity) {
    val acc = act.packageManager.hasSystemFeature("android.hardware.usb.accessory")
    StatusCard("Receiver status", Bus.rxStatus)
    AudioInfoCard("Playback telemetry", Bus.audioInfo)

    Text(
        "USB cable: plug into the source phone and start streaming there.\n" +
        "Network: USB tethering or same Wi-Fi, then Start receiver.\n" +
        "Hotspot: tap Start hotspot (this also starts the receiver).\n\n" +
        if (acc) "USB cable mode: supported." else "USB cable mode: not reported by this device.",
        style = MaterialTheme.typography.bodyMedium
    )

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(
                "Note: while the sender's \"Mute phone speaker\" toggle is on, the source phone's volume is hard-locked to zero. " +
                "Commands to change it are ignored until the toggle is off.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    ToggleButton(Bus.rxOn, "Receiver ON — tap to stop", "Start receiver") { act.toggleReceiver() }
    ToggleButton(Bus.hotspotIp.isNotBlank(),
        "Hotspot ON — tap to stop (stops receiver too)",
        "Start hotspot (starts receiver + hotspot)") { act.toggleHotspot() }
    if (Bus.hotspotIp.isNotBlank()) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Hotspot info", style = MaterialTheme.typography.titleSmall)
                Text("IP: ${Bus.hotspotIp}", style = MaterialTheme.typography.bodyMedium)
                Text("SSID: ${Bus.hotspotSsid}", style = MaterialTheme.typography.bodyMedium)
                Text("Password: ${Bus.hotspotPass}", style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton({ act.openQr() }, Modifier.weight(1f)) { Text("Show QR") }
                    OutlinedButton({ act.copyHotspotInfo() }, Modifier.weight(1f)) { Text("Copy info") }
                }
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Remap DAP buttons", style = MaterialTheme.typography.titleSmall)
            Text("When on, this DAP's physical buttons act on the source phone instead of locally.",
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(Bus.rxRemap == RemapMode.Off, { Bus.rxRemap = RemapMode.Off }, label = { Text("Off") })
                FilterChip(Bus.rxRemap == RemapMode.MediaOnly, { Bus.rxRemap = RemapMode.MediaOnly }, label = { Text("Media only") })
                FilterChip(Bus.rxRemap == RemapMode.All, { Bus.rxRemap = RemapMode.All }, label = { Text("Media + volume") })
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Media controls", style = MaterialTheme.typography.titleSmall)
            Text("Works over every transport. Transport commands need Notification Access. Volume adjusts the source phone.",
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton({ act.sendMediaCommand(CMD_PREV) }, Modifier.weight(1f)) { Text("⏮") }
                OutlinedButton({
                    if (Bus.rxMediaPaused) { Bus.rxMediaPaused = false; ReceiverService.sendCommandStatic(CMD_PLAY) }
                    else { Bus.rxMediaPaused = true; ReceiverService.sendCommandStatic(CMD_PAUSE) }
                }, Modifier.weight(1f)) { Text(if (Bus.rxMediaPaused) "▶" else "⏸") }
                OutlinedButton({ act.sendMediaCommand(CMD_NEXT) }, Modifier.weight(1f)) { Text("⏭") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton({ act.sendMediaCommand(CMD_VOL_DOWN) }, Modifier.weight(1f)) { Text("🔊−") }
                OutlinedButton({ act.sendMediaCommand(CMD_VOL_UP) }, Modifier.weight(1f)) { Text("🔊+") }
            }
        }
    }
}

@Composable fun SenderScreen(act: MainActivity) {
    LaunchedEffect(Unit) { act.scan(force = false); act.refreshUsb(force = false) }
    StatusCard("Sender status", Bus.txStatus)
    AudioInfoCard("Capture telemetry", Bus.senderInfo)

    if (!act.isNotificationGranted()) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Notification access needed", style = MaterialTheme.typography.titleSmall)
                Text("Media controls and reliable mute need Notification Access. Grant it once in Settings.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton({ act.openAppInfo() }, Modifier.fillMaxWidth()) { Text("Open app info (allow restricted settings)") }
                OutlinedButton({ act.openNotificationSettings() }, Modifier.fillMaxWidth()) { Text("Open notification access settings") }
            }
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TransportChip("USB", Bus.transport == Transport.USB) { Bus.transport = Transport.USB }
        TransportChip("Network", Bus.transport == Transport.NETWORK) { Bus.transport = Transport.NETWORK }
        TransportChip("Hotspot", Bus.transport == Transport.HOTSPOT) { Bus.transport = Transport.HOTSPOT }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Receiver (DAC)", style = MaterialTheme.typography.titleMedium)
            when (Bus.transport) {
                Transport.USB -> {
                    if (Bus.usbDevs.isEmpty()) Text("No USB device detected. Plug the DAP in, then refresh.",
                        style = MaterialTheme.typography.bodySmall)
                    Bus.usbDevs.forEach { (id, label) -> FilterChip(Bus.usbSel == id, { Bus.usbSel = id }, label = { Text(label) }) }
                    OutlinedButton({ act.refreshUsb(force = true) }) { Text("Refresh devices") }
                }
                Transport.NETWORK -> {
                    if (Bus.found.isEmpty()) Text("No receivers found yet. Start the receiver on the DAP, then scan.",
                        style = MaterialTheme.typography.bodySmall)
                    Bus.found.forEach { (n, ip) -> FilterChip(Bus.target == ip, { Bus.target = ip }, label = { Text("$n · $ip") }) }
                    OutlinedTextField(Bus.target, { Bus.target = it }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), label = { Text("Receiver address") })
                    OutlinedButton({ act.scan(force = true) }) { Text("Scan for receivers") }
                }
                Transport.DIRECT -> Text("Wi-Fi Direct is hidden on this build. Use Hotspot or USB.",
                    style = MaterialTheme.typography.bodySmall)
                Transport.HOTSPOT -> {
                    Text("On the DAP, tap Start hotspot. Point this phone's camera at the QR on the DAP to join, then type the IP below.",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(Bus.hotspotHost, { Bus.hotspotHost = it }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(), label = { Text("DAP hotspot IP") })
                }
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Audio", style = MaterialTheme.typography.titleMedium)
            Text("Applies on the next Start. Lower = less bandwidth on weak Wi-Fi.",
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(Bus.sampleRate == 48000, { Bus.sampleRate = 48000 }, label = { Text("High · 48k") })
                FilterChip(Bus.sampleRate == 32000, { Bus.sampleRate = 32000 }, label = { Text("Med · 32k") })
                FilterChip(Bus.sampleRate == 24000, { Bus.sampleRate = 24000 }, label = { Text("Low · 24k") })
                FilterChip(Bus.sampleRate == 16000, { Bus.sampleRate = 16000 }, label = { Text("V.low · 16k") })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Low latency mode", style = MaterialTheme.typography.titleMedium)
                    Text("Smaller buffer on the DAP. Applies live.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(Bus.lowLatency, { Bus.lowLatency = it })
            }
        }
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Mute phone speaker", style = MaterialTheme.typography.titleMedium)
            Text("Hard-locks the source volume to zero while streaming", style = MaterialTheme.typography.bodySmall)
        }
        Switch(Bus.mute, { Bus.mute = it })
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Remap volume/media buttons", style = MaterialTheme.typography.titleMedium)
            Text(if (Bus.transport == Transport.USB)
                    "Not available over USB. Use Network or Hotspot."
                else "While streaming, your phone's volume and media keys act on the DAP",
                style = MaterialTheme.typography.bodySmall)
        }
        Switch(Bus.remapButtons, { Bus.remapButtons = it }, enabled = Bus.transport != Transport.USB)
    }
    val canStart = when (Bus.transport) {
        Transport.USB -> Bus.usbSel.isNotBlank()
        Transport.NETWORK -> Bus.target.isNotBlank()
        Transport.DIRECT -> false
        Transport.HOTSPOT -> Bus.hotspotHost.isNotBlank()
    }
    ToggleButton(Bus.txOn, "Streaming — tap to stop", "Start streaming", canStart) { act.toggleSender() }
    if (Bus.txOn) {
        OutlinedButton({
            Bus.txPaused = !Bus.txPaused
            val op = if (Bus.txPaused) CMD_PAUSE_STREAM else CMD_RESUME_STREAM
            val sink = Bus.senderCommandSink
            sink?.invoke(op)
        }, Modifier.fillMaxWidth().height(48.dp)) {
            Text(if (Bus.txPaused) "▶ Resume stream" else "⏸ Pause stream")
        }
    }
}

@Composable fun QrDialog(ssid: String, pass: String, onClose: () -> Unit) {
    if (ssid.isBlank() || pass.isBlank()) {
        Dialog(onDismissRequest = onClose) {
            Card { Column(Modifier.padding(24.dp)) {
                Text("Hotspot credentials are empty. Start the hotspot first.")
                Spacer(Modifier.height(12.dp))
                Button(onClick = onClose) { Text("Close") }
            } }
        }
        return
    }
    val payload = "WIFI:T:WPA;S:$ssid;P:$pass;;"
    val bitmap = remember(payload) { generateQr(payload) }
    Dialog(onDismissRequest = onClose) {
        Card { Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Scan with the system camera", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(12.dp))
            bitmap?.let { Image(it.asImageBitmap(), contentDescription = "Wi-Fi QR", modifier = Modifier.size(320.dp)) }
                ?: Text("Could not generate QR")
            Spacer(Modifier.height(8.dp))
            Text("SSID: $ssid", style = MaterialTheme.typography.bodyMedium)
            Text("Password: $pass", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            Button(onClick = onClose) { Text("Close") }
        } }
    }
}

@Composable fun NotificationAccessDialog(onDismiss: () -> Unit, onOpenAppInfo: () -> Unit, onOpenSettings: () -> Unit, onNeverAskAgain: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Card {
            Column(
                Modifier.padding(20.dp).heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Enable notification access", style = MaterialTheme.typography.titleMedium)
                Text("DACIt needs Notification Access to control playback and reliably mute the source phone. " +
                    "Because DACIt was sideloaded (not installed from Google Play), Android 13+ requires you to allow restricted settings first.",
                    style = MaterialTheme.typography.bodyMedium)
                Text("Step 1: Tap 'Open app info' below, then tap the three-dot menu (⋮) in the top-right and choose 'Allow restricted settings'.\n" +
                    "Step 2: Come back and tap 'Open notification access', then enable DACIt.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onDismiss, Modifier.weight(1f)) { Text("Later") }
                    OutlinedButton(onOpenAppInfo, Modifier.weight(1f)) { Text("Open app info") }
                }
                Button(onOpenSettings, Modifier.fillMaxWidth()) { Text("Open notification access") }
                TextButton(onNeverAskAgain, Modifier.fillMaxWidth()) { Text("Don't ask again") }
            }
        }
    }
}

@Composable fun TransportChip(label: String, selected: Boolean, 
