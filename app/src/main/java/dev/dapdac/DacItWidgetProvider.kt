package dev.dapdac

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

class DacItWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        Prefs.load(context)
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, buildRemoteViews(context))
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        Prefs.load(context)
        when (action) {
            ACTION_WIDGET_PLAY_PAUSE -> handlePlayPause(context)
            ACTION_WIDGET_NEXT -> handleNext(context)
            ACTION_WIDGET_PREV -> handlePrev(context)
            ACTION_WIDGET_TOGGLE_RX -> handleToggleRx(context)
        }
        refreshAll(context)
    }

    private fun handlePlayPause(ctx: Context) {
        when {
            Bus.localOutputTarget == LocalOutputTarget.ThisDevice && LocalPlayerEngine.queue.isNotEmpty() -> {
                if (LocalPlayerEngine.standaloneActive) {
                    LocalPlayerEngine.togglePlayPause()
                } else {
                    LocalPlayerEngine.startStandalonePlayback(ctx)
                }
            }
            Bus.txOn && Bus.streamSourceMode == StreamSourceMode.LocalPlayer -> {
                LocalPlayerEngine.togglePlayPause()
            }
            Bus.txOn -> {
                Bus.txPaused = !Bus.txPaused
                val op = if (Bus.txPaused) CMD_PAUSE_STREAM else CMD_RESUME_STREAM
                Bus.senderCommandSink?.invoke(op)
            }
            Bus.rxOn -> {
                ReceiverService.sendCommandStatic(if (Bus.rxMediaPaused) CMD_PLAY else CMD_PAUSE)
            }
            else -> {
                if (LocalPlayerEngine.queue.isNotEmpty()) {
                    LocalPlayerEngine.startStandalonePlayback(ctx)
                } else {
                    ctx.startActivity(
                        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
    }

    private fun handleNext(ctx: Context) {
        when {
            LocalPlayerEngine.standaloneActive || (Bus.txOn && Bus.streamSourceMode == StreamSourceMode.LocalPlayer) -> {
                LocalPlayerEngine.skipNext()
            }
            Bus.txOn -> Bus.senderCommandSink?.invoke(CMD_NEXT)
            Bus.rxOn -> ReceiverService.sendCommandStatic(CMD_NEXT)
            LocalPlayerEngine.queue.isNotEmpty() -> LocalPlayerEngine.skipNext()
        }
    }

    private fun handlePrev(ctx: Context) {
        when {
            LocalPlayerEngine.standaloneActive || (Bus.txOn && Bus.streamSourceMode == StreamSourceMode.LocalPlayer) -> {
                LocalPlayerEngine.skipPrev()
            }
            Bus.txOn -> Bus.senderCommandSink?.invoke(CMD_PREV)
            Bus.rxOn -> ReceiverService.sendCommandStatic(CMD_PREV)
            LocalPlayerEngine.queue.isNotEmpty() -> LocalPlayerEngine.skipPrev()
        }
    }

    private fun handleToggleRx(ctx: Context) {
        val rxIntent = Intent(ctx, ReceiverService::class.java)
        if (Bus.rxOn) {
            if (Bus.hotspotIp.isNotBlank()) {
                HotspotHelper.stop()
                Bus.hotspotIp = ""; Bus.hotspotSsid = ""; Bus.hotspotPass = ""
            }
            BluetoothSppHelper.stopServer()
            Bus.rxOn = false
            Bus.wantRxOn = false
            Bus.rxStatus = "Stopped"
            TelemetryStore.resetRx()
            Prefs.save(ctx)
            ctx.stopService(rxIntent)
        } else {
            Bus.rxOn = true
            Bus.wantRxOn = true
            Prefs.save(ctx)
            ctx.startForegroundService(rxIntent)
        }
    }

    companion object {
        const val ACTION_WIDGET_PLAY_PAUSE = "dev.dapdac.WIDGET_PLAY_PAUSE"
        const val ACTION_WIDGET_NEXT = "dev.dapdac.WIDGET_NEXT"
        const val ACTION_WIDGET_PREV = "dev.dapdac.WIDGET_PREV"
        const val ACTION_WIDGET_TOGGLE_RX = "dev.dapdac.WIDGET_TOGGLE_RX"

        fun refreshAll(ctx: Context) {
            val mgr = runCatching { AppWidgetManager.getInstance(ctx) }.getOrNull() ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, DacItWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val rv = buildRemoteViews(ctx)
            for (id in ids) {
                runCatching { mgr.updateAppWidget(id, rv) }
            }
        }

        private fun buildRemoteViews(ctx: Context): RemoteViews {
            val rv = RemoteViews(ctx.packageName, R.layout.widget_dacit)
            val txNp = TelemetryStore.txNowPlaying.value
            val rxNp = TelemetryStore.rxNowPlaying.value
            val curTrack = LocalPlayerEngine.currentTrack()

            val title = when {
                txNp.isActive && txNp.title.isNotBlank() -> txNp.title
                rxNp.isActive && rxNp.title.isNotBlank() -> rxNp.title
                curTrack != null -> curTrack.title
                Bus.rxOn -> "DACIt Receiver Active"
                Bus.txOn -> "DACIt Streaming"
                else -> "DACIt"
            }

            val subtitle = when {
                LocalPlayerEngine.standaloneActive -> {
                    val fmt = curTrack?.formatTag?.takeIf { it.isNotBlank() } ?: formatRateKHz(Bus.sampleRate)
                    "This Device · $fmt"
                }
                Bus.txOn -> {
                    val kbpsStr = if (Bus.txKbps > 0) " · ${Bus.txKbps} kbps" else ""
                    "${Bus.transport.name} · ${formatRateKHz(Bus.sampleRate)}$kbpsStr"
                }
                Bus.rxOn -> {
                    val out = Bus.rxActiveOutputLabel.ifBlank { Bus.rxStatus }
                    val rateStr = if (Bus.rxKbps > 0) " (${Bus.rxKbps} kbps)" else ""
                    "$out$rateStr".take(42)
                }
                curTrack != null -> "${curTrack.artist.ifBlank { "Queued" }} · ${curTrack.formatTag}"
                else -> "Max DAC ${formatRateKHz(Bus.receiverMaxSampleRateHz)} · Tap RX or Play"
            }

            val isPlayingNow = when {
                LocalPlayerEngine.standaloneActive -> LocalPlayerEngine.playing
                Bus.txOn && Bus.streamSourceMode == StreamSourceMode.LocalPlayer -> LocalPlayerEngine.playing
                Bus.txOn -> !Bus.txPaused
                Bus.rxOn -> !Bus.rxMediaPaused && (rxNp.isPlaying || Bus.rxNetClients > 0 || Bus.rxUsbConnected || Bus.rxBtConnected)
                else -> false
            }

            rv.setTextViewText(R.id.widget_title, title)
            rv.setTextViewText(R.id.widget_subtitle, subtitle)
            rv.setTextViewText(R.id.widget_rx_btn, if (Bus.rxOn) "RX ON" else "RX OFF")
            rv.setImageViewResource(R.id.widget_play_pause_btn, if (isPlayingNow) R.drawable.ic_pause else R.drawable.ic_play)

            val launchIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val launchPi = PendingIntent.getActivity(
                ctx, 900, launchIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            rv.setOnClickPendingIntent(R.id.widget_title, launchPi)
            rv.setOnClickPendingIntent(R.id.widget_subtitle, launchPi)
            rv.setOnClickPendingIntent(R.id.widget_logo, launchPi)

            rv.setOnClickPendingIntent(R.id.widget_play_pause_btn, actionPi(ctx, 901, ACTION_WIDGET_PLAY_PAUSE))
            rv.setOnClickPendingIntent(R.id.widget_next_btn, actionPi(ctx, 902, ACTION_WIDGET_NEXT))
            rv.setOnClickPendingIntent(R.id.widget_prev_btn, actionPi(ctx, 903, ACTION_WIDGET_PREV))
            rv.setOnClickPendingIntent(R.id.widget_rx_btn, actionPi(ctx, 904, ACTION_WIDGET_TOGGLE_RX))
            return rv
        }

        private fun actionPi(ctx: Context, reqCode: Int, action: String): PendingIntent {
            val intent = Intent(ctx, DacItWidgetProvider::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                ctx, reqCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
