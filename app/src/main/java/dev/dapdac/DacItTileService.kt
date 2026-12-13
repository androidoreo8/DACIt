package dev.dapdac

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class DacItTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        Prefs.load(this)
        val pinned = Bus.presets.firstOrNull { it.id == Bus.pinnedTilePresetId }
        if (pinned != null) {
            if (Bus.txOn && Bus.activePresetId == pinned.id) {
                SenderService.requestCleanStop(this)
            } else {
                Prefs.applyPreset(this, pinned)
                if (pinned.sourceMode == StreamSourceMode.UsbPcBridge ||
                    (pinned.sourceMode == StreamSourceMode.LocalPlayer && LocalPlayerEngine.queue.isNotEmpty())
                ) {
                    val intent = Intent(this, SenderService::class.java)
                        .putExtra("transport", pinned.transport.name)
                        .putExtra("source_mode", pinned.sourceMode.name)
                        .putExtra("usb", Bus.usbSel)
                        .putExtra("host", effectiveSingleHost())
                        .putExtra("bt_addr", Bus.btTargetAddress)
                        .putStringArrayListExtra("hosts", ArrayList(effectiveTargetHosts()))
                    startForegroundService(intent)
                } else {
                    startActivityAndCollapse(
                        Intent(this, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            .putExtra("start_preset_id", pinned.id)
                    )
                }
            }
        } else {
            if (Bus.rxOn) {
                Bus.wantRxOn = false
                Prefs.save(this)
                stopService(Intent(this, ReceiverService::class.java))
            } else {
                Bus.wantRxOn = true
                Prefs.save(this)
                startForegroundService(Intent(this, ReceiverService::class.java))
            }
        }
        refreshTile()
        DacItWidgetProvider.refreshAll(this)
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        Prefs.load(this)
        val pinned = Bus.presets.firstOrNull { it.id == Bus.pinnedTilePresetId }
        val active = if (pinned != null) Bus.txOn else Bus.rxOn
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = pinned?.name ?: "DACIt Receiver"
        if (Build.VERSION.SDK_INT >= 29) {
            val npTitle = TelemetryStore.txNowPlaying.value.title.takeIf { it.isNotBlank() }
                ?: TelemetryStore.rxNowPlaying.value.title.takeIf { it.isNotBlank() }
            tile.subtitle = when {
                pinned != null && Bus.txOn -> npTitle?.take(26) ?: "${formatRateKHz(Bus.sampleRate)} · ${pinned.transport.name}"
                pinned != null -> "${pinned.transport.name} · ${formatRateKHz(pinned.sampleRate)}"
                Bus.rxOn -> Bus.rxActiveOutputLabel.takeIf { it.isNotBlank() }?.take(28)
                    ?: Bus.rxStatus.take(28).ifBlank { "Listening (${formatRateKHz(Bus.receiverMaxSampleRateHz)})" }
                else -> "Max ${formatRateKHz(Bus.receiverMaxSampleRateHz)} · Tap to listen"
            }
        }
        tile.updateTile()
    }
}

private fun effectiveSingleHost(): String = when (Bus.transport) {
    Transport.HOTSPOT -> Bus.hotspotHost
    Transport.DIRECT -> Bus.directHost.ifBlank { "192.168.49.1" }
    else -> Bus.selectedTargets.firstOrNull() ?: Bus.target
}

private fun effectiveTargetHosts(): List<String> = when (Bus.transport) {
    Transport.HOTSPOT -> listOfNotNull(Bus.hotspotHost.takeIf { it.isNotBlank() })
    Transport.DIRECT -> listOf(Bus.directHost.ifBlank { "192.168.49.1" })
    Transport.NETWORK -> {
        val sel = Bus.selectedTargets.filter { it.isNotBlank() }
        if (sel.isNotEmpty()) sel else listOfNotNull(Bus.target.takeIf { it.isNotBlank() })
    }
    else -> emptyList()
}
