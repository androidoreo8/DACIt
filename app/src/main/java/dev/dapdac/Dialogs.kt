package dev.dapdac

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

@Composable
fun QrDialog(ssid: String, pass: String, onClose: () -> Unit) {
    if (ssid.isBlank() || pass.isBlank()) {
        Dialog(onDismissRequest = onClose) {
            Card {
                Column(Modifier.padding(24.dp)) {
                    Text("Hotspot credentials are empty. Start the hotspot first.")
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") }
                }
            }
        }
        return
    }
    val payload = "WIFI:T:WPA;S:$ssid;P:$pass;;"
    val bitmap = remember(payload) { generateQr(payload) }
    Dialog(onDismissRequest = onClose) {
        Card {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Scan with the system camera", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                bitmap?.let { Image(it.asImageBitmap(), contentDescription = "Wi-Fi QR", modifier = Modifier.size(280.dp)) }
                    ?: Text("Could not generate QR")
                Spacer(Modifier.height(8.dp))
                Text("SSID: $ssid", style = MaterialTheme.typography.bodyMedium)
                Text("Password: $pass", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                Button(onClick = onClose, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close") }
            }
        }
    }
}

@Composable
fun NotificationAccessDialog(
    onDismiss: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onOpenSettings: () -> Unit,
    onNeverAskAgain: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Card {
            Column(
                Modifier.padding(20.dp).heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Enable notification access", style = MaterialTheme.typography.titleMedium)
                Text(
                    "DACIt needs Notification Access to control playback and reliably mute the source phone. " +
                        "Because DACIt was sideloaded, Android 13+ requires allowing restricted settings first.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    "Step 1: Tap 'Open app info' below, open the three-dot menu (⋮), and choose 'Allow restricted settings'.\n" +
                        "Step 2: Come back and tap 'Open notification access', then enable DACIt.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onDismiss, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Later") }
                    OutlinedButton(onOpenAppInfo, Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Open app info") }
                }
                Button(onOpenSettings, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Open notification access") }
                TextButton(onNeverAskAgain, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Don't ask again") }
            }
        }
    }
}

@Composable
fun DiagnosticsDialog(act: MainActivity, onClose: () -> Unit) {
    var logText by remember { mutableStateOf(readLogs(act)) }
    LaunchedEffect(Unit) {
        logText = readLogs(act)
        AudioHalHelper.inspectOutputHal(act)
        refreshPermissionState(act)
    }
    Dialog(onDismissRequest = onClose) {
        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier
                    .padding(20.dp)
                    .heightIn(max = 580.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Diagnostics & Audio HAL", style = MaterialTheme.typography.titleLarge)

                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Audio HAL Output Capabilities", style = MaterialTheme.typography.titleSmall)
                        Text(
                            Bus.halDetails.ifBlank { "Inspecting outputs…" },
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                        OutlinedButton(
                            onClick = { AudioHalHelper.inspectOutputHal(act) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text("Refresh HAL info") }
                    }
                }

                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Permissions", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Audio Capture: ${if (Bus.hasAudioPerm) "Granted" else "Missing"}\n" +
                                "Notifications: ${if (Bus.hasNotifPerm) "Granted" else "Missing"}\n" +
                                "Wi-Fi / Location: ${if (Bus.hasNearbyPerm) "Granted" else "Missing"}\n" +
                                "Bluetooth SPP: ${if (Bus.hasBluetoothPerm) "Granted" else "Not granted"}\n" +
                                "Notification Listener: ${if (act.isNotificationGranted()) "Granted" else "Off"}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Crash & Event Log", style = MaterialTheme.typography.titleSmall)
                        Text(
                            logText,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            val full = "=== HAL ===\n${Bus.halDetails}\n\n=== LOG ===\n$logText"
                            act.getSystemService(ClipboardManager::class.java)
                                .setPrimaryClip(ClipData.newPlainText("DACIt diagnostics", full))
                            Toast.makeText(act, "Diagnostics copied", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("copy_logs_button")
                    ) {
                        Icon(painterResource(R.drawable.ic_copy), contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy")
                    }
                    OutlinedButton(
                        onClick = {
                            clearLogs(act)
                            logText = readLogs(act)
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("clear_logs_button")
                    ) {
                        Icon(painterResource(R.drawable.ic_delete), contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Clear")
                    }
                }
                Button(onClick = onClose, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Close")
                }
            }
        }
    }
}

@Composable
fun RenameSavedReceiverDialog(
    initialName: String,
    host: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var name by remember(host, initialName) { mutableStateOf(if (initialName == host) "" else initialName) }
    Dialog(onDismissRequest = onDismiss) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Nickname receiver", style = MaterialTheme.typography.titleMedium)
                Text(host, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Nickname (e.g. Living Room Receiver)") }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text("Cancel")
                    }
                    Button(
                        onClick = { onSave(name.trim().ifBlank { host }) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) {
                        Text("Save")
                    }
                }
            }
        }
    }
}

private data class CaptureAppEntry(
    val pkg: String,
    val label: String,
    val isActiveMedia: Boolean
)

@Suppress("DEPRECATION")
private fun loadCaptureCandidateApps(act: MainActivity): List<CaptureAppEntry> {
    val pm = act.packageManager
    val activePkgs = MediaControlListener.activeMediaPackages(act).toSet()
    val discovered = LinkedHashSet<String>()
    discovered.addAll(activePkgs)
    discovered.addAll(Bus.capturePackages)

    val queries = listOf(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC),
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    )
    for (q in queries) {
        val list = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(q, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            pm.queryIntentActivities(q, 0)
        }
        for (ri in list) {
            ri.activityInfo?.packageName?.let { discovered.add(it) }
        }
    }
    val mediaSvcQuery = Intent("android.media.browse.MediaBrowserService")
    val svcList = if (Build.VERSION.SDK_INT >= 33) {
        pm.queryIntentServices(mediaSvcQuery, PackageManager.ResolveInfoFlags.of(0L))
    } else {
        pm.queryIntentServices(mediaSvcQuery, 0)
    }
    for (ri in svcList) {
        ri.serviceInfo?.packageName?.let { discovered.add(it) }
    }

    return discovered
        .filter { it.isNotBlank() && it != act.packageName }
        .mapNotNull { pkg ->
            try {
                val ai = if (Build.VERSION.SDK_INT >= 33) {
                    pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
                } else {
                    pm.getApplicationInfo(pkg, 0)
                }
                val lbl = pm.getApplicationLabel(ai)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
                CaptureAppEntry(pkg, lbl, pkg in activePkgs)
            } catch (_: Throwable) {
                null
            }
        }
        .sortedWith(
            compareByDescending<CaptureAppEntry> { Bus.capturePackages.contains(it.pkg) }
                .thenByDescending { it.isActiveMedia }
                .thenBy { it.label.lowercase() }
        )
}

@Composable
fun CaptureAppsDialog(act: MainActivity, onDismiss: () -> Unit) {
    val apps = remember { loadCaptureCandidateApps(act) }
    var search by remember { mutableStateOf("") }
    val filtered = remember(apps, search) {
        val q = search.trim()
        if (q.isEmpty()) apps
        else apps.filter { it.label.contains(q, ignoreCase = true) || it.pkg.contains(q, ignoreCase = true) }
    }

    Dialog(onDismissRequest = onDismiss) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Select apps to capture", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Leave all unchecked to capture audio from every app. Check specific apps to isolate them.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("capture_apps_search"),
                    label = { Text("Search apps") }
                )
                Column(
                    Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (filtered.isEmpty()) {
                        Text(
                            "No matching apps found.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp)
                        )
                    } else {
                        filtered.forEach { entry ->
                            val checked = Bus.capturePackages.contains(entry.pkg)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable {
                                        if (checked) Bus.capturePackages.remove(entry.pkg)
                                        else Bus.capturePackages.add(entry.pkg)
                                        Prefs.save(act)
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { isChecked ->
                                        if (isChecked && !Bus.capturePackages.contains(entry.pkg)) {
                                            Bus.capturePackages.add(entry.pkg)
                                        } else if (!isChecked) {
                                            Bus.capturePackages.remove(entry.pkg)
                                        }
                                        Prefs.save(act)
                                    }
                                )
                                Column(Modifier.weight(1f).padding(start = 6.dp)) {
                                    Text(
                                        if (entry.isActiveMedia) "${entry.label} · Playing/Active" else entry.label,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    Text(
                                        entry.pkg,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            Bus.capturePackages.clear()
                            Prefs.save(act)
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("capture_apps_clear_button")
                    ) { Text("Capture all") }
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("capture_apps_done_button")
                    ) { Text("Done") }
                }
            }
        }
    }
}

private fun generateQr(text: String, size: Int = 640): Bitmap? {
    return try {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 1,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        for (x in 0 until size) for (y in 0 until size) {
            bmp.setPixel(x, y, if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
        }
        bmp
    } catch (_: Exception) { null }
}

@Composable
fun WindowsSetupDialog(onClose: () -> Unit) {
    val localIps = remember {
        runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<java.net.Inet4Address>()
                .filter { !it.isLoopbackAddress }
                .mapNotNull { it.hostAddress }
        }.getOrDefault(emptyList())
    }
    Dialog(onDismissRequest = onClose) {
        Card(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(20.dp).heightIn(max = 580.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Windows Companion Setup (All 5 Modes)", style = MaterialTheme.typography.titleLarge)
                if (localIps.isNotEmpty()) {
                    Text(
                        "This device LAN / USB-Tether IP: ${localIps.joinToString(", ")}",
                        style = MonoMetricStyle,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    "Run DACIt.Desktop.exe on Windows 10/11 (same ports 7345/7346/7347 + mDNS _dacit._tcp.):",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "1. PC -> Android Receiver (Network / Bluetooth SPP)\n" +
                        "Select PC Send mode in DACIt.Desktop, pick this device from discovery/BT, and start Receiver here.\n\n" +
                        "2. PC -> Android Receiver USB Plug (Wired AOA / USB Tether)\n" +
                        "Plug Android into PC over USB, click 'Attach USB AOA' (or enable USB Tethering) in DACIt.Desktop.\n\n" +
                        "3. PC -> USB Plug of Sender Android -> Wireless/BT Receiver\n" +
                        "On Sender tab choose 'PC USB Bridge -> RX', choose Network/Hotspot/BT Receiver, and attach USB in DACIt.Desktop.\n\n" +
                        "4. Sender Android -> Windows Receiving PC (Network / BT)\n" +
                        "Start Windows Receiver mode in DACIt.Desktop (WASAPI Shared or Exclusive), scan from Sender tab, and stream.\n\n" +
                        "5. Sender Android -> USB Plug of PC (OBS / Mixer Mode)\n" +
                        "Enable USB Tethering (RNDIS) on Android, stream to PC USB Tether IP using 'OBS / PC USB Mixer' preset, and route DACIt.Desktop output to VB-Cable / OBS Audio Input.",
                    style = MaterialTheme.typography.bodySmall
                )
                Button(
                    onClick = onClose,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("close_windows_dialog_button")
                ) { Text("Got it") }
            }
        }
    }
}

