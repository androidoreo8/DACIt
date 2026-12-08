package dev.dapdac

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.service.notification.NotificationListenerService
import android.util.Log

class MediaControlListener : NotificationListenerService() {
    companion object {
        @Volatile private var instance: MediaControlListener? = null
        @Volatile private var component: ComponentName? = null

        fun play() { instance?.activeController()?.transportControls?.play() }
        fun pause() { instance?.activeController()?.transportControls?.pause() }
        fun next() { instance?.activeController()?.transportControls?.skipToNext() }
        fun prev() { instance?.activeController()?.transportControls?.skipToPrevious() }

        /** Auto-mute fix: get the session ID directly from the active controller. */
        fun muteCurrentSession(service: SenderService) {
            val c = instance?.activeController() ?: return
            val token = c.sessionToken
            // MediaSession.Token wraps the session ID; extract it via reflection
            // or use the public getSessionId() if available on the API level.
            val sessionId = sessionIdOf(token)
            if (sessionId != 0) service.attachMuteEffect(sessionId, c.packageName)
        }

        fun isGranted(ctx: Context): Boolean {
            val cn = ComponentName(ctx, MediaControlListener::class.java)
            val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
            return nm.isNotificationListenerAccessGranted(cn)
        }

        private fun sessionIdOf(token: android.media.session.MediaSession.Token): Int {
            return try {
                val m = token.javaClass.getMethod("getSessionId")
                m.invoke(token) as Int
            } catch (_: Exception) { 0 }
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
        } catch (_: SecurityException) { null }
    }

    private fun activeController(): MediaController? {
        if (controller == null) refreshController()
        return controller
    }
}
