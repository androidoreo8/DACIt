package dev.dapdac

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.util.Log

class MediaControlListener : NotificationListenerService() {
    companion object {
        @Volatile private var instance: MediaControlListener? = null
        @Volatile private var component: ComponentName? = null

        fun play(ctx: Context? = null): String {
            val c = resolveController(ctx) ?: return "no controller"
            c.transportControls.play()
            return "sent to ${c.packageName}"
        }
        fun pause(ctx: Context? = null): String {
            val c = resolveController(ctx) ?: return "no controller"
            c.transportControls.pause()
            return "sent to ${c.packageName}"
        }
        fun next(ctx: Context? = null): String {
            val c = resolveController(ctx) ?: return "no controller"
            c.transportControls.skipToNext()
            return "sent to ${c.packageName}"
        }
        fun prev(ctx: Context? = null): String {
            val c = resolveController(ctx) ?: return "no controller"
            c.transportControls.skipToPrevious()
            return "sent to ${c.packageName}"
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

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val st = state?.state ?: return
            val pkg = trackedController?.packageName ?: return
            when (st) {
                PlaybackState.STATE_PLAYING -> SenderService.onSourcePlaybackChanged(true, pkg)
                PlaybackState.STATE_PAUSED, PlaybackState.STATE_STOPPED -> SenderService.onSourcePlaybackChanged(false, pkg)
            }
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
