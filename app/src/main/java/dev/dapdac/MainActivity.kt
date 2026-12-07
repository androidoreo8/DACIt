package dev.dapdac

import android.Manifest
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) startForegroundService(
            Intent(this, SenderService::class.java).putExtra("host", Bus.target.trim())
                .putExtra("usb", if (Bus.usb) Bus.usbName else null)
                .putExtra("mute", Bus.mute).putExtra("code", r.resultCode).putExtra("data", r.data))
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), 1)
        handle(intent)
        checkExistingAccessory()
        setContent { App(this) }
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); handle(i) }

    /** DAP side: Android launches us when the source phone switches this device into accessory mode. */
    private fun handle(i: Intent?) {
        if (i?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        val acc = i.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY) ?: return
        startForegroundService(Intent(this, ReceiverService::class.java).putExtra("acc", acc))
    }

    /** Fallback: if the accessory broadcast was missed, start the receiver anyway if one is attached. */
    private fun checkExistingAccessory() {
        val um = getSystemService(UsbManager::class.java)
        um.accessoryList?.firstOrNull()?.let { acc ->
            startForegroundService(Intent(this, ReceiverService::class.java).putExtra("acc", acc))
        }
    }

    fun scan() = Discovery.scan(this) { n, ip ->
        runOnUiThread {
            if (Bus.found.none { it.second == ip }) Bus.found.add(n to ip)
            if (Bus.target.isBlank()) Bus.target = ip
        }
    }

    fun refreshUsb() {
        val l = getSystemService(UsbManager::class.java).deviceList.values.map {
            val name = try { it.productName } catch (e: SecurityException) { null }
            it.deviceName to (name ?: "USB device %04x:%04x".format(it.vendorId, it.productId))
        }
        Bus.usbDevs.clear(); Bus.usbDevs.addAll(l)
        if (l.none { it.first == Bus.usbSel }) Bus.usbSel = l.firstOrNull()?.first ?: ""
    }

    private fun launchProjection() =
        projection.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())

    fun startStream() {
        if (!Bus.usb) { if (Bus.target.isNotBlank()) launchProjection(); return }
        val d = getSystemService(UsbManager::class.java).deviceList[Bus.usbSel]
        if (d == null) { Bus.txStatus = "No USB device selected"; return }
        Bus.txStatus = "Connecting cable… accept the prompts on both devices"
        UsbLink.permit(this, d) {
            UsbLink.toAccessory(this, d) { acc ->
                runOnUiThread {
                    if (acc == null) Bus.txStatus = "The DAP didn't enter accessory mode"
                    else UsbLink.permit(this, acc) { Bus.usbName = acc.deviceName; launchProjection() }
                }
            }
        }
    }
}

@Composable fun App(act: MainActivity) {
    var role by remember { mutableIntStateOf(0) }
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF8AA4FF), background = Color(0xFF0E1116),
        surface = Color(0xFF0E1116), surfaceVariant = Color(0xFF1A1F29))) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("DAP DAC", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                TabRow(selectedTabIndex = role, containerColor = Color.Transparent) {
                    Tab(role == 0, { role = 0 }, text = { Text("Receiver (DAP)") })
                    Tab(role == 1, { role = 1 }, text = { Text("Sender") })
                }
                if (role == 0) ReceiverScreen(act) else SenderScreen(act)
            }
        }
    }
}

@Composable fun StatusCard(title: String, status: String) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(20.dp)) {
        Text(title, style = MaterialTheme.typography.labelMedium)
        Text(status, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable fun ReceiverScreen(ctx: Context) {
    val acc = ctx.packageManager.hasSystemFeature("android.hardware.usb.accessory")
    StatusCard("Receiver status", Bus.rxStatus)
    Text("Network: turn on USB tethering (or join the same Wi-Fi), then start the receiver.\n" +
        "USB cable: just plug into the source phone and start streaming there. Accept the “Open DAP DAC?” prompt here and choose Always.\n\n" +
        if (acc) "USB cable mode: supported by this device." else "USB cable mode: this device does not report support, use network mode.",
        style = MaterialTheme.typography.bodyMedium)
    Button({ val i = Intent(ctx, ReceiverService::class.java)
             if (Bus.rxOn) ctx.stopService(i) else ctx.startForegroundService(i) },
        Modifier.fillMaxWidth().height(56.dp)) { Text(if (Bus.rxOn) "Stop receiver" else "Start receiver") }
}

@Composable fun SenderScreen(act: MainActivity) {
    LaunchedEffect(Unit) { act.scan(); act.refreshUsb() }
    StatusCard("Sender status", Bus.txStatus)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(Bus.usb, { Bus.usb = true }, label = { Text("USB cable") })
        FilterChip(!Bus.usb, { Bus.usb = false }, label = { Text("Network") })
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Receiver (DAC)", style = MaterialTheme.typography.titleMedium)
            if (Bus.usb) {
                if (!act.packageManager.hasSystemFeature("android.hardware.usb.host"))
                    Text("This phone doesn't report USB host (OTG) support.", style = MaterialTheme.typography.bodySmall)
                if (Bus.usbDevs.isEmpty()) Text("No USB device detected. Plug the DAP in, then refresh.",
                    style = MaterialTheme.typography.bodySmall)
                Bus.usbDevs.forEach { (id, label) -> FilterChip(Bus.usbSel == id, { Bus.usbSel = id }, label = { Text(label) }) }
                OutlinedButton({ act.refreshUsb() }) { Text("Refresh devices") }
            } else {
                if (Bus.found.isEmpty()) Text("No receivers found yet. Start the receiver on the DAP, then scan.",
                    style = MaterialTheme.typography.bodySmall)
                Bus.found.forEach { (n, ip) -> FilterChip(Bus.target == ip, { Bus.target = ip }, label = { Text("$n · $ip") }) }
                OutlinedTextField(Bus.target, { Bus.target = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Receiver address (auto-filled)") })
                OutlinedButton({ act.scan() }) { Text("Scan for receivers") }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Mute this device", style = MaterialTheme.typography.titleMedium)
            Text("Silences local output while streaming", style = MaterialTheme.typography.bodySmall)
        }
        Switch(Bus.mute, { Bus.mute = it })
    }
    Button({ if (Bus.txOn) act.stopService(Intent(act, SenderService::class.java)) else act.startStream() },
        Modifier.fillMaxWidth().height(56.dp)) { Text(if (Bus.txOn) "Stop streaming" else "Start streaming") }
}
