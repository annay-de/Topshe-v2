package org.annay.topshe

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Alfred's big brain, online (your own Modal server, Qwen 3.5 9B). Real conversation: it remembers
 * the last few turns, knows today's date, your memory facts, what's on screen when asked, and gets
 * fresh web results for current questions. Without internet (or if it fails) the phone brain answers.
 */
object OnlineBrain {
    private fun sp(ctx: Context) = ctx.getSharedPreferences("online", Context.MODE_PRIVATE)

    fun configured(ctx: Context) = sp(ctx).getString("url", "").orEmpty().isNotEmpty()
    fun save(ctx: Context, url: String, key: String) = sp(ctx).edit().putString("url", url.trimEnd('/')).putString("key", key).apply()

    fun online(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    fun usable(ctx: Context) = configured(ctx) && online(ctx)

    @Volatile var lastError = ""
        private set
    @Volatile private var lastWake = 0L
    @Volatile var stop = false

    /** Starts the GPU in the background (e.g. when you open Alfred), so the first answer is quicker. */
    fun wake(ctx: Context) {
        if (!usable(ctx) || System.currentTimeMillis() - lastWake < 120_000) return
        lastWake = System.currentTimeMillis()
        val url = sp(ctx).getString("url", "")!!
        Thread { runCatching { (URL("$url/health").openConnection() as HttpURLConnection).apply { connectTimeout = 10_000; readTimeout = 120_000 }.responseCode } }.start()
    }

    private const val SYSTEM = "You are Alfred, Annay's personal voice assistant on his Android phone - like Siri, but smarter " +
        "and more candid. You talk like a sharp, warm friend. Answers are spoken aloud, so: short (1-4 sentences unless " +
        "asked for more), no markdown, no lists, no emojis, no URLs. Answer directly; say so if you're not sure. " +
        "If web results are given, use them and don't mention searching. If screen text is given, it's what Annay is looking at."

    private const val ACTIONS = "\n\nYou can also act on the phone. If Annay asks you to DO something, reply with ONLY one JSON " +
        "object (nothing else) using one of these:\n" +
        "{\"action\":\"media\",\"op\":\"play|pause|next|previous|volume_up|volume_down|mute\",\"query\":\"song/artist/playlist\",\"source\":\"spotify|youtube\"}\n" +
        "{\"action\":\"set_alarm\",\"hour\":0-23,\"minute\":0-59,\"day\":\"today|tomorrow|monday...\"}\n" +
        "{\"action\":\"set_timer\",\"seconds\":N}\n" +
        "{\"action\":\"set_reminder\",\"text\":\"...\",\"in_minutes\":N} or {\"action\":\"set_reminder\",\"text\":\"...\",\"hour\":H,\"minute\":M,\"day\":\"...\"}\n" +
        "{\"action\":\"call\",\"contact\":\"name\"}\n" +
        "{\"action\":\"message\",\"contact\":\"name\",\"text\":\"the message\",\"app\":\"WhatsApp|SMS\"}\n" +
        "{\"action\":\"open_app\",\"app\":\"name\"}\n" +
        "{\"action\":\"navigate\",\"destination\":\"place\",\"mode\":\"driving|walking\"}\n" +
        "{\"action\":\"calendar_add\",\"title\":\"...\",\"day\":\"today|tomorrow|monday|yyyy-mm-dd\",\"hour\":H,\"minute\":M,\"duration_minutes\":60}\n" +
        "{\"action\":\"calendar_read\",\"day\":\"today|tomorrow|...\"}\n" +
        "{\"action\":\"flashlight\",\"on\":true|false}\n" +
        "{\"action\":\"dnd\",\"on\":true|false}\n" +
        "{\"action\":\"set_volume\",\"percent\":0-100}\n" +
        "{\"action\":\"read_notifications\",\"app\":\"optional app name\"}\n" +
        "{\"action\":\"remember\",\"fact\":\"...\"}  {\"action\":\"forget\",\"fact\":\"...\"}\n" +
        "{\"action\":\"web_search\",\"query\":\"...\"} (only if he asks to open/search the web)\n" +
        "{\"action\":\"stop\"} (only if he says stop listening / go to sleep)\n" +
        "For questions, conversation or anything else, just answer in plain spoken text (no JSON)."

    class Reply(val action: JSONObject?, val answer: String?)

    /**
     * One call that either decides an action (JSON) or answers (streamed as it's written).
     * Returns null if the online brain couldn't be reached.
     */
    fun ask(ctx: Context, request: String, facts: List<String>, onText: (String) -> Unit): Reply? {
        var json = false
        val out = chat(ctx, request, facts, extraSystem = ACTIONS) { t ->
            if (!json && t.trimStart().startsWith("{")) json = true
            if (!json) onText(t)
        } ?: return null
        if (json || out.trimStart().startsWith("{")) {
            val j = runCatching { JSONObject(out.substring(out.indexOf('{'), out.lastIndexOf('}') + 1)) }.getOrNull()
            if (j != null && j.optString("action").isNotBlank()) return Reply(j, null)
        }
        return Reply(null, out)
    }

    /** Streams the answer (onText gets the text so far). Returns the full answer, or null on failure. */
    fun chat(ctx: Context, question: String, facts: List<String>, extraSystem: String = "", onText: (String) -> Unit): String? {
        stop = false
        val url = sp(ctx).getString("url", "")!!
        val key = sp(ctx).getString("key", "")!!
        val now = SimpleDateFormat("EEEE d MMMM yyyy, h:mm a", Locale.ENGLISH).format(Date())
        val sys = SYSTEM + extraSystem + "\nNow: $now (India)." +
            (if (facts.isNotEmpty()) "\nWhat you know about Annay:\n- " + facts.joinToString("\n- ") else "")
        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", sys))
        // Short-term memory: the last few turns of the conversation (follow-ups like "and his wife?")
        val recent = ChatLog.recent(ctx, 12).filter { System.currentTimeMillis() - it.at < 30 * 60_000 }.dropLast(1)
        for (m in recent.takeLast(8)) msgs.put(JSONObject().put("role", if (m.fromYou) "user" else "assistant").put("content", m.text))
        var user = question
        if (ScreenContext.relevant(question) && !question.startsWith("On my screen"))
            user = "On my screen (${ScreenContext.recentApp()}):\n" + ScreenContext.recent()!!.take(2500) + "\n\n$user"
        WebLookup.forQuestion(question)?.let { user = "Web results:\n$it\n\n$user" }
        msgs.put(JSONObject().put("role", "user").put("content", user))
        val body = JSONObject().put("messages", msgs).put("stream", true).put("max_tokens", 350).put("temperature", 0.6)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        return runCatching {
            val c = URL("$url/v1/chat/completions").openConnection() as HttpURLConnection
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15_000; c.readTimeout = 90_000
            c.setRequestProperty("Authorization", "Bearer $key")
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            if (c.responseCode !in 200..299) error("HTTP ${c.responseCode}: ${c.errorStream?.bufferedReader()?.readText()?.take(150)}")
            val sb = StringBuilder()
            c.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (stop) break
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    val d = JSONObject(data).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: continue
                    val piece = d.optString("content", "")
                    if (piece.isNotEmpty() && piece != "null") {
                        sb.append(piece)
                        val shown = clean(sb.toString())
                        if (shown.isNotEmpty()) onText(shown)
                    }
                }
            }
            c.disconnect()
            clean(sb.toString()).ifBlank { null }
        }.getOrElse { lastError = it.message ?: "error"; null }
    }

    private fun clean(s: String) = s.replace(Regex("(?s)<think>.*?</think>"), "").replace(Regex("(?s)<think>.*$"), "")
        .replace(Regex("[*#`_]"), "").trim()
}

/** Fresh facts from the web for current questions (news, scores, prices, weather, "who is"...). */
object WebLookup {
    private val CURRENT = Regex("\\b(today|tonight|tomorrow|yesterday|latest|news|current|currently|now|score|match|won|win|" +
        "weather|temperature|rain|price|cost|stock|share|rate|release|released|when is|who is|what happened|2026|2027|" +
        "election|result|results|open|opening hours|near me|trending)\\b", RegexOption.IGNORE_CASE)

    fun forQuestion(q: String): String? {
        if (!CURRENT.containsMatchIn(q)) return null
        return runCatching {
            if (Regex("\\b(weather|temperature|rain)\\b", RegexOption.IGNORE_CASE).containsMatchIn(q)) weather(q)?.let { return it }
            search(q)
        }.getOrNull()
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 6_000; c.readTimeout = 8_000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131 Mobile Safari/537.36")
        return c.inputStream.bufferedReader().readText()
    }

    private fun weather(q: String): String? {
        val place = Regex("\\bin ([a-zA-Z ]+)").find(q)?.groupValues?.get(1)?.trim().orEmpty()
        val txt = get("https://wttr.in/" + URLEncoder.encode(place, "UTF-8") + "?format=%l:+%C,+%t+(feels+%f),+humidity+%h,+wind+%w&m")
        return txt.trim().takeIf { it.isNotEmpty() && !it.contains("<html", true) }?.let { "Weather now: $it" }
    }

    private fun search(q: String): String? {
        val html = get("https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(q, "UTF-8"))
        fun strip(s: String) = s.replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&#x27;", "'")
            .replace("&quot;", "\"").replace(Regex("\\s+"), " ").trim()
        val titles = Regex("class=\"result__a\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL).findAll(html).map { strip(it.groupValues[1]) }.toList()
        val snips = Regex("class=\"result__snippet\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL).findAll(html).map { strip(it.groupValues[1]) }.toList()
        val out = titles.zip(snips).take(5).joinToString("\n") { (t, s) -> "- $t: $s" }
        return out.ifBlank { null }
    }
}
