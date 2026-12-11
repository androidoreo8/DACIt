package dev.dapdac

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Log
import android.view.KeyEvent

class MediaControlListener : NotificationListenerService() {
    companion object {
        @Volatile private var instance: MediaControlListener? = null
        @Volatile private var component: ComponentName? = null

        private val seekLock = Any()
        private var lastSeekTargetMs: Long = -1L
        private var lastSeekAtElapsedMs: Long = 0L
        private var lastSeekPkg: String = ""
        private var lastSeekTrackKey: String = ""
        private var lastMetaTrackKey: String = ""
        private var lastMetaArtPair: Pair<String, ByteArray>? = null

        fun play(ctx: Context? = null): String {
            endSeekSession()
            val c = resolveController(ctx) ?: return "no controller"
            c.transportControls.play()
            return "sent to ${c.packageName}"
        }
        fun pause(ctx: Context? = null): String {
            endSeekSession()
            val c = resolveController(ctx) ?: return "no controller"
            c.transportControls.pause()
            return "sent to ${c.packageName}"
        }
        fun next(ctx: Context? = null): String {
            endSeekSession()
            val c = resolveController(ctx) ?: return "no controller"
            c.transportControls.skipToNext()
            return "sent to ${c.packageName}"
        }
        fun prev(ctx: Context? = null): String {
            endSeekSession()
            val c = resolveController(ctx) ?: return "no controller"
            c.transportControls.skipToPrevious()
            return "sent to ${c.packageName}"
        }

        fun seekToPositionMs(ctx: Context? = null, posMs: Long): String {
            endSeekSession()
            val c = resolveController(ctx) ?: return "no controller"
            val clamped = posMs.coerceAtLeast(0L)
            c.transportControls.seekTo(clamped)
            return "seekTo ${clamped / 1000}s (${c.packageName})"
        }

        fun snapshotActiveMeta(ctx: Context?): Pair<NowPlayingSnapshot, ByteArray?>? {
            val c = resolveController(ctx) ?: return null
            val meta = c.metadata
            val st = c.playbackState
            val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
            val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST).orEmpty()
            val album = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
            if (title.isBlank() && artist.isBlank()) return null

            val duration = (meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)
            val nowElapsed = SystemClock.elapsedRealtime()
            val rawPos = st?.position ?: 0L
            val playing = st?.state == PlaybackState.STATE_PLAYING || st?.state == PlaybackState.STATE_BUFFERING
            val speed = if (playing && (st?.playbackSpeed ?: 0f) > 0f) st!!.playbackSpeed else 0f
            val lastUpd = st?.lastPositionUpdateTime ?: 0L
            val extra = if (lastUpd > 0L) (nowElapsed - lastUpd).coerceIn(0L, 15_000L) else 0L
            val posMs = (rawPos + (extra * speed).toLong()).coerceAtLeast(0L).let { p ->
                if (duration > 0L) p.coerceAtMost(duration) else p
            }

            val trackKey = "${c.packageName}|$title|$artist|$album"
            val bmp = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            val artPair = synchronized(seekLock) {
                if (trackKey == lastMetaTrackKey && lastMetaArtPair != null) {
                    lastMetaArtPair
                } else if (bmp != null) {
                    val enc = TelemetryStore.encodeArtworkWebp(bmp)
                    if (enc != null) {
                        lastMetaTrackKey = trackKey
                        lastMetaArtPair = enc
                    }
                    enc
                } else null
            }
            val srcPkg = c.packageName?.substringAfterLast('.')?.replaceFirstChar { it.uppercase() } ?: "Media"
            val snap = NowPlayingSnapshot(
                title = title,
                artist = artist,
                album = album,
                sourceLabel = srcPkg,
                durationMs = duration,
                positionMs = posMs,
                positionUpdatedElapsedMs = nowElapsed,
                isPlaying = playing,
                artHash = artPair?.first.orEmpty(),
                artBitmap = bmp,
                accentArgb = bmp?.let { TelemetryStore.sampleAccentArgb(it) } ?: 0
            )
            return snap to artPair?.second
        }

        fun endSeekSession() {
            synchronized(seekLock) {
                lastSeekTargetMs = -1L
                lastSeekAtElapsedMs = 0L
                lastSeekPkg = ""
                lastSeekTrackKey = ""
            }
        }

        fun seek(ctx: Context? = null, forward: Boolean, stepSecOverride: Int? = null): String {
            val stepSec = (stepSecOverride ?: Bus.seekStepSec).coerceIn(1, 60)
            val c = resolveController(ctx)
            if (c == null) {
                val proto = Bus.seekProtocol
                if (ctx != null && (proto == SeekProtocol.Auto || proto == SeekProtocol.MediaKey)) {
                    dispatchSeekKey(ctx, forward)
                    return "key fallback"
                }
                return "no controller"
            }

            val pkg = c.packageName ?: "player"
            val state = c.playbackState
            val meta = c.metadata
            val actions = state?.actions ?: 0L
            val proto = Bus.seekProtocol

            fun trySeekTo(): String? {
                val nowElapsed = SystemClock.elapsedRealtime()
                val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
                val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
                val trackKey = "$title|$artist"
                val duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: -1L
                val deltaMs = (if (forward) stepSec else -stepSec) * 1000L

                val targetMs: Long = synchronized(seekLock) {
                    val cursorFresh = lastSeekTargetMs >= 0L &&
                        (nowElapsed - lastSeekAtElapsedMs) <= 1600L &&
                        lastSeekPkg == pkg &&
                        lastSeekTrackKey == trackKey

                    val basePos: Long = if (cursorFresh) {
                        lastSeekTargetMs
                    } else {
                        val rawPos = state?.position ?: -1L
                        if (rawPos >= 0L) {
                            val speed = if (state?.state == PlaybackState.STATE_PLAYING && state.playbackSpeed > 0f) {
                                state.playbackSpeed
                            } else 0f
                            val lastUpdate = state?.lastPositionUpdateTime ?: 0L
                            val elapsedSinceUpdate = if (lastUpdate > 0L) {
                                (nowElapsed - lastUpdate).coerceIn(0L, 15_000L)
                            } else 0L
                            (rawPos + (elapsedSinceUpdate * speed).toLong()).coerceAtLeast(0L)
                        } else {
                            -1L
                        }
                    }

                    if (basePos < 0L) return null
                    val rawTarget = (basePos + deltaMs).coerceAtLeast(0L)
                    val clamped = if (duration > 0L) rawTarget.coerceAtMost(duration) else rawTarget
                    lastSeekTargetMs = clamped
                    lastSeekAtElapsedMs = nowElapsed
                    lastSeekPkg = pkg
                    lastSeekTrackKey = trackKey
                    clamped
                }

                c.transportControls.seekTo(targetMs)
                return "seekTo ${targetMs / 1000}s ($pkg)"
            }

            fun tryCustomAction(): String? {
                val customs = state?.customActions ?: return null
                val match = customs.firstOrNull { ca ->
                    val haystack = "${ca.action} ${ca.name}".lowercase()
                    if (forward) {
                        haystack.contains("forward") || haystack.contains("fwd") ||
                            haystack.contains("skip_ahead") || haystack.contains("fast")
                    } else {
                        haystack.contains("rewind") || haystack.contains("replay") ||
                            haystack.contains("back") || haystack.contains("skip_back")
                    }
                } ?: return null
                c.transportControls.sendCustomAction(match, match.extras)
                return "customAction (${match.name})"
            }

            fun tryTransportFfRw(): String? {
                if (forward) c.transportControls.fastForward() else c.transportControls.rewind()
                return if (forward) "fastForward ($pkg)" else "rewind ($pkg)"
            }

            return when (proto) {
                SeekProtocol.SeekTo -> trySeekTo() ?: "no position"
                SeekProtocol.TransportFF -> tryTransportFfRw() ?: "error"
                SeekProtocol.MediaKey -> {
                    val keyCtx = ctx ?: instance
                    if (keyCtx != null) {
                        dispatchSeekKey(keyCtx, forward)
                        "mediaKey ($pkg)"
                    } else "no controller"
                }
                SeekProtocol.Auto -> {
                    val supportsSeekTo = (actions and PlaybackState.ACTION_SEEK_TO) != 0L
                    val supportsFfRw = if (forward) {
                        (actions and PlaybackState.ACTION_FAST_FORWARD) != 0L
                    } else {
                        (actions and PlaybackState.ACTION_REWIND) != 0L
                    }
                    // Tier 1: Monotonic position seekTo (ReChord, BitChord, Laya, MusicBeat, YTM, Tidal, Qobuz, Apple Music, Spotify music)
                    if (supportsSeekTo || (!supportsFfRw && (state?.position ?: -1L) >= 0L)) {
                        trySeekTo()?.let { return it }
                    }
                    // Tier 2: Custom skip action (Spotify podcasts/audiobooks)
                    if (!supportsFfRw) {
                        tryCustomAction()?.let { return it }
                    }
                    // Tier 3: Transport fastForward / rewind
                    if (supportsFfRw) {
                        tryTransportFfRw()?.let { return it }
                    }
                    // Tier 4: Fallback seekTo even if flags omitted, then CustomAction, then MediaKey
                    trySeekTo()
                        ?: tryCustomAction()
                        ?: run {
                            val keyCtx = ctx ?: instance
                            if (keyCtx != null) {
                                dispatchSeekKey(keyCtx, forward)
                                "mediaKey ($pkg)"
                            } else {
                                tryTransportFfRw() ?: "no controller"
                            }
                        }
                }
            }
        }

        private fun dispatchSeekKey(ctx: Context, forward: Boolean) {
            val am = ctx.getSystemService(AudioManager::class.java)
            val keyCode = if (forward) KeyEvent.KEYCODE_MEDIA_FAST_FORWARD else KeyEvent.KEYCODE_MEDIA_REWIND
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }

        fun isCurrentlyPlaying(ctx: Context? = null): Boolean? {
            val c = resolveController(ctx) ?: return null
            val st = c.playbackState?.state ?: return null
            return st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
        }

        fun activeMediaPackages(ctx: Context): List<String> {
            if (!isGranted(ctx)) return emptyList()
            return try {
                val cn = ComponentName(ctx, MediaControlListener::class.java)
                val msm = ctx.getSystemService(MediaSessionManager::class.java)
                msm.getActiveSessions(cn)
                    .mapNotNull { it.packageName }
                    .filter { it != ctx.packageName }
                    .distinct()
            } catch (_: Throwable) {
                emptyList()
            }
        }

        /** Best-effort auto-mute: read the active session ID and attach the effect. */
        fun muteCurrentSession(ctx: Context, controller: SenderMuteController) {
            val c = resolveController(ctx) ?: return
            val id = sessionIdOf(c.sessionToken)
            if (id != 0) controller.attachSessionEffect(id, c.packageName)
        }

        fun muteCurrentSession(controller: SenderMuteController) {
            val inst = instance ?: return
            muteCurrentSession(inst, controller)
        }

        fun isGranted(ctx: Context): Boolean {
            val cn = ComponentName(ctx, MediaControlListener::class.java)
            val nm = ctx.getSystemService(NotificationManager::class.java)
            return nm.isNotificationListenerAccessGranted(cn)
        }

        private fun resolveController(ctx: Context?): MediaController? {
            instance?.activeController()?.let { return it }
            if (ctx != null && isGranted(ctx)) {
                val cn = ComponentName(ctx, MediaControlListener::class.java)
                val msm = ctx.getSystemService(MediaSessionManager::class.java)
                val all = try { msm.getActiveSessions(cn) } catch (_: Throwable) { emptyList() }
                return pickController(all, ctx.packageName)
            }
            return null
        }

        private fun pickController(all: List<MediaController>, selfPkg: String): MediaController? {
            val external = all.filter { it.packageName != selfPkg }
            val playing = external.firstOrNull {
                val st = it.playbackState?.state
                st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
            }
            if (playing != null) return playing
            val paused = external.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PAUSED
            }
            return paused ?: external.firstOrNull()
        }

        private fun sessionIdOf(token: MediaSession.Token): Int {
            return try {
                val m = token.javaClass.getMethod("getSessionId")
                (m.invoke(token) as? Int) ?: 0
            } catch (_: Throwable) { 0 }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null
    private var trackedController: MediaController? = null

    private fun pushSystemMetaIfActive() {
        if (Bus.streamSourceMode != StreamSourceMode.SystemAudio) return
        val pair = snapshotActiveMeta(this) ?: return
        TelemetryStore.publishTxNowPlaying(pair.first)
        SenderService.onSourceMetaChanged(pair.first, pair.second)
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val st = state?.state ?: return
            val pkg = trackedController?.packageName ?: return
            when (st) {
                PlaybackState.STATE_PLAYING -> SenderService.onSourcePlaybackChanged(true, pkg)
                PlaybackState.STATE_PAUSED, PlaybackState.STATE_STOPPED -> SenderService.onSourcePlaybackChanged(false, pkg)
            }
            pushSystemMetaIfActive()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            pushSystemMetaIfActive()
        }
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        val picked = list?.let { pickController(it, packageName) }
        mainHandler.post { attachTrackedController(picked) }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        val cn = ComponentName(this, MediaControlListener::class.java)
        component = cn
        refreshController()
        try {
            val msm = getSystemService(MediaSessionManager::class.java)
            msm.addOnActiveSessionsChangedListener(sessionsListener, cn, mainHandler)
        } catch (_: Throwable) {}
        Log.d("DACIt", "Notification listener connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        try {
            getSystemService(MediaSessionManager::class.java)
                .removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Throwable) {}
        detachTrackedController()
        instance = null
        controller = null
    }

    private fun attachTrackedController(next: MediaController?) {
        if (trackedController?.sessionToken == next?.sessionToken) {
            controller = next
            return
        }
        detachTrackedController()
        trackedController = next
        controller = next
        if (next != null) {
            try { next.registerCallback(controllerCallback, mainHandler) } catch (_: Throwable) {}
            pushSystemMetaIfActive()
        }
    }

    private fun detachTrackedController() {
        try { trackedController?.unregisterCallback(controllerCallback) } catch (_: Throwable) {}
        trackedController = null
    }

    private fun refreshController() {
        val cn = component ?: return
        val msm = getSystemService(MediaSessionManager::class.java)
        val picked = try {
            pickController(msm.getActiveSessions(cn), packageName)
        } catch (_: Throwable) { null }
        mainHandler.post { attachTrackedController(picked) }
    }

    private fun activeController(): MediaController? {
        val cn = component ?: return controller?.takeIf { it.packageName != packageName }
        val msm = getSystemService(MediaSessionManager::class.java)
        val all = try {
            msm.getActiveSessions(cn)
        } catch (_: Throwable) { emptyList() }
        val picked = pickController(all, packageName)
        if (picked != null) {
            mainHandler.post { attachTrackedController(picked) }
            return picked
        }
        return controller?.takeIf { it.packageName != packageName }
    }
}
