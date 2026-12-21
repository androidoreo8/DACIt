package dev.dapdac

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjectionManager
import android.media.session.MediaSession
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.drop

class MainActivity : ComponentActivity() {
    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) {
            val data = r.data ?: return@registerForActivityResult
            val intent = buildSenderIntent(StreamSourceMode.SystemAudio)
                .putExtra("code", r.resultCode)
                .putExtra("data", data)
            startForegroundService(intent)
        }
    }

    private val pickAudioFilesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            LocalPlayerEngine.addFileUris(this, uris)
        }
    }

    private val pickAudioFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            LocalPlayerEngine.addFolderTreeUri(this, uri)
        }
    }

    private val pickLibraryFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            LibraryRepository.addLibraryFolder(this, uri)
        }
    }

    private val pickPlaylistLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val fileName = runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "Imported Playlist"
            LibraryRepository.importM3uOrCue(this, uri, fileName) { matched ->
                Toast.makeText(
                    this,
                    if (matched > 0) "Imported $matched tracks into '$fileName'" else "No indexed library tracks matched $fileName",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private val importSquigTxtLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importSquigFromUri(uri)
    }

    private val exportBackupJsonLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) writeBackupToUri(uri)
    }

    private val importBackupJsonLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) readBackupFromUri(uri)
    }

    var showQr by mutableStateOf(false)
    var showDiagnostics by mutableStateOf(false)
    var showNotificationPrompt by mutableStateOf(false)
    var activeTab by mutableIntStateOf(0)
    private var notificationPromptDismissedThisSession = false
    private var isRequestingPermission = false
    private var notificationGranted by mutableStateOf(false)
    private var physicalMediaSession: MediaSession? = null
    private var isPlaying = false
    private var usbReceiverRegistered = false
    private var btReceiverRegistered = false
    private var pendingBtAction: (() -> Unit)? = null
    private val startupAutoReconnectRan = java.util.concurrent.atomic.AtomicBoolean(false)

    private val foregroundKeyRouter = HardwareMediaKeyRouter(
        onSkip = { fwd -> sendActiveKeyCmd(if (fwd) CMD_NEXT else CMD_PREV) },
        onSeekStep = { fwd, sec -> sendActiveKeyCmd(encodeSeekStepCmd(fwd, sec)) },
        onSeekEnd = { sendActiveKeyCmd(CMD_SEEK_END) }
    )

    private val usbEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refreshUsb(force = true)
                    runCatching { AudioHalHelper.inspectOutputHal(this@MainActivity) }
                    runCatching { UsbUacDriver.inspectAttachedDevices(this@MainActivity) }
                }
            }
        }
    }

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_ON -> {
                    Bus.btAdapterEnabled = true
                    if (hasBluetoothPermission(this@MainActivity)) {
                        BluetoothSppHelper.refreshPairedDevices(this@MainActivity)
                    }
                    val action = pendingBtAction
                    pendingBtAction = null
                    action?.invoke()
                }
                BluetoothAdapter.STATE_OFF -> {
                    Bus.btAdapterEnabled = false
                }
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        isRequestingPermission = false
        refreshPermissionState(this)
    }

    private val btPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refreshPermissionState(this)
        if (granted) {
            BluetoothSppHelper.refreshPairedDevices(this)
            val action = pendingBtAction
            pendingBtAction = null
            action?.invoke()
        } else {
            pendingBtAction = null
        }
    }

    private val btEnableLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val enabled = BluetoothSppHelper.syncAdapterState(this)
        val action = pendingBtAction
        pendingBtAction = null
        if (enabled) {
            BluetoothSppHelper.refreshPairedDevices(this)
            action?.invoke()
        } else {
            Toast.makeText(this, "Turn on Bluetooth to use Bluetooth transport", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            try { logCrash(this, t) } catch (_: Throwable) {}
            try { prev?.uncaughtException(thread, t) } catch (_: Throwable) {}
        }
        try { Prefs.load(this) } catch (t: Throwable) { logCrash(this, t) }
        activeTab = Prefs.savedTab(this)
        refreshPermissionState(this)
        BluetoothSppHelper.syncAdapterState(this)
        runCatching { AudioHalHelper.inspectOutputHal(this) }
        requestMissingPermissions()
        notificationGranted = try { MediaControlListener.isGranted(this) } catch (_: Throwable) { false }
        maybeShowNotificationPrompt()
        try { initPhysicalMediaSession() } catch (t: Throwable) { logCrash(this, t) }
        try { registerUsbEvents() } catch (t: Throwable) { logCrash(this, t) }
        try { registerBtStateReceiver() } catch (t: Throwable) { logCrash(this, t) }
        try { handle(intent) } catch (t: Throwable) { logCrash(this, t) }
        try { checkExistingAccessory() } catch (t: Throwable) { logCrash(this, t) }
        try { restoreReceiverListenerIfWanted() } catch (t: Throwable) { logCrash(this, t) }
        LibraryRepository.init(this)
        LocalPlayerEngine.onPlaybackStateRefresh = { ctx -> DacItWidgetProvider.refreshAll(ctx) }
        LocalPlayerEngine.init(this) {
            try { autoReconnectOnStartupIfEnabled() } catch (t: Throwable) { logCrash(this, t) }
        }

        try {
            setContent { App(this) }
        } catch (t: Throwable) {
            logCrash(this, t)
            setContent {
                MaterialTheme(colorScheme = dacDarkColorScheme(), typography = DacTypography) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(
                            Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text("DACIt couldn't start.", style = MaterialTheme.typography.titleLarge)
                            Text("${t.javaClass.simpleName}: ${t.message ?: "no message"}", style = MaterialTheme.typography.bodyMedium)
                            Button({ recreate() }) { Text("Restart") }
                        }
                    }
                }
            }
        }
    }

    private fun buildSenderIntent(mode: StreamSourceMode): Intent {
        val hosts = ArrayList(
            when (Bus.transport) {
                Transport.NETWORK, Transport.DIRECT -> resolvedNetworkTargets()
                Transport.HOTSPOT -> listOfNotNull(Bus.hotspotHost.trim().takeIf { it.isNotBlank() })
                else -> emptyList()
            }
        )
        return Intent(this, SenderService::class.java)
            .putExtra("source_mode", mode.name)
            .putExtra("transport", Bus.transport.name)
            .putStringArrayListExtra("hosts", hosts)
            .putExtra("host", hosts.firstOrNull().orEmpty())
            .putExtra("usb", if (Bus.transport == Transport.USB) Bus.usbName else null)
            .putExtra("bt_addr", Bus.btTargetAddress)
            .putExtra("mute", Bus.mute)
            .putExtra("rate", Bus.sampleRate)
    }

    private fun restoreReceiverListenerIfWanted() {
        if (!Bus.rxOn && Bus.wantRxOn && ReceiverService.instance == null) {
            Bus.rxOn = true
            physicalMediaSession?.isActive = false
            val rxIntent = Intent(this, ReceiverService::class.java)
            if (Bus.wantBtOn && hasBluetoothPermission(this) && BluetoothSppHelper.isEnabled(this)) {
                startForegroundService(rxIntent.setAction(ReceiverService.ACTION_BT_START))
            } else {
                startForegroundService(rxIntent)
            }
        }
    }

    private fun autoReconnectOnStartupIfEnabled() {
        if (!startupAutoReconnectRan.compareAndSet(false, true)) return
        val presetId = intent?.getStringExtra("start_preset_id").orEmpty()
        if (presetId.isNotBlank()) {
            Bus.presets.firstOrNull { it.id == presetId }?.let { preset ->
                Prefs.applyPreset(this, preset)
                if (!Bus.txOn) startStream()
                return
            }
        }
        if (!Bus.autoReconnectStartup || Bus.txOn || Bus.rxOn) return
        if (activeTab == 1 || activeTab == 2) {
            if (Bus.transport == Transport.BLUETOOTH) {
                ensureBluetoothEnabledAndRun {
                    if (Bus.btTargetAddress.isNotBlank() && Bus.streamSourceMode == StreamSourceMode.LocalPlayer && LocalPlayerEngine.queue.isNotEmpty()) {
                        startForegroundService(buildSenderIntent(StreamSourceMode.LocalPlayer))
                    }
                }
            } else if (Bus.streamSourceMode == StreamSourceMode.LocalPlayer && LocalPlayerEngine.queue.isNotEmpty()) {
                when (Bus.transport) {
                    Transport.NETWORK, Transport.DIRECT -> if (resolvedNetworkTargets().isNotEmpty()) {
                        startForegroundService(buildSenderIntent(StreamSourceMode.LocalPlayer))
                    }
                    Transport.HOTSPOT -> if (Bus.hotspotHost.isNotBlank()) {
                        startForegroundService(buildSenderIntent(StreamSourceMode.LocalPlayer))
                    }
                    Transport.USB -> refreshUsb(force = true)
                    Transport.BLUETOOTH -> {}
                }
            }
        }
    }

    private fun registerUsbEvents() {
        if (usbReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbEventsReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        usbReceiverRegistered = true
    }

    private fun registerBtStateReceiver() {
        if (btReceiverRegistered) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        ContextCompat.registerReceiver(this, btStateReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        btReceiverRegistered = true
    }

    fun onTabSelected(index: Int) {
        activeTab = index
        Prefs.saveTab(this, index)
        maybeShowNotificationPrompt()
    }

    private fun maybeShowNotificationPrompt() {
        if (activeTab != 1 || Bus.streamSourceMode != StreamSourceMode.SystemAudio) {
            showNotificationPrompt = false
            return
        }
        if (!notificationGranted && !Prefs.neverAsk(this) && !notificationPromptDismissedThisSession) {
            showNotificationPrompt = true
        }
    }

    fun dismissNotificationPromptForSession() {
        notificationPromptDismissedThisSession = true
        showNotificationPrompt = false
    }

    fun requestPermissionsNow() = requestMissingPermissions()

    private fun requestMissingPermissions() {
        refreshPermissionState(this)
        if (isRequestingPermission) return
        val missing = missingRuntimePermissions(this)
        if (missing.isEmpty()) return
        isRequestingPermission = true
        try { permissionLauncher.launch(missing.toTypedArray()) }
        catch (t: Throwable) { isRequestingPermission = false; logCrash(this, t) }
    }

    fun pickAudioFiles() {
        try {
            pickAudioFilesLauncher.launch(arrayOf("audio/*", "application/ogg", "application/flac"))
        } catch (_: Throwable) {
            Toast.makeText(this, "No file picker available", Toast.LENGTH_SHORT).show()
        }
    }

    fun pickAudioFolder() {
        try {
            pickAudioFolderLauncher.launch(null)
        } catch (_: Throwable) {
            Toast.makeText(this, "Folder picker unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    fun pickLibraryFolder() {
        try {
            pickLibraryFolderLauncher.launch(null)
        } catch (_: Throwable) {
            Toast.makeText(this, "Library folder picker unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    fun pickPlaylistFile() {
        try {
            pickPlaylistLauncher.launch(arrayOf("*/*"))
        } catch (_: Throwable) {
            Toast.makeText(this, "Playlist picker unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    fun pickSquigTxtFile() {
        try {
            importSquigTxtLauncher.launch(arrayOf("text/plain", "text/*", "*/*"))
        } catch (_: Throwable) {
            Toast.makeText(this, "Document picker unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importSquigFromUri(uri: Uri) {
        try {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            val fileName = runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "Squig.link PEQ"
            if (DacItEngine.importSquigLinkPeq(raw, fileName)) {
                Prefs.scheduleSave(this)
                Toast.makeText(this, "Imported PEQ: $fileName (${Bus.rxPeqFilters.size} filters)", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "No valid Squig.link / AutoEq filters found in file", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {
            Toast.makeText(this, "Failed to read PEQ file", Toast.LENGTH_SHORT).show()
        }
    }

    fun exportSettingsJson() {
        try {
            exportBackupJsonLauncher.launch("dacit-backup.json")
        } catch (_: Throwable) {
            Toast.makeText(this, "Save picker unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    fun importSettingsJson() {
        try {
            importBackupJsonLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        } catch (_: Throwable) {
            Toast.makeText(this, "Open picker unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    private fun writeBackupToUri(uri: Uri) {
        try {
            val json = Prefs.exportBackupJson(this)
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            Toast.makeText(this, "Exported DACIt settings & EQ profiles", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(this, "Failed to export settings", Toast.LENGTH_SHORT).show()
        }
    }

    private fun readBackupFromUri(uri: Uri) {
        try {
            val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (Prefs.importBackupJson(this, raw)) {
                Bus.rxDspVersion++
                Toast.makeText(this, "Imported DACIt settings & EQ profiles", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Invalid DACIt backup JSON", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {
            Toast.makeText(this, "Failed to read backup file", Toast.LENGTH_SHORT).show()
        }
    }

    fun ensureBluetoothEnabledAndRun(onReady: (() -> Unit)? = null) {
        refreshPermissionState(this)
        if (!hasBluetoothPermission(this)) {
            if (Build.VERSION.SDK_INT >= 31) {
                pendingBtAction = { ensureBluetoothEnabledAndRun(onReady) }
                btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
            return
        }
        if (BluetoothSppHelper.isEnabled(this)) {
            Bus.btAdapterEnabled = true
            BluetoothSppHelper.refreshPairedDevices(this)
            onReady?.invoke()
            return
        }
        pendingBtAction = onReady
        val autoOk = BluetoothSppHelper.tryEnableAutomatically(this)
        if (autoOk) {
            if (BluetoothSppHelper.isEnabled(this)) {
                pendingBtAction = null
                BluetoothSppHelper.refreshPairedDevices(this)
                onReady?.invoke()
            }
            return
        }
        try {
            btEnableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: Throwable) {
            pendingBtAction = null
            openBluetoothSettings()
        }
    }

    fun ensureBluetoothPermissionAndRefresh() {
        ensureBluetoothEnabledAndRun(null)
    }

    fun openBluetoothSettings() {
        try {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {}
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionState(this)
        BluetoothSppHelper.syncAdapterState(this)
        runCatching { AudioHalHelper.inspectOutputHal(this) }
        notificationGranted = try { MediaControlListener.isGranted(this) } catch (_: Throwable) { false }
        maybeShowNotificationPrompt()
        if (hasBluetoothPermission(this) && BluetoothSppHelper.isEnabled(this)) {
            BluetoothSppHelper.refreshPairedDevices(this)
        }
    }

    override fun onPause() {
        runCatching { Prefs.save(this) }
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        try { handle(intent) } catch (t: Throwable) { logCrash(this, t) }
        val presetId = intent.getStringExtra("start_preset_id").orEmpty()
        if (presetId.isNotBlank()) {
            Bus.presets.firstOrNull { it.id == presetId }?.let { preset ->
                Prefs.applyPreset(this, preset)
                if (!Bus.txOn) startStream()
            }
        }
    }

    override fun onStart() { super.onStart(); physicalMediaSession?.isActive = !Bus.rxOn }
    override fun onStop() {
        foregroundKeyRouter.cancelPending()
        physicalMediaSession?.isActive = false
        super.onStop()
    }

    override fun onDestroy() {
        foregroundKeyRouter.cancelPending()
        if (usbReceiverRegistered) {
            try { unregisterReceiver(usbEventsReceiver) } catch (_: Throwable) {}
            usbReceiverRegistered = false
        }
        if (btReceiverRegistered) {
            try { unregisterReceiver(btStateReceiver) } catch (_: Throwable) {}
            btReceiverRegistered = false
        }
        try { physicalMediaSession?.release() } catch (_: Throwable) {}
        physicalMediaSession = null
        super.onDestroy()
    }

    private fun initPhysicalMediaSession() {
        if (physicalMediaSession != null) return
        val session = MediaSession(this, "DACItPhysical")
        val mediaButtonIntent = Intent(Intent.ACTION_MEDIA_BUTTON).setClass(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, mediaButtonIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        @Suppress("DEPRECATION")
        session.setMediaButtonReceiver(pending)
        @Suppress("DEPRECATION")
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { if (Bus.rxOn) ReceiverService.sendCommandStatic(CMD_PLAY) }
            override fun onPause() { if (Bus.rxOn) ReceiverService.sendCommandStatic(CMD_PAUSE) }
            override fun onSkipToNext() { if (Bus.rxOn) ReceiverService.sendCommandStatic(CMD_NEXT) }
            override fun onSkipToPrevious() { if (Bus.rxOn) ReceiverService.sendCommandStatic(CMD_PREV) }
            override fun onRewind() { if (Bus.rxOn) ReceiverService.sendCommandStatic(encodeSeekStepCmd(false, Bus.seekStepSec)) }
            override fun onFastForward() { if (Bus.rxOn) ReceiverService.sendCommandStatic(encodeSeekStepCmd(true, Bus.seekStepSec)) }
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val keyEvent = mediaButtonIntent.parcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                if (handleKeyEvent(keyEvent)) return true
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
        })
        session.isActive = !Bus.rxOn
        physicalMediaSession = session
    }

    private fun isKeyInterceptActive(code: Int): Boolean {
        val isVolume = code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
        val isMedia = code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_MEDIA_PLAY ||
            code == KeyEvent.KEYCODE_MEDIA_PAUSE || code == KeyEvent.KEYCODE_MEDIA_NEXT ||
            code == KeyEvent.KEYCODE_MEDIA_PREVIOUS || code == KeyEvent.KEYCODE_MEDIA_REWIND ||
            code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || code == KeyEvent.KEYCODE_HEADSETHOOK
        if (Bus.rxOn && Bus.rxRemap != RemapMode.Off) {
            return when (Bus.rxRemap) {
                RemapMode.MediaOnly -> isMedia
                RemapMode.All -> isMedia || isVolume
                RemapMode.Off -> false
            }
        }
        if (Bus.txOn && Bus.remapButtons) {
            return isMedia || isVolume
        }
        return false
    }

    private fun sendActiveKeyCmd(cmd: Int) {
        if (Bus.rxOn && Bus.rxRemap != RemapMode.Off) {
            ReceiverService.sendCommandStatic(cmd)
        } else if (Bus.txOn && Bus.remapButtons) {
            sendMediaCommand(cmd)
        }
    }

    private fun handleKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (!isKeyInterceptActive(code)) return false
        if (foregroundKeyRouter.handleKeyEvent(event)) return true
        if (event.action != KeyEvent.ACTION_DOWN) return false

        val cmd = when (code) {
            KeyEvent.KEYCODE_VOLUME_UP -> CMD_VOL_UP
            KeyEvent.KEYCODE_VOLUME_DOWN -> CMD_VOL_DOWN
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (Bus.rxOn) {
                    if (Bus.rxMediaPaused) CMD_PLAY else CMD_PAUSE
                } else {
                    isPlaying = !isPlaying
                    if (isPlaying) CMD_PLAY else CMD_PAUSE
                }
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { isPlaying = true; CMD_PLAY }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { isPlaying = false; CMD_PAUSE }
            else -> -1
        }
        if (cmd != -1) {
            sendActiveKeyCmd(cmd)
            return true
        }
        return false
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return if (handleKeyEvent(event)) true else super.dispatchKeyEvent(event)
    }

    private fun handle(i: Intent?) {
        if (i?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        val acc = i.parcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY) ?: return
        if (Bus.streamSourceMode == StreamSourceMode.UsbPcBridge && activeTab == 1 && !Bus.rxOn) {
            startForegroundService(buildSenderIntent(StreamSourceMode.UsbPcBridge).putExtra("usb_acc", acc))
        } else {
            startForegroundService(Intent(this, ReceiverService::class.java).putExtra("acc", acc))
        }
    }

    private fun checkExistingAccessory() {
        val um = getSystemService(UsbManager::class.java)
        um.accessoryList?.firstOrNull()?.let { acc ->
            if (Bus.streamSourceMode == StreamSourceMode.UsbPcBridge && activeTab == 1 && !Bus.rxOn) {
                startForegroundService(buildSenderIntent(StreamSourceMode.UsbPcBridge).putExtra("usb_acc", acc))
            } else {
                startForegroundService(Intent(this, ReceiverService::class.java).putExtra("acc", acc))
            }
        }
    }

    fun scan(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - Bus.lastNetworkScanMs < 30_000) return
        Bus.lastNetworkScanMs = now
        if (force) Bus.found.clear()
        Discovery.scan(this) { n, ip ->
            runOnUiThread {
                if (Bus.found.none { it.second == ip }) Bus.found.add(n to ip)
                if (Bus.target.isBlank() && Bus.selectedTargets.isEmpty()) Bus.target = ip
            }
        }
    }

    fun refreshUsb(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - Bus.lastUsbScanMs < 30_000) return
        Bus.lastUsbScanMs = now
        try {
            val l = getSystemService(UsbManager::class.java).deviceList.values.map {
                val name = try { it.productName } catch (_: SecurityException) { null }
                it.deviceName to (name ?: "USB device %04x:%04x".format(it.vendorId, it.productId))
            }
            Bus.usbDevs.clear(); Bus.usbDevs.addAll(l)
            if (l.none { it.first == Bus.usbSel }) Bus.usbSel = l.firstOrNull()?.first ?: ""
        } catch (_: Throwable) {}
    }

    fun toggleTargetHost(host: String, name: String = host) {
        val clean = host.trim()
        if (clean.isBlank()) return
        if (Bus.selectedTargets.contains(clean)) {
            Bus.selectedTargets.remove(clean)
            if (Bus.target == clean) {
                Bus.target = Bus.selectedTargets.firstOrNull().orEmpty()
            }
        } else {
            Bus.selectedTargets.add(clean)
            Bus.target = clean
        }
        if (Bus.found.none { it.second == clean } && Bus.savedReceivers.none { it.host == clean } && name != clean) {
            Prefs.saveReceiver(this, name, clean)
        } else {
            Prefs.save(this)
        }
    }

    fun resolvedNetworkTargets(): List<String> {
        if (Bus.adbTunnelEnabled) return listOf("127.0.0.1")
        val set = LinkedHashSet<String>()
        if (Bus.transport == Transport.DIRECT) {
            val p2pIp = Bus.p2pGroupIp.trim().ifBlank { Bus.directHost.trim() }
            if (p2pIp.isNotBlank()) set.add(p2pIp)
        }
        Bus.selectedTargets.map { it.trim() }.filter { it.isNotBlank() }.forEach { set.add(it) }
        val typed = Bus.target.trim()
        if (set.isEmpty() && typed.isNotBlank()) set.add(typed)
        return set.toList()
    }

    fun toggleAdbTunnel() {
        val next = !Bus.adbTunnelEnabled
        Bus.adbTunnelEnabled = next
        if (next) {
            Bus.transport = Transport.NETWORK
            Bus.target = "127.0.0.1"
            Bus.micTargetHost = "127.0.0.1"
            Bus.useUdpWireless = false
            Bus.micUseUdp = false
            Bus.selectedTargets.clear()
            Bus.selectedTargets.add("127.0.0.1")
        } else if (Bus.target == "127.0.0.1") {
            Bus.target = ""
            Bus.selectedTargets.remove("127.0.0.1")
        }
        Prefs.scheduleSave(this)
    }

    fun toggleMicUplink(hostOverride: String = "") {
        if (Bus.micUplinkOn) {
            MicUplinkService.stop(this)
            Bus.duplexActive = false
            return
        }
        if (!hasAudioPermission(this)) {
            refreshPermissionState(this)
            Bus.micStatus = "Microphone permission required"
            requestMissingPermissions()
            return
        }
        val host = hostOverride.trim()
            .ifBlank { if (Bus.adbTunnelEnabled) "127.0.0.1" else "" }
            .ifBlank { Bus.micTargetHost.trim() }
            .ifBlank { Bus.target.trim() }
            .ifBlank { Bus.savedReceivers.firstOrNull()?.host.orEmpty() }
        if (host.isBlank()) {
            Bus.micStatus = "Enter PC IP address or enable ADB Tunnel"
            return
        }
        MicUplinkService.start(this, host)
    }

    fun toggleDuplexRelay(hostOverride: String = "") {
        if (Bus.duplexActive || (Bus.rxOn && Bus.micUplinkOn)) {
            MicUplinkService.stop(this)
            if (Bus.rxOn) toggleReceiver()
            Bus.duplexActive = false
            return
        }
        if (!hasAudioPermission(this)) {
            refreshPermissionState(this)
            Bus.micStatus = "Grant Microphone permission for two-way relay"
            requestMissingPermissions()
            return
        }
        val host = hostOverride.trim()
            .ifBlank { if (Bus.adbTunnelEnabled) "127.0.0.1" else "" }
            .ifBlank { Bus.micTargetHost.trim() }
            .ifBlank { Bus.target.trim() }
            .ifBlank { Bus.savedReceivers.firstOrNull()?.host.orEmpty() }
        if (host.isBlank()) {
            Bus.micStatus = "Enter PC IP address or enable ADB Tunnel"
            return
        }
        Bus.micUsePort7348 = true
        if (!Bus.rxOn) toggleReceiver()
        MicUplinkService.start(this, host, MIC_PORT)
        Bus.duplexActive = true
    }

    private fun launchProjection() =
        projection.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())

    fun toggleReceiver() {
        val i = Intent(this, ReceiverService::class.java)
        if (Bus.rxOn) {
            if (Bus.hotspotIp.isNotBlank()) {
                HotspotHelper.stop()
                Bus.hotspotIp = ""; Bus.hotspotSsid = ""; Bus.hotspotPass = ""
            }
            BluetoothSppHelper.stopServer()
            Bus.rxOn = false; Bus.wantRxOn = false; Bus.wantBtOn = false
            Bus.rxMediaPaused = false; Bus.rxNote = ""; Bus.rxStatus = "Stopped"; Bus.audioInfo = ""
            TelemetryStore.resetRx()
            Bus.rxUsbConnected = false; Bus.rxNetClients = 0; Bus.rxHotspotConnected = false; Bus.rxBtConnected = false
            Prefs.save(this)
            stopService(i)
            physicalMediaSession?.isActive = true
        } else {
            Bus.rxOn = true; Bus.wantRxOn = true
            Prefs.save(this)
            startForegroundService(i)
            physicalMediaSession?.isActive = false
        }
        DacItWidgetProvider.refreshAll(this)
    }

    fun toggleHotspot() {
        val receiverIntent = Intent(this, ReceiverService::class.java)
        if (Bus.hotspotIp.isNotBlank()) {
            HotspotHelper.stop()
            Bus.hotspotIp = ""; Bus.hotspotSsid = ""; Bus.hotspotPass = ""; Bus.audioInfo = ""
            Bus.rxHotspotConnected = false
            TelemetryStore.resetRx()
            if (Bus.rxOn) {
                Bus.rxOn = false; Bus.wantRxOn = false; Bus.wantBtOn = false
                Prefs.save(this)
                stopService(receiverIntent)
            }
            Bus.rxStatus = "Stopped"
            physicalMediaSession?.isActive = true
        } else {
            if (!hasNearbyOrLocationPermission(this)) {
                refreshPermissionState(this)
                Bus.rxStatus = "Grant Wi-Fi / Location permission to start hotspot"
                requestMissingPermissions()
                return
            }
            if (!Bus.rxOn) {
                Bus.rxOn = true; Bus.wantRxOn = true
                Prefs.save(this)
                startForegroundService(receiverIntent)
            }
            physicalMediaSession?.isActive = false
            HotspotHelper.start(this)
        }
    }

    fun toggleBluetoothListen() {
        val intent = Intent(this, ReceiverService::class.java)
        if (Bus.btOn) {
            Bus.wantBtOn = false
            Prefs.save(this)
            startForegroundService(intent.setAction(ReceiverService.ACTION_BT_STOP))
        } else {
            ensureBluetoothEnabledAndRun {
                Bus.rxOn = true
                Bus.wantRxOn = true
                Bus.wantBtOn = true
                Prefs.save(this)
                physicalMediaSession?.isActive = false
                startForegroundService(Intent(this, ReceiverService::class.java).setAction(ReceiverService.ACTION_BT_START))
            }
        }
    }

    fun sendMediaCommand(cmd: Int) {
        if (Bus.txOn && !Bus.rxOn) {
            if (cmd == CMD_PLAY) isPlaying = true
            else if (cmd == CMD_PAUSE) isPlaying = false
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
    fun openDiagnostics() { showDiagnostics = true }
    fun closeDiagnostics() { showDiagnostics = false }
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
            Bus.txConnectedTransport = null; Bus.txConnectedDetail = ""
            Bus.senderCommandSink = null
            Bus.senderExtSink = null
            Bus.senderInfo = ""
            TelemetryStore.resetTx()
            SenderService.requestCleanStop(this)
            DacItWidgetProvider.refreshAll(this)
        } else startStream()
    }

    fun startStream(forceSourceMode: StreamSourceMode? = null) {
        val mode = forceSourceMode ?: Bus.streamSourceMode
        if (forceSourceMode != null && Bus.streamSourceMode != forceSourceMode) {
            Bus.streamSourceMode = forceSourceMode
            Prefs.scheduleSave(this)
        }
        LocalPlayerEngine.stopStandalonePlayback()
        val isLocal = mode == StreamSourceMode.LocalPlayer && DacItEngine.externalPcmSource == null
        val isBridge = mode == StreamSourceMode.UsbPcBridge
        val isMic = mode == StreamSourceMode.Microphone
        if (isLocal && LocalPlayerEngine.queue.isEmpty()) {
            Toast.makeText(this, "Add audio files in the Player tab first", Toast.LENGTH_SHORT).show()
            onTabSelected(2)
            return
        }
        if (!isLocal && !isBridge && !hasAudioPermission(this)) {
            refreshPermissionState(this)
            Bus.txStatus = if (isMic) "Microphone permission required" else "Audio capture permission required"
            requestMissingPermissions()
            return
        }

        fun proceedTransportReady() {
            when {
                isBridge -> {
                    val bridgeIntent = buildSenderIntent(StreamSourceMode.UsbPcBridge)
                    getSystemService(UsbManager::class.java).accessoryList?.firstOrNull()?.let {
                        bridgeIntent.putExtra("usb_acc", it)
                    }
                    startForegroundService(bridgeIntent)
                }
                isMic -> {
                    startForegroundService(buildSenderIntent(StreamSourceMode.Microphone))
                }
                isLocal || DacItEngine.externalPcmSource != null -> {
                    startForegroundService(buildSenderIntent(StreamSourceMode.LocalPlayer))
                }
                else -> launchProjection()
            }
            DacItWidgetProvider.refreshAll(this)
        }

        when (Bus.transport) {
            Transport.USB -> {
                val d = getSystemService(UsbManager::class.java).deviceList[Bus.usbSel]
                if (d == null) { Bus.txStatus = "No USB device selected"; return }
                Bus.txStatus = "Connecting cable…"
                UsbLink.permit(this, d) {
                    UsbLink.toAccessory(this, d) { acc ->
                        runOnUiThread {
                            if (acc == null) Bus.txStatus = "The Receiver didn't enter accessory mode"
                            else UsbLink.permit(this, acc) {
                                Bus.usbName = acc.deviceName
                                proceedTransportReady()
                            }
                        }
                    }
                }
            }
            Transport.DIRECT -> {
                if (resolvedNetworkTargets().isNotEmpty()) {
                    proceedTransportReady()
                } else {
                    WifiDirectHelper.connect(this) { ip ->
                        Bus.directHost = ip
                        Bus.target = ip
                        proceedTransportReady()
                    }
                }
            }
            Transport.NETWORK -> {
                if (resolvedNetworkTargets().isEmpty()) { Bus.txStatus = "Enter or select a receiver address"; return }
                proceedTransportReady()
            }
            Transport.HOTSPOT -> {
                if (Bus.hotspotHost.isBlank()) { Bus.txStatus = "Enter the hotspot IP from the Receiver screen"; return }
                proceedTransportReady()
            }
            Transport.BLUETOOTH -> {
                ensureBluetoothEnabledAndRun {
                    if (Bus.btTargetAddress.isBlank()) {
                        Bus.txStatus = "Select a paired Bluetooth Receiver"
                    } else {
                        proceedTransportReady()
                    }
                }
            }
        }
    }
}

@Composable
fun App(act: MainActivity) {
    LaunchedEffect(act) {
        snapshotFlow {
            listOf(
                Bus.sampleRate, Bus.bitDepth, Bus.codec, Bus.codecBitrate,
                Bus.captureMediaOnly, Bus.useUdpWireless, Bus.bufferMode, Bus.customBufferMs,
                Bus.mute, Bus.muteMode, Bus.txRestoreVolumeOnStop, Bus.remapButtons, Bus.rxRemap,
                Bus.rxAutoResetVolume, Bus.rxVolumeLockEnabled, Bus.rxVolumeCapPct,
                Bus.rxPlugDefaultVolEnabled, Bus.rxPlugDefaultVolPct, Bus.rxPlugVolMode,
                Bus.rxSoftwareVolumePct, Bus.rxDirectHal, Bus.rxVendorDirectHal, Bus.rxUacEngineMode,
                Bus.rxBootStart, Bus.rxBalance, Bus.rxMono, Bus.seekExponential, Bus.seekStepSec,
                Bus.seekRepeatMs, Bus.seekProtocol, Bus.rxUsbDacAutoRoute,
                Bus.rxOutputDeviceKey, Bus.rxUsbDacPauseOnUnplug, Bus.transport,
                Bus.hotspotHost, Bus.directHost, Bus.target, Bus.usbSel, Bus.btTargetAddress,
                Bus.autoReconnectStartup, Bus.streamSourceMode, Bus.senderAutoMatchRate,
                Bus.rxDspEnabled, Bus.rxEqMode, Bus.rxPreampDb, Bus.rxAutoHeadroom,
                Bus.rxCrossfeedPct, Bus.rxDspVersion, Bus.rxAutoDacProfile, Bus.pinnedTilePresetId,
                Bus.rxIdleStopMinutes, Bus.localPlayerAutoRate, Bus.localPlayerFixedFallback,
                Bus.localPlayerReplayGainMode, Bus.localPlayerReplayGainPreampDb,
                Bus.localOutputTarget, Bus.mdnsEnabled, Bus.libraryFolderUris.size,
                Bus.micGainPct, Bus.micMono, Bus.micNoiseSuppress, Bus.micAgc,
                Bus.micEchoCancel, Bus.micUseVoiceSource, Bus.micUsePort7348,
                Bus.micCodec, Bus.micBitrate, Bus.micUseUdp, Bus.micTargetHost,
                Bus.adbTunnelEnabled
            )
        }.drop(1).collect {
            Prefs.scheduleSave(act)
        }
    }
    LaunchedEffect(Bus.rxRemap) {
        ReceiverService.syncVolumeRemapStatic()
    }

    MaterialTheme(colorScheme = dacDarkColorScheme(), typography = DacTypography) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("DACIt", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                    OutlinedButton(
                        onClick = { act.openDiagnostics() },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("diagnostics_button")
                    ) {
                        Icon(painterResource(R.drawable.ic_logs), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Diagnostics", maxLines = 1, softWrap = false)
                    }
                }
                TabRow(selectedTabIndex = act.activeTab.coerceIn(0, 3), containerColor = Color.Transparent) {
                    Tab(
                        selected = act.activeTab == 0,
                        onClick = { act.onTabSelected(0) },
                        modifier = Modifier.testTag("receiver_tab"),
                        text = { Text("Receiver", maxLines = 1, softWrap = false) }
                    )
                    Tab(
                        selected = act.activeTab == 1,
                        onClick = { act.onTabSelected(1) },
                        modifier = Modifier.testTag("sender_tab"),
                        text = { Text("Sender", maxLines = 1, softWrap = false) }
                    )
                    Tab(
                        selected = act.activeTab == 2,
                        onClick = { act.onTabSelected(2) },
                        modifier = Modifier.testTag("player_tab"),
                        text = { Text("Player", maxLines = 1, softWrap = false) }
                    )
                    Tab(
                        selected = act.activeTab == 3,
                        onClick = { act.onTabSelected(3) },
                        modifier = Modifier.testTag("settings_tab"),
                        text = { Text("Settings", maxLines = 1, softWrap = false) }
                    )
                }
                PermissionRecoveryBanner(act)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (act.activeTab) {
                        0 -> ReceiverScreen(act)
                        1 -> SenderScreen(act)
                        2 -> PlayerScreen(act)
                        else -> SettingsScreen(act)
                    }
                }
            }
        }
        if (act.showQr) QrDialog(Bus.hotspotSsid, Bus.hotspotPass, onClose = { act.closeQr() })
        if (act.showDiagnostics) DiagnosticsDialog(act, onClose = { act.closeDiagnostics() })
        if (act.showNotificationPrompt) NotificationAccessDialog(
            onDismiss = { act.dismissNotificationPromptForSession() },
            onOpenAppInfo = { act.dismissNotificationPromptForSession(); act.openAppInfo() },
            onOpenSettings = { act.dismissNotificationPromptForSession(); act.openNotificationSettings() },
            onNeverAskAgain = { act.setNeverAskAgain(); act.showNotificationPrompt = false }
        )
    }
}
