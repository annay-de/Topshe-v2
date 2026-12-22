package org.annay.topshe

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService

/**
 * "Notification access" lets Alfred see and control other apps' players (Spotify) directly, the way
 * a car or headphones do. That's what makes "play X" start the first result instead of just
 * showing Spotify's search. Alfred doesn't read your notifications; the service below is empty.
 */
class MediaListener : NotificationListenerService() {
    data class Note(val app: String, val title: String, val text: String, val at: Long)

    override fun onListenerConnected() { me = this }
    override fun onListenerDisconnected() { if (me === this) me = null }

    // Remembers recent messages (in memory only, never saved) so "read my messages" works
    override fun onNotificationPosted(sbn: android.service.notification.StatusBarNotification?) {
        val n = sbn ?: return
        if (n.isOngoing || n.packageName == packageName) return
        val ex = n.notification.extras
        val title = ex.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (ex.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(android.app.Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val app = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(n.packageName, 0)).toString() }.getOrDefault(n.packageName)
        synchronized(notes) {
            notes.removeAll { it.app == app && it.title == title && it.text == text }
            notes.add(0, Note(app, title, text.take(300), System.currentTimeMillis()))
            while (notes.size > 40) notes.removeAt(notes.size - 1)
        }
    }

    companion object {
        @Volatile private var me: MediaListener? = null
        private val notes = mutableListOf<Note>()
        private val SKIP = setOf("android", "com.android.systemui")

        fun recent(maxAgeMs: Long = 6 * 3600_000L): List<Note> = synchronized(notes) {
            notes.filter { System.currentTimeMillis() - it.at < maxAgeMs && it.app !in SKIP }
        }

        fun setDnd(on: Boolean): Boolean = me?.let {
            runCatching { it.requestInterruptionFilter(if (on) INTERRUPTION_FILTER_PRIORITY else INTERRUPTION_FILTER_ALL); true }.getOrDefault(false)
        } ?: false
    }
}

object MediaAccess {
    fun granted(ctx: Context): Boolean =
        Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")
            ?.contains(ctx.packageName) == true

    /** Spotify's player, if Spotify is running (null without notification access). */
    fun controller(ctx: Context, pkg: String): MediaController? = runCatching {
        val msm = ctx.getSystemService(MediaSessionManager::class.java)
        msm.getActiveSessions(ComponentName(ctx, MediaListener::class.java)).firstOrNull { it.packageName == pkg }
    }.getOrNull()

    /** Asks the player to search and play the top result. */
    fun playFromSearch(c: MediaController, query: String): Boolean = runCatching {
        c.transportControls.playFromSearch(query, Bundle()); true
    }.getOrDefault(false)
}
