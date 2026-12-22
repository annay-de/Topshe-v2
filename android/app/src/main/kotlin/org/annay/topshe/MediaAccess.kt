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
        if (n.packageName in MESSENGERS && Prefs(this).announceMessages) Announcer.maybe(this, app, title, text)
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
        private val MESSENGERS = setOf("com.whatsapp", "com.whatsapp.w4b", "com.google.android.apps.messaging",
            "org.telegram.messenger", "com.instagram.android", "com.Slack", "com.discord", "com.samsung.android.messaging")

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


/** Reads new messages aloud while headphones are connected (like Siri's Announce Notifications). */
object Announcer {
    private var tts: android.speech.tts.TextToSpeech? = null
    private var lastKey = ""
    private var lastAt = 0L

    private fun headphones(ctx: android.content.Context): Boolean {
        val am = ctx.getSystemService(android.media.AudioManager::class.java)
        return am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type in setOf(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES, android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
                android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
    }

    fun maybe(ctx: android.content.Context, app: String, title: String, text: String) {
        if (!headphones(ctx) || text.isBlank()) return
        if (ListenerService.state == ListenerService.State.HEARING || ListenerService.state == ListenerService.State.BUSY) return
        val key = "$app|$title|$text"
        if (key == lastKey || System.currentTimeMillis() - lastAt < 4000) return
        lastKey = key; lastAt = System.currentTimeMillis()
        val say = "$title on $app: ${text.take(220)}"
        val t = tts
        if (t == null) {
            tts = android.speech.tts.TextToSpeech(ctx.applicationContext) { st ->
                if (st == android.speech.tts.TextToSpeech.SUCCESS) tts?.speak(say, android.speech.tts.TextToSpeech.QUEUE_ADD, null, key)
            }
        } else t.speak(say, android.speech.tts.TextToSpeech.QUEUE_ADD, null, key)
    }
}
