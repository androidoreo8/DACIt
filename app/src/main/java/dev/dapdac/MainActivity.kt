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

class MainActivity : ComponentActivity() {
    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) {
            val intent = Intent(this, SenderService::class.java)
                .putExtra("transport", Bus.transport.name)
                .putExtra("host", when (Bus.transport) {
                    Transport.NETWORK -> Bus.target.trim()
                    Transport.DIRECT -> Bus.directHost
                    Transport.HOTSPOT -> Bus.hotspotHost
                    Transport.USB -> ""
                })
                .putExtra("usb", if (Bus.transport == Transport.USB) Bus.usbName else null)
                .putExtra("mute", Bus.mute)
                .putExtra("rate", Bus.sampleRate)
                .putExtra("code", r.resultCode)
                .putExtra("data", r.data)
            startForegroundService(intent)
        }
    }

    var showQr by mutableStateOf(false)
    var showNotificationPrompt by mutableStateOf(false)
    private var isRequestingPermission = false
    private var notificationGranted by mutableStateOf(false)
    private var physicalMediaSession: MediaSession? = null
    private var isPlaying = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            try { logCrash(this, t) } catch (_: Throwable) {}
            try { prev?.uncaughtException(thread, t) } catch (_: Throwable) {}
        }
        try { Prefs.load(this) } catch (t: Throwable) { logCrash(this, t) }
        requestMissingPermissions()
        notificationGranted = try { MediaControlListener.isGranted(this) } catch (_: Throwable) { false }
        if (!notificationGranted && !Prefs.neverAsk(this)) showNotificationPrompt = true
        try { initPhysicalMediaSession() } catch (t: Throwable) { logCrash(this, t) }
        try { handle(intent) } catch (t: Throwable) { logCrash(this, t) }
        try { checkExistingAccessory() } catch (t: Throwable) { logCrash(this, t) }
        try { setContent { App(this) } }
        catch (t: Throwable) {
            logCrash(this, t)
            setContent {
                MaterialTheme {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("DACIt couldn't start.", style = MaterialTheme.typography.titleLarge)
                        Text("${t.javaClass.simpleName}: ${t.message ?: "no message"}", style = MaterialTheme.typography.bodyMedium)
                        Button({ recreate() }) { Text("Restart") }
                    }
                }
            }
        }
    }

    private fun requestMissingPermissions() {
        if (isRequestingPermission) return
        val wanted = mutableListOf<String>()
        wanted.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS)
            wanted.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        if (Build.VERSION.SDK_INT <= 32) wanted.add(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return
        isRequestingPermission = true
        try { requestPermissions(missing.toTypedArray(), 1) }
        catch (t: Throwable) { isRequestingPermission = false; logCrash(this, t) }
    }

    override fun onResume() {
        super.onResume()
        notificationGranted = try { MediaControlListener.isGranted(this) } catch (_: Throwable) { false }
        if (!notificationGranted && !Prefs.neverAsk(this)) showNotificationPrompt = true
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        isRequestingPermission = false
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); try { handle(i) } catch (t: Throwable) { logCrash(this, t) } }
    override fun onStart() { super.onStart(); physicalMediaSession?.isActive = true }
    override fun onStop() { physicalMediaSession?.isActive = false; super.onStop() }
    override fun onDestroy() { try { physicalMediaSession?.release() } catch (_: Throwable) {}; physicalMediaSession = null; super.onDestroy() }

    private fun initPhysicalMediaSession() {
        if (physicalMediaSession != null) return
        val session = MediaSession(this, "DACItPhysical")
        val mediaButtonIntent = Intent(Intent.ACTION_MEDIA_BUTTON).setClass(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(this, 0, mediaButtonIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        session.setMediaButtonReceiver(pending)
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        session.setCallback(object : MediaSession.Callback() {
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val keyEvent = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                if (keyEvent.action != KeyEvent.ACTION_DOWN) return true
                if (handleKey(keyEvent.keyCode)) return true
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
        })
        session.isActive = true
        physicalMediaSession = session
    }

    private fun handleKey(code: Int): Boolean {
        if (Bus.rxOn && Bus.rxRemap != RemapMode.Off) {
            val isVolume = code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
            val isMedia = code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_MEDIA_PLAY ||
                    code == KeyEvent.KEYCODE_MEDIA_PAUSE || code == KeyEvent.KEYCODE_MEDIA_NEXT ||
                    code == KeyEvent.KEYCODE_MEDIA_PREVIOUS || code == KeyEvent.KEYCODE_HEADSETHOOK
            val allowed = when (Bus.rxRemap) {
                RemapMode.MediaOnly -> isMedia
                RemapMode.All -> isMedia || isVolume
                RemapMode.Off -> false
            }
            if (allowed) {
                val cmd = when (code) {
                    KeyEvent.KEYCODE_VOLUME_UP -> CMD_VOL_UP
                    KeyEvent.KEYCODE_VOLUME_DOWN -> CMD_VOL_DOWN
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                        if (Bus.rxMediaPaused) { Bus.rxMediaPaused = false; CMD_PLAY } else { Bus.rxMediaPaused = true; CMD_PAUSE }
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY -> { Bus.rxMediaPaused = false; CMD_PLAY }
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> { Bus.rxMediaPaused = true; CMD_PAUSE }
                    KeyEvent.KEYCODE_MEDIA_NEXT -> CMD_NEXT
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> CMD_PREV
                    else -> -1
                }
                if (cmd != -1) { ReceiverService.sendCommandStatic(cmd); Bus.rxStatus = "Receiver key → CMD_$cmd sent"; return true }
            }
        }
        if (Bus.txOn && Bus.remapButtons) {
            val cmd = when (code) {
                KeyEvent.KEYCODE_VOLUME_UP -> CMD_VOL_UP
                KeyEvent.KEYCODE_VOLUME_DOWN -> CMD_VOL_DOWN
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                    if (isPlaying) { isPlaying = false; CMD_PAUSE } else { isPlaying = true; CMD_PLAY }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { isPlaying = true; CMD_PLAY }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { isPlaying = false; CMD_PAUSE }
                KeyEvent.KEYCODE_MEDIA_NEXT -> CMD_NEXT
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> CMD_PREV
                else -> -1
            }
            if (cmd != -1) { sendMediaCommand(cmd); return true }
        }
        return false
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        return if (handleKey(event.keyCode)) true else super.dispatchKeyEvent(event)
    }

    private fun handle(i: Intent?) {
        if (i?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        val acc = i.getParcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY) ?: return
        startForegroundService(Intent(this, ReceiverService::class.java).putExtra("acc", acc))
    }

    private fun checkExistingAccessory() {
        val um = getSystemService(UsbManager::class.java)
        um.accessoryList?.firstOrNull()?.let { acc ->
            startForegroundService(Intent(this, ReceiverService::class.java).putExtra("acc", acc))
        }
    }

    fun scan(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - Bus.lastScanMs < 30_000) return
        Bus.lastScanMs = now
        Discovery.scan(this) { n, ip ->
            runOnUiThread {
                if (Bus.found.none { it.second == ip }) Bus.found.add(n to ip)
                if (Bus.target.isBlank()) Bus.target = ip
            }
        }
    }

    fun refreshUsb(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - Bus.lastScanMs < 30_000) return
        Bus.lastScanMs = now
        try {
            val l = getSystemService(UsbManager::class.java).deviceList.values.map {
                val name = try { it.productName } catch (e: SecurityException) { null }
                it.deviceName to (name ?: "USB device %04x:%04x".format(it.vendorId, it.productId))
            }
            Bus.usbDevs.clear(); Bus.usbDevs.addAll(l)
            if (l.none { it.first == Bus.usbSel }) Bus.usbSel = l.firstOrNull()?.first ?: ""
        } catch (_: Throwable) {}
    }

    private fun launchProjection() =
        projection.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())

    fun toggleReceiver() {
        val i = Intent(this, ReceiverService::class.java)
        if (Bus.rxOn) { Bus.rxOn = false; Bus.rxMediaPaused = false; Bus.rxStatus = "Stopped"; Bus.audioInfo = ""; stopService(i) }
        else { Bus.rxOn = true; startForegroundService(i) }
    }

    fun toggleHotspot() {
        val receiverIntent = Intent(this, ReceiverService::class.java)
        if (Bus.hotspotIp.isNotBlank()) {
            HotspotHelper.stop()
            Bus.hotspotIp = ""; Bus.hotspotSsid = ""; Bus.hotspotPass = ""; Bus.audioInfo = ""
            if (Bus.rxOn) { Bus.rxOn = false; stopService(receiverIntent) }
            Bus.rxStatus = "Stopped"
        } else {
            if (!Bus.rxOn) { Bus.rxOn = true; startForegroundService(receiverIntent) }
            HotspotHelper.start(this)
        }
    }

    fun startDirectListen() {
        if (!Bus.rxOn) { Bus.rxOn = true; startForegroundService(Intent(this, ReceiverService::class.java)) }
        WifiDirectHelper.listen(this)
    }
    fun stopDirectListen() = WifiDirectHelper.stopListen()

    fun sendMediaCommand(cmd: Int) {
        if (Bus.txOn) {
            val sink = Bus.senderCommandSink
            if (sink != null) sink(cmd)
            else Bus.txStatus = "Connect first — command channel not open"
        } else {
            ReceiverService.sendCommandStatic(cmd)
        }
    }

    fun copyHotspotInfo() {
        val text = "DACIt Hotspot\nIP: ${Bus.hotspotIp}\nSSID: ${Bus.hotspotSsid}\nPassword: ${Bus.hotspotPass}"
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("DACIt hotspot", text))
        Toast.makeText(this, "Hotspot info copied", Toast.LENGTH_SHORT).show()
    }

    fun openQr() { showQr = true }
    fun closeQr() { showQr = false }
    fun openNotificationSettings() { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
    fun openAppInfo() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName"); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
    fun isNotificationGranted(): Boolean = notificationGranted
    fun setNeverAskAgain() { Prefs.setNeverAsk(this) }

    fun toggleSender() {
        if (Bus.txOn) {
            Bus.txOn = false; Bus.txPaused = false; Bus.txStatus = "Stopped"
            Bus.senderCommandSink = null
            Bus.senderInfo = ""
            stopService(Intent(this, SenderService::class.java))
        } else startStream()
    }

    fun startStream() {
        when (Bus.transport) {
            Transport.USB -> {
                val d = getSystemService(UsbManager::class.java).deviceList[Bus.usbSel]
                if (d == null) { Bus.txStatus = "No USB device selected"; return }
                Bus.txStatus = "Connecting cable…"
                UsbLink.permit(this, d) {
                    UsbLink.toAccessory(this, d) { acc ->
                        runOnUiThread {
                            if (acc == null) Bus.txStatus = "The DAP didn't enter accessory mode"
                            else UsbLink.permit(this, acc) { Bus.usbName = acc.deviceName; launchProjection() }
                        }
                    }
                }
            }
            Transport.NETWORK -> if (Bus.target.isNotBlank()) launchProjection()
            Transport.DIRECT -> WifiDirectHelper.connect(this) { ip -> Bus.directHost = ip; runOnUiThread { launchProjection() } }
            Transport.HOTSPOT -> {
                if (Bus.hotspotHost.isBlank()) { Bus.txStatus = "Enter the hotspot IP from the DAP screen"; return }
                launchProjection()
            }
        }
    }
}

fun humanize(status: String): String {
    return when {
        status.startsWith("Connection lost") -> "Connection lost. Retrying automatically…"
        status.startsWith("Giving up") -> "Gave up reconnecting. Tap Start streaming again."
        status.startsWith("Waiting for the DAP's listener") -> status
        status.startsWith("Receiver key") -> status
        status.startsWith("Sent CMD_") -> status
        status.startsWith("No command channel") -> status
        status.startsWith("Remote volume ignored") -> status
        status.startsWith("DAP stopped") -> status
        status.startsWith("Sender stopped") -> status
        status.startsWith("Sender-side remap is not available over USB") -> status
        status.startsWith("poller clamped") -> status
        status.startsWith("stream start") -> status
        status.startsWith("restoreVolume") -> status
        status.startsWith("Forward volume") -> status
        status.startsWith("play start") -> status
        status.startsWith("Remote: ") -> status
        status.contains("Connection refused") -> "The DAP isn't listening. Start the receiver first."
        status.contains("Screen capture failed") -> "Screen capture permission was denied or expired. Tap Start streaming again."
        status.contains("no controller") -> "No media player is active. Play something first."
        else -> status
    }
}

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

@Composable fun TransportChip(label: String, selected: Boolean, 
