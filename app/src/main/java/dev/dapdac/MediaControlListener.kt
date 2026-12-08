package dev.dapdac

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.service.notification.NotificationListenerService
import android.util.Log

class MediaControlListener : NotificationListenerService() {
    companion object {
        @Volatile private var instance: MediaControlListener? = null
        @Volatile private var component: ComponentName? = null

        fun play(): String {
            val c = instance?.activeController() ?: return "no controller"
            c.transportControls?.play()
            return "sent to ${c.packageName}"
        }
        fun pause(): String {
            val c = instance?.activeController() ?: return "no controller"
            c.transportControls?.pause()
            return "sent to ${c.packageName}"
        }
        fun next(): String {
            val c = instance?.activeController() ?: return "no controller"
            c.transportControls?.skipToNext()
            return "sent to ${c.packageName}"
        }
        fun prev(): String {
            val c = instance?.activeController() ?: return "no controller"
            c.transportControls?.skipToPrevious()
            return "sent to ${c.packageName}"
        }

        /** Best-effort auto-mute: read the active session ID and attach the effect. */
        fun muteCurrentSession(service: SenderService) {
            val c = instance?.activeController() ?: return
            val id = sessionIdOf(c.sessionToken)
            if (id != 0) service.attachMuteEffect(id, c.packageName)
        }

        fun isGranted(ctx: Context): Boolean {
            val cn = ComponentName(ctx, MediaControlListener::class.java)
            val nm = ctx.getSystemService(NotificationManager::class.java)
            return nm.isNotificationListenerAccessGranted(cn)
        }

        private fun sessionIdOf(token: MediaSession.Token): Int {
            return try {
                val m = token.javaClass.getMethod("getSessionId")
                (m.invoke(token) as? Int) ?: 0
            } catch (_: Throwable) { 0 }
        }
    }

    private var controller: MediaController? = null

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        component = ComponentName(this, MediaControlListener::class.java)
        refreshController()
        Log.d("DACIt", "Notification listener connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        instance = null
        controller = null
    }

    private fun refreshController() {
        val cn = component ?: return
        val msm = getSystemService(MediaSessionManager::class.java)
        controller = try {
            msm.getActiveSessions(cn).firstOrNull()
        } catch (_: Throwable) { null }
    }

    private fun activeController(): MediaController? {
        val cn = component ?: return controller
        val msm = getSystemService(MediaSessionManager::class.java)
        val all = try {
            msm.getActiveSessions(cn)
        } catch (_: Throwable) { emptyList() }
        // Prefer the controller that's actually playing
        val playing = all.firstOrNull {
            it.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING
        }
        return playing ?: all.firstOrNull() ?: controller
    }
}
