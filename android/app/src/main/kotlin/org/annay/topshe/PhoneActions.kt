package org.annay.topshe

import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.CalendarContract
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/** Newer actions (Siri-style): navigation, calendar, flashlight, Do Not Disturb, volume, notifications, web. */
class PhoneActions(private val ctx: Context, private val speaker: Speaker) {

    private fun start(i: Intent): Boolean = runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false)

    suspend fun navigate(a: JSONObject) {
        val dest = a.optString("destination").ifBlank { return speaker.say("Where to?") }
        val mode = when (a.optString("mode")) { "walking", "walk" -> "w"; "bike", "cycling" -> "b"; "two_wheeler", "bike_motor" -> "l"; else -> "d" }
        val ok = start(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(dest) + "&mode=$mode")).setPackage("com.google.android.apps.maps"))
            || start(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(dest))))
        speaker.say(if (ok) "Starting directions to $dest." else "I couldn't open Maps.")
    }

    /** Day words -> a calendar date. */
    private fun dayCal(day: String): Calendar {
        val c = Calendar.getInstance()
        val d = day.lowercase().trim()
        when {
            d.isBlank() || d == "today" -> {}
            d == "tomorrow" -> c.add(Calendar.DAY_OF_YEAR, 1)
            d == "day after tomorrow" -> c.add(Calendar.DAY_OF_YEAR, 2)
            else -> {
                val names = listOf("sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday")
                val idx = names.indexOfFirst { d.contains(it) }
                if (idx >= 0) { var diff = (idx + 1) - c.get(Calendar.DAY_OF_WEEK); if (diff <= 0) diff += 7; c.add(Calendar.DAY_OF_YEAR, diff) }
                else runCatching { c.time = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(d)!! }
            }
        }
        return c
    }

    private fun primaryCalendar(): Long? {
        val cur = ctx.contentResolver.query(CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),
            null, null, null) ?: return null
        cur.use {
            var best: Long? = null
            while (it.moveToNext()) {
                if (it.getInt(2) < CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) continue
                if (best == null) best = it.getLong(0)
                if (it.getInt(1) == 1) return it.getLong(0)
            }
            return best
        }
    }

    suspend fun calendarAdd(a: JSONObject) {
        val title = a.optString("title").ifBlank { "Event" }
        val c = dayCal(a.optString("day"))
        c.set(Calendar.HOUR_OF_DAY, a.optInt("hour", 9)); c.set(Calendar.MINUTE, a.optInt("minute", 0)); c.set(Calendar.SECOND, 0)
        val startMs = c.timeInMillis
        val endMs = startMs + a.optInt("duration_minutes", 60) * 60_000L
        val cal = runCatching { primaryCalendar() }.getOrNull()
        if (cal == null) {                                    // no permission/calendar: open the add screen instead
            start(Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, title)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs).putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs))
            return speaker.say("I opened the calendar with it filled in. Tap save.")
        }
        val v = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, cal); put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, startMs); put(CalendarContract.Events.DTEND, endMs)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
        }
        val ok = runCatching { ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v) != null }.getOrDefault(false)
        val when_ = SimpleDateFormat("EEEE 'at' h:mm a", Locale.ENGLISH).format(c.time)
        speaker.say(if (ok) "Added $title on $when_." else "I couldn't add it to your calendar.")
    }

    suspend fun calendarRead(a: JSONObject) {
        val c = dayCal(a.optString("day")); c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0)
        val from = c.timeInMillis; val to = from + 24 * 3600_000L
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().appendPath(from.toString()).appendPath(to.toString()).build()
        val items = mutableListOf<String>()
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.ALL_DAY),
                null, null, CalendarContract.Instances.BEGIN)?.use {
                while (it.moveToNext()) {
                    val t = it.getString(0) ?: continue
                    items += if (it.getInt(2) == 1) "$t (all day)" else t + " at " + SimpleDateFormat("h:mm a", Locale.ENGLISH).format(it.getLong(1))
                }
            }
        }.onFailure { return speaker.say("I need calendar permission. Open Alfred, Settings, and allow permissions.") }
        val dayName = a.optString("day").ifBlank { "today" }
        speaker.say(if (items.isEmpty()) "Nothing on your calendar $dayName." else "$dayName you have: " + items.take(6).joinToString("; ") + ".")
    }

    suspend fun flashlight(on: Boolean) {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            ?: return speaker.say("This phone has no flashlight I can use.")
        runCatching { cm.setTorchMode(id, on) }.onFailure { return speaker.say("I couldn't switch the flashlight.") }
        speaker.say(if (on) "Flashlight on." else "Flashlight off.")
    }

    suspend fun dnd(on: Boolean) {
        val ok = MediaListener.setDnd(on) || runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (!nm.isNotificationPolicyAccessGranted) error("no access")
            nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL); true
        }.getOrDefault(false)
        speaker.say(if (!ok) "I need notification access for that. Allow it in Alfred's Setup." else if (on) "Do Not Disturb is on." else "Do Not Disturb is off.")
    }

    suspend fun setVolume(a: JSONObject) {
        val am = ctx.getSystemService(AudioManager::class.java)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val pct = a.optInt("percent", -1).takeIf { it in 0..100 } ?: return speaker.say("What volume? Say a percent.")
        am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * pct + 50) / 100, 0)
        speaker.say("Volume $pct percent.")
    }

    /** Reads your recent notifications (messages first) out loud. */
    suspend fun readNotifications(a: JSONObject) {
        val from = a.optString("app").lowercase()
        val list = MediaListener.recent().filter { from.isBlank() || it.app.lowercase().contains(from) }
        if (list.isEmpty()) return speaker.say(if (MediaAccess.granted(ctx)) "No new messages." else "I need notification access. Allow it in Alfred's Setup.")
        speaker.say(list.take(5).joinToString(" ") { "${it.title} on ${it.app}: ${it.text}." })
    }

    suspend fun webOpen(a: JSONObject) {
        val q = a.optString("query").ifBlank { return speaker.say("Search for what?") }
        start(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))))
        speaker.say("Here's what I found for $q.")
    }
}
